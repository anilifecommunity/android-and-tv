package com.anilili.playback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class LocalVideo(
    val uri: String,
    val name: String,
    val size: Long,
    val episode: String?,
    val category: String = "sub",
    val subtitles: List<ExportedSubtitle> = emptyList(),
)

internal data class LocalAnimeFolder(
    val key: String,
    val name: String,
    val videos: List<LocalVideo>,
    val hintedId: Int? = null,
)

internal data class LocalFolderScan(val folders: List<LocalAnimeFolder>, val skipped: Int, val truncated: Boolean)

/** Read only the selected SAF tree. IDs are opaque and even a "fileName" in a sidecar never becomes a path. */
internal object LocalAnimeFolders {
    private const val MAX_ROWS = 10_000
    private const val MAX_DIRECTORIES = 512
    private const val MAX_DEPTH = 8
    private const val MAX_VIDEOS = 2_000
    private val seasonFolder = Regex("""(?:season|series|s)\s*0*(\d{1,2})""", RegexOption.IGNORE_CASE)
    private val audioTag = Regex("""(?i)\[(dub|sub)]\s*\.\w+$""")
    private val partial = Regex("""(?i)\.(part|partial|tmp|crdownload|download|downloading|aria2|!qb|bts|opdownload|td|st|dl)\.""")
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS)

    suspend fun scan(context: Context, tree: Uri): LocalFolderScan = withContext(Dispatchers.IO) {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && !tree.authority.isNullOrBlank() &&
            tree.pathSegments.size == 2 && tree.pathSegments.first() == "tree")
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            continuation.resumeWith(runCatching { Reader(context.contentResolver, tree, signal).scan() })
        }
    }

    private data class Entry(val id: String, val name: String, val directory: Boolean, val size: Long?)
    private data class Hint(val title: String, val id: Int?, val audio: String?, val file: String?, val episode: String?)
    private class Group(val title: String, val id: Int?) {
        val files = mutableListOf<LocalVideo>()
    }

    private class Reader(val resolver: ContentResolver, val tree: Uri, val signal: CancellationSignal) {
        private val visited = mutableSetOf<String>()
        private val groups = linkedMapOf<String, Group>()
        private val saved = mutableMapOf<String, Int?>()
        private var directories = 0
        private var rows = 0
        private var videos = 0
        private var skipped = 0
        private var truncated = false
        private var metadataRemaining = 2 * 1024 * 1024

        private fun document(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

        fun scan(): LocalFolderScan {
            val id = DocumentsContract.getTreeDocumentId(tree)
            val root = resolver.query(document(id), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null, signal)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?: throw IOException("The selected folder is unavailable.")
            require(root.length in 1..512 && '/' !in root && '\\' !in root)
            visited += id
            visit(Entry(id, root, true, null), "", null, 0)
            return LocalFolderScan(groups.map { (key, group) ->
                LocalAnimeFolder(key, group.title,
                    group.files.sortedWith(compareBy({ it.episode?.toDoubleOrNull() ?: Double.MAX_VALUE }, { it.name })), group.id)
            }, skipped, truncated)
        }

        private fun children(parent: Entry): List<Entry> {
            signal.throwIfCanceled()
            if (directories++ >= MAX_DIRECTORIES || rows >= MAX_ROWS) {
                truncated = true
                return emptyList()
            }
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.id)
            return resolver.query(uri, columns, null, null, null, signal)?.use { cursor ->
                val entries = mutableListOf<Entry>()
                val idIndex = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val nameIndex = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val typeIndex = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                val sizeIndex = cursor.getColumnIndex(Document.COLUMN_SIZE)
                val flagsIndex = cursor.getColumnIndex(Document.COLUMN_FLAGS)
                while (cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    if (++rows > MAX_ROWS) {
                        // A partially read folder could have an unseen private collection marker.
                        truncated = true
                        return emptyList()
                    }
                    val name = cursor.getString(nameIndex).orEmpty()
                    if (name.equals(".anilife-collection", true)) return emptyList()
                    if (name.startsWith('.')) continue
                    val id = cursor.getString(idIndex).orEmpty()
                    if (id.isBlank() || id.length > 2048 || name.isBlank() || name.length > 512 ||
                        '/' in name || '\\' in name) {
                        skipped++
                        truncated = true
                        continue
                    }
                    if (Build.VERSION.SDK_INT >= 29 && flagsIndex >= 0 &&
                        cursor.getInt(flagsIndex) and Document.FLAG_PARTIAL != 0) {
                        skipped++
                        continue
                    }
                    if (!visited.add(id)) continue
                    val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null
                    entries += Entry(id, name, cursor.getString(typeIndex) == Document.MIME_TYPE_DIR, size)
                }
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw IOException("Folder listing incomplete.")
                entries.sortedBy { it.name }
            } ?: throw IOException("Could not list the selected folder.")
        }

        private fun visit(dir: Entry, parent: String, inheritedAudio: String?, depth: Int) {
            signal.throwIfCanceled()
            // Desktop's private Cave tree may be served by a provider which hides dot files.
            if (dir.name.equals("Anime Collection", true) || dir.name.startsWith('.')) return
            if (depth > MAX_DEPTH || videos >= MAX_VIDEOS) {
                truncated = true
                return
            }
            val entries = children(dir)
            val season = seasonFolder.matchEntire(dir.name)?.groupValues?.get(1)?.toIntOrNull()
            val audio = dir.name.lowercase().takeIf { it == "sub" || it == "dub" }
            val base = when {
                parent.isEmpty() -> dir.name
                season != null -> withSeason(parent, season)
                audio != null -> parent
                else -> dir.name
            }
            if (depth == 0) entries.firstOrNull { !it.directory && it.name.equals("saved.lib", true) }?.let {
                val hints = metadata(it, 1024 * 1024) as? JsonArray
                hints?.forEach { item ->
                    signal.throwIfCanceled()
                    val hint = (item as? JsonObject)?.let { obj -> hint(obj, "id") } ?: return@forEach
                    val title = normalized(hint.title)
                    if (title.isNotBlank()) saved[title] = if (title in saved && saved[title] != hint.id) null else hint.id
                }
            }
            val files = entries.filter { !it.directory && LocalAnimeMatcher.isVideo(it.name) }
            val subtitles = LocalAnimeSubtitles(files.map { it.name })
            if (files.isNotEmpty()) for (entry in entries) {
                signal.throwIfCanceled()
                if (!entry.directory && !partial.containsMatchIn(entry.name)) {
                    subtitles.add(entry.name, entry.size) { document(entry.id).toString() }
                }
            }
            val resources = entries.firstOrNull { files.isNotEmpty() && it.directory && it.name.equals("Resources", true) }
            val info = if (resources == null) null else optional {
                val sidecar = children(resources).firstOrNull { !it.directory && it.name.equals("info.json", true) }
                (sidecar?.let { metadata(it, 64 * 1024) } as? JsonObject)?.let { hint(it, "animeId") }
            }
            val infoTitle = info?.let { normalized(it.title) }
            val seriesAudio = info?.takeIf { infoTitle == normalized(base) }?.audio
            for (file in files) {
                signal.throwIfCanceled()
                if (videos >= MAX_VIDEOS) {
                    truncated = true
                    break
                }
                if (file.size == 0L || partial.containsMatchIn(file.name)) {
                    skipped++
                    continue
                }
                val named = LocalAnimeMatcher.titleFromFile(file.name)
                val latest = info?.takeIf { it.file == file.name }
                val title = named ?: base
                val fileSeason = LocalAnimeMatcher.seasonFromFile(file.name)
                val series = withSeason(title, season ?: fileSeason)
                val lookup = normalized(series)
                if (lookup.isBlank()) {
                    skipped++
                    continue
                }
                val id = info?.takeIf { infoTitle == lookup }?.id ?: saved[lookup]
                val category = audioTag.find(file.name)?.groupValues?.get(1)?.lowercase()
                    ?: audio ?: inheritedAudio ?: latest?.audio ?: seriesAudio ?: "sub"
                val key = UUID.nameUUIDFromBytes("${document(dir.id)}\u0000$lookup".toByteArray()).toString()
                groups.getOrPut(key) { Group(series, id) }.files += LocalVideo(
                    document(file.id).toString(), file.name, file.size?.coerceAtLeast(0L) ?: 0L,
                    LocalAnimeMatcher.episode(file.name) ?: latest?.episode, category,
                    subtitles.forVideo(file.name),
                )
                videos++
            }
            for (child in entries.filter { it.directory && it != resources }) {
                try {
                    visit(child, base, audio ?: inheritedAudio, depth + 1)
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    signal.throwIfCanceled()
                    skipped++
                    truncated = true
                }
            }
        }

        private fun withSeason(title: String, season: Int?): String =
            if (season == null || season <= 1 || LocalAnimeMatcher.query(title).endsWith(" Season $season", true)) title else "$title Season $season"

        private fun normalized(title: String): String = LocalAnimeMatcher.query(title).lowercase()

        private fun <T> optional(read: () -> T?): T? = try {
            read()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            signal.throwIfCanceled()
            null
        }

        private fun metadata(file: Entry, limit: Int) = optional {
            val max = minOf(limit, metadataRemaining)
            if (max == 0 || (file.size ?: 0L) > max) return@optional null
            resolver.openAssetFileDescriptor(document(file.id), "r", signal)?.use { descriptor ->
                descriptor.createInputStream().use { input ->
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (bytes.size() <= max) {
                        signal.throwIfCanceled()
                        val n = input.read(buffer, 0, minOf(buffer.size, max - bytes.size() + 1))
                        if (n < 0) break
                        if (n == 0) return@optional null
                        bytes.write(buffer, 0, n)
                        metadataRemaining = (metadataRemaining - n).coerceAtLeast(0)
                    }
                    if (bytes.size() > max) null else Json.parseToJsonElement(bytes.toString("UTF-8").removePrefix("\uFEFF"))
                }
            }
        }

        private fun hint(obj: JsonObject, idKey: String): Hint? {
            fun field(name: String) = (obj[name] as? JsonPrimitive)?.content
            val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotBlank() && it.length <= 512 } ?: return null
            val episode = field("episode")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 && it < 1_000_000 }
                ?.toString()?.removeSuffix(".0")
            return Hint(title, field(idKey)?.toIntOrNull()?.takeIf { it > 0 },
                field("audio")?.takeIf { it == "sub" || it == "dub" }, field("fileName"), episode)
        }
    }
}
