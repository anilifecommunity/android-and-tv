package com.anilili.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.AtomicFile
import androidx.core.net.toUri
import com.anilili.data.AppGraph
import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class FolderState(
    val selected: Boolean = false,
    val label: String = "",
    val message: String? = null,
    val busy: Boolean = false,
    val count: Int = 0,
    val hidden: Boolean = false,
    val reviews: List<FolderReview> = emptyList(),
)

/** Like app downloads, linked videos are device-wide. The index is excluded from backup. */
internal object LocalAnimeLibrary {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = CompletableDeferred<Unit>()
    private val gate = Mutex()
    private val files = MutableStateFlow<List<ExportedEpisode>>(emptyList())
    val linked = files.asStateFlow()
    private val ui = MutableStateFlow(FolderState())
    val state = ui.asStateFlow()
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var app: android.app.Application
    private lateinit var storage: AtomicFile
    private var index = LocalAnimeIndex()
    private var scanJob: Job? = null
    private var lastScan: Long? = null

    @Synchronized fun initialize(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext as android.app.Application
        storage = AtomicFile(File(app.noBackupFilesDir, "local-anime-v1.json"))
        scope.launch {
            try {
                val saved = storage.readFully().decodeToString()
                index = json.decodeFromString<LocalAnimeIndex>(saved)
                if (index.tree.isNotEmpty() && !hasGrant(index.tree.toUri())) {
                    ui.value = FolderState(selected = true, message = "Folder access expired. Choose the folder again.")
                } else publish(index)
            } catch (_: java.io.FileNotFoundException) {
                // No folder selected yet.
            } catch (_: Exception) {
                ui.value = FolderState(message = "Could not load local videos. Choose the folder again.")
            } finally {
                ready.complete(Unit)
            }
        }
    }

    private fun hasGrant(uri: Uri) = if (TvVideoFolders.selected(uri)) TvVideoFolders.allowed(app)
        else app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

