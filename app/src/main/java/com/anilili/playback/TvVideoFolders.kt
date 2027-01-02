package com.anilili.playback

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.anilili.BuildConfig
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Opt-in fallback for TVs without DocumentsUI. Only MediaStore content URIs reach playback. */
internal object TvVideoFolders {
    private const val SCHEME = "anilife-video-folder"
    private const val MAX_ROWS = 20_000
    private const val MAX_VIDEOS = 2_000
    val permission: String get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    fun selected(uri: Uri) = uri.scheme == SCHEME && uri.authority == "folder" && uri.pathSegments.size == 2
    fun allowed(context: Context) = BuildConfig.FLAVOR == "tv" &&
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    internal data class Folder(val uri: Uri, val label: String)
    private data class Row(val folder: String, val volume: String, val file: Uri, val name: String, val size: Long)

    @Suppress("DEPRECATION")
    private suspend fun rows(context: Context, consume: (Row) -> Unit) {
        if (!allowed(context)) throw SecurityException()
        val all = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val modern = Build.VERSION.SDK_INT >= 29
        val columns = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE) +
            if (modern) arrayOf(MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.VOLUME_NAME)
            else arrayOf(MediaStore.Video.Media.DATA)
        val job = currentCoroutineContext()
        context.contentResolver.query(all, columns, null, null, null)?.use { cursor ->
            var count = 0
            while (cursor.moveToNext()) {
                job.ensureActive()
                if (++count > MAX_ROWS) throw IOException("Video index too large")
                val name = cursor.getString(1) ?: continue
                val size = cursor.getLong(2)
                if (size <= 0 || !LocalAnimeMatcher.isVideo(name)) continue
                val path = cursor.getString(3) ?: continue
                val folder = (if (modern) path else path.substringBeforeLast('/', "")).trim('/')
                if (folder.isBlank() || folder.length > 1024 || folder.split('/').any {
                        it.startsWith('.') || it.equals("Anime Collection", true)
                    }) continue
                val volume = if (modern) cursor.getString(4) ?: continue else "external"
                val base = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(volume) else all
                consume(Row(folder, volume, ContentUris.withAppendedId(base, cursor.getLong(0)), name, size))
            }
        } ?: throw IOException("Video index unavailable")
    }

    suspend fun choices(context: Context): List<Folder> = withContext(Dispatchers.IO) {
        val folders = linkedSetOf<Pair<String, String>>()
        rows(context) { row ->
            // Offer the episode directory and its parent (for a collection of shows).
            folders += row.volume to row.folder
            val parent = row.folder.substringBeforeLast('/', "")
            if (parent.isNotEmpty() && (Build.VERSION.SDK_INT >= 29 || parent.count { it == '/' } >= 3))
                folders += row.volume to parent
        }
        folders.map { (volume, folder) ->
            val uri = Uri.Builder().scheme(SCHEME).authority("folder").appendPath(volume).appendPath(folder).build()
            Folder(uri, "$folder · $volume")
        }.sortedBy { it.label.lowercase() }
    }

    suspend fun scan(context: Context, uri: Uri): LocalFolderScan = withContext(Dispatchers.IO) {
        require(selected(uri))
        val (volume, parent) = uri.pathSegments
        val groups = linkedMapOf<Pair<String, String>, MutableList<LocalVideo>>()
        var count = 0
        rows(context) { row ->
            if (volume != row.volume || (row.folder != parent && !row.folder.startsWith("$parent/"))) return@rows
            if (++count > MAX_VIDEOS) return@rows
            val (series, audio) = describe(row.folder, row.name)
            groups.getOrPut(row.folder to series) { mutableListOf() }.add(
                LocalVideo(row.file.toString(), row.name, row.size, LocalAnimeMatcher.episode(row.name), audio)
            )
        }
        if (groups.isEmpty()) throw IOException("TV folder is empty or unavailable")
        val subtitles = groups.entries.groupBy { it.key.first }.mapValues { (_, series) ->
            LocalAnimeSubtitles(series.flatMap { it.value }.map { it.name })
        }
        findSubtitles(context, volume, parent, subtitles)
        LocalFolderScan(groups.map { (key, videos) ->
            val id = UUID.nameUUIDFromBytes("${key.first}\u0000${key.second}".toByteArray()).toString()
            val tracks = subtitles.getValue(key.first)
            LocalAnimeFolder(id, key.second, videos.map { it.copy(subtitles = tracks.forVideo(it.name)) })
        }, skipped = 0, truncated = count > MAX_VIDEOS)
    }

    /** Video access alone may hide text files. Only use indexed siblings we can actually open. */
    @Suppress("DEPRECATION")
    private suspend fun findSubtitles(
        context: Context,
        volume: String,
        parent: String,
        folders: Map<String, LocalAnimeSubtitles>,
    ) {
        val modern = Build.VERSION.SDK_INT >= 29
        val pathColumn = if (modern) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val columns = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, pathColumn)
        val files = MediaStore.Files.getContentUri(volume)
        val prefix = if (modern) "$parent/" else "/$parent/"
        val job = currentCoroutineContext()
        try {
            context.contentResolver.query(files, columns, "$pathColumn LIKE ?", arrayOf("$prefix%"), null)?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && ++count <= MAX_ROWS) {
                    job.ensureActive()
                    val path = cursor.getString(3) ?: continue
                    // Require the exact volume and folder even for names containing LIKE wildcards.
                    val folder = (if (modern) path else path.substringBeforeLast('/', "")).trim('/')
                    val index = folders[folder] ?: continue
                    val name = cursor.getString(1) ?: continue
                    val size = if (cursor.isNull(2)) null else cursor.getLong(2)
                    index.add(name, size) {
                        val uri = ContentUris.withAppendedId(files, cursor.getLong(0))
                        try {
                            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { uri.toString() }
                        } catch (_: IOException) {
                            null
                        } catch (_: SecurityException) {
                            null
                        }
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            // Some TVs only implement Video.Media. Keep their playable videos.
        }
    }

    private val season = Regex("""(?i)(?:season|s)\s*0*(\d{1,2})""")
    private val track = Regex("""(?i)\[(dub|sub)]\s*\.\w+$""")

    internal fun describe(path: String, name: String): Pair<String, String> {
        val parts = path.split('/')
        val audio = parts.last().lowercase().takeIf { it == "dub" || it == "sub" }
        val folder = if (audio != null && parts.size > 1) parts.dropLast(1) else parts
        val folderSeason = season.matchEntire(folder.last())?.groupValues?.get(1)?.toIntOrNull()
        val n = folderSeason ?: LocalAnimeMatcher.seasonFromFile(name)
        val fallback = if (folderSeason != null && folder.size > 1) folder[folder.lastIndex - 1] else folder.last()
        val title = LocalAnimeMatcher.titleFromFile(name) ?: fallback
        val series = if (n != null && n > 1 && !LocalAnimeMatcher.query(title).endsWith(" Season $n", true))
            "$title Season $n" else title
        return series to (track.find(name)?.groupValues?.get(1)?.lowercase() ?: audio ?: "sub")
    }
}