    private fun release(tree: String) {
        if (tree.isEmpty()) return
        runCatching {
            val uri = tree.toUri()
            // A shared export destination or an earlier grant belongs to another feature.
            val location = DownloadLocations.current(app)
            if (location is DownloadLocation.DocumentTree && location.treeUri == tree) return
            if (app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }) return
            app.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun publish(value: LocalAnimeIndex) {
        index = value
        files.value = value.videos.map { it.asOfflineFile() }
        val label = if (value.tree.isBlank()) "" else runCatching {
            val tree = value.tree.toUri()
            val path = if (TvVideoFolders.selected(tree)) tree.pathSegments.last() else DocumentsContract.getTreeDocumentId(tree)
            path.substringAfterLast('/').substringAfterLast(':')
        }.getOrNull().orEmpty().ifBlank { "Selected folder" }
        ui.update { it.copy(selected = value.tree.isNotEmpty(), label = label, count = value.videos.size,
            hidden = value.hidden.isNotEmpty() || value.ignored.isNotEmpty()) }
    }

    private fun save(value: LocalAnimeIndex) {
        val bytes = json.encodeToString(value).encodeToByteArray()
        val out = storage.startWrite()
        try {
            out.write(bytes)
            storage.finishWrite(out)
        } catch (error: Exception) {
            storage.failWrite(out)
            throw error
        }
        publish(value)
    }

    suspend fun search(query: String): List<LocalAnimeCandidate> =
        AppGraph.aniList.search(query.trim(), perPage = 12, hideAdult = true).items.mapNotNull { it.localCandidate() }

    /** Check for new files when Downloads is opened. Reuse matches offline. */
    suspend fun onOpen() {
        ready.await()
        if (state.value.selected && (lastScan == null || SystemClock.elapsedRealtime() - (lastScan ?: 0) >= 300_000))
            scan()
    }

    @Synchronized fun scan(picked: Uri? = null, restoreHidden: Boolean = false) {
        if (scanJob?.isActive == true) return
        lastScan = SystemClock.elapsedRealtime()
        scanJob = scope.launch {
            ready.await()
            gate.withLock {
                val old = index
                val uri = picked ?: old.tree.takeIf { it.isNotEmpty() }?.toUri() ?: return@withLock
                val same = uri.toString() == old.tree
                var acquired = false
                ui.update { it.copy(busy = true, message = "Finding anime videos…") }
                try {
                    val mediaStore = TvVideoFolders.selected(uri)
                    if (mediaStore && !TvVideoFolders.allowed(app)) throw SecurityException()
                    require(mediaStore || (uri.scheme == "content" && DocumentsContract.getTreeDocumentId(uri).isNotEmpty()))
                    if (!hasGrant(uri)) {
                        if (picked == null) throw SecurityException()
                        app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        acquired = true
                        if (!hasGrant(uri)) throw SecurityException()
                    }
                    val listing = if (mediaStore) TvVideoFolders.scan(app, uri) else LocalAnimeFolders.scan(app, uri)
                    val base = when {
                        !same -> LocalAnimeIndex(tree = uri.toString())
                        restoreHidden -> old.copy(hidden = emptySet(), ignored = emptySet())
                        else -> old
                    }
                    val result = matchLocalAnime(listing, base, lookup = { ids ->
                        AppGraph.aniList.mediaByIds(ids).mapNotNull { it.localCandidate() }
                    }, search = ::search, progress = { current, total ->
                        ui.update { it.copy(message = "Matching show $current of $total…") }
                    })
                    currentCoroutineContext().ensureActive()
                    if (!same && old.tree.isNotEmpty() && (listing.truncated || result.index.videos.isEmpty() && result.reviews.isEmpty())) {
                        ui.update { it.copy(message = "No complete scan available. The previous folder was kept.") }
                        return@withLock
                    }
                    save(result.index.copy(ownsGrant = acquired || same && old.ownsGrant))
                    acquired = false
                    if (!same && old.ownsGrant) release(old.tree)
                    val summary = buildList {
                        add(if (listing.folders.isEmpty()) "No anime videos found." else "${result.index.videos.size} linked.")
                        if (result.reviews.isNotEmpty()) add("${result.reviews.size} to review.")
                        if (result.skipped > 0) add("${result.skipped} skipped.")
                        if (result.unavailable > 0) add("AniList unavailable for ${result.unavailable}. Scan again later.")
                        if (result.deferred > 0) add("${result.deferred} waiting. Review or skip unmatched titles, then scan again.")
                        if (listing.truncated) add("Partial scan. Try a smaller folder or check storage access.")
                    }.joinToString(" ")
                    ui.update { it.copy(message = summary, reviews = result.reviews) }
                } catch (cancel: CancellationException) {
                    ui.update { it.copy(message = "Scan cancelled.") }
                    throw cancel
                } catch (_: SecurityException) {
                    if (same) files.value = emptyList()
                    ui.update { it.copy(message = "Folder access unavailable. Choose the folder again.") }
                } catch (_: Exception) {
                    ui.update { it.copy(message = "Could not scan this folder. Check the drive and try again.") }
                } finally {
                    if (acquired) release(uri.toString())
                    ui.update { it.copy(busy = false) }
                }
            }
        }
    }

    fun cancel() { scanJob?.cancel() }

    private fun change(action: () -> Unit) {
        scope.launch {
            ready.await()
            gate.withLock {
                try { action() } catch (_: Exception) {
                    ui.update { it.copy(message = "Could not update the local library. Try again.") }
                }
            }
        }
    }

    fun review(review: FolderReview, choice: LocalAnimeCandidate?) = change {
        if (review !in ui.value.reviews) return@change
        val folder = review.folder
        if (choice == null) {
            save(index.copy(ignored = index.ignored + folder.key))
        } else {
            val extra = linkedVideos(folder, choice, System.currentTimeMillis())
            if (extra.isEmpty()) {
                ui.update { it.copy(message = "No matching episode numbers. Check the title or rename the files and scan again.") }
                return@change
            }
            save(index.copy(videos = (index.videos + extra).distinctBy { it.id }.distinctBy { it.uri }))
        }
        ui.update { it.copy(reviews = it.reviews - review, message = "${index.videos.size} linked.") }
    }

    fun remove(ids: Set<String>) = change {
        save(index.without(ids))
        ui.update { it.copy(message = "Removed from Downloads. Original files kept.") }
    }

    fun disconnect() = change {
        val old = index
        save(LocalAnimeIndex())
        ui.value = FolderState(message = "Folder disconnected. Original files kept.")
        if (old.ownsGrant) release(old.tree)
    }
}
