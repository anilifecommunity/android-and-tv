package com.anilili.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.anilili.data.model.SourceVariant
import com.anilili.data.model.SubtitleItem
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal const val SUBTITLE_CACHE_DIR = "playback-subtitles-v1"

internal fun streamingSubtitleTracks(
    animeId: Int?, episode: String, provider: String, variant: String, subtitles: List<SubtitleItem>,
): EpisodeDownloadMetadata? {
    if (animeId == null || provider.isBlank() || episode.isBlank()) return null
    val tracks = subtitles.filter { it.url.startsWith("https://") || it.url.startsWith("http://") }
    if (tracks.isEmpty()) return null
    return EpisodeDownloadMetadata(
        anilistId = animeId, seriesTitle = "", episodeNumber = episode, provider = provider,
        category = SourceVariant.fromRoute(variant).category.api, variant = variant,
        subtitles = tracks.map { EpisodeDownloadSubtitle(it.url, it.label, it.language, mimeType = it.mimeType) },
    )
}

// A signed URL can rotate between playback and a bulk download. Neither the URL nor the
// download ID alone identifies a track (the same ID can fail over to a different server).
private fun digest(vararg fields: String): String = MessageDigest.getInstance("SHA-256")
    .digest(fields.joinToString("") { "${it.length}:$it" }.toByteArray()).toHexString()

private fun EpisodeDownloadMetadata.cachePrefix() = digest(
    anilistId.toString(), episodeNumber.trim(), provider, category, variant ?: category,
) + "-"

internal fun EpisodeDownloadSubtitle.trackKey() = digest(language.trim().lowercase(), label.trim().lowercase())

internal fun subtitleStorageKey(metadata: EpisodeDownloadMetadata, track: EpisodeDownloadSubtitle) =
    metadata.cachePrefix() + track.trackKey()

private val timing = Regex("""(?m)^[ \t]*(?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3}[ \t]*-->[ \t]*(?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3}""")
private val dialogue = Regex("""(?im)^[ \t]*Dialogue:\s*[^,\r\n]*,\s*\d+:\d\d:\d\d\.""")
private val ttml = Regex("""(?is)^(?:<\?xml[^>]*>\s*)?<(?:\w+:)?tt\b.*?<(?:\w+:)?p\b""")

/** A successful HTTP status can still carry an HTML challenge or an empty error document. */
internal class SubtitlePayload(val bytes: ByteArray, val extension: String) {
    val mimeType: String get() = checkNotNull(subtitleMimeTypeFor("track.$extension", null))
}

internal fun subtitlePayload(bytes: ByteArray, language: String): SubtitlePayload {
    if (bytes.isEmpty() || bytes.size > MAX_SUBTITLE_BYTES) throw IOException("Invalid subtitle size")
    val text = decodeSubtitleBytes(bytes, language).trimStart()
    val extension = when {
        text.startsWith("WEBVTT") && timing.containsMatchIn(text) -> "vtt"
        text.startsWith("<") && ttml.containsMatchIn(text) -> "ttml"
        text.startsWith("<") || text.startsWith("{") || '\u0000' in text -> null
        dialogue.containsMatchIn(text) -> "ass"
        timing.containsMatchIn(text) -> "srt"
        else -> null
    } ?: throw IOException("No supported subtitle cues")
    val utf8 = text.toByteArray()
    if (utf8.size > MAX_SUBTITLE_BYTES) throw IOException("Subtitle too large")
    return SubtitlePayload(utf8, extension)
}

/** Private, evictable copies. The completed download always owns a separate persistent file. */
@OptIn(UnstableApi::class)
internal class PlaybackSubtitleCache(
    private val directory: File,
    private val maxBytes: Long = 32L * 1024 * 1024,
    private val ttlMs: Long = 7L * 86_400_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private val lock = Any()
        fun inApp(context: Context) = PlaybackSubtitleCache(File(context.cacheDir, SUBTITLE_CACHE_DIR))
    }

    fun clear() {
        synchronized(lock) { directory.listFiles()?.forEach { it.delete() } }
    }

    private fun valid(file: File) = file.isFile && now() - file.lastModified() in 0 until ttlMs &&
        file.length() in 1..(MAX_SUBTITLE_BYTES + 8192)

    internal fun save(metadata: EpisodeDownloadMetadata, track: EpisodeDownloadSubtitle, payload: SubtitlePayload) {
        if (track.language.length > 128 || track.label.length > 512 || payload.bytes.size > maxBytes) return
        val key = subtitleStorageKey(metadata, track)
        synchronized(lock) {
            directory.mkdirs()
            val target = File(directory, key)
            val part = File(directory, "$key.part")
            try {
                DataOutputStream(part.outputStream().buffered()).use {
                    it.writeUTF(track.language)
                    it.writeUTF(track.label)
                    it.writeUTF(payload.mimeType)
                    it.writeInt(payload.bytes.size)
                    it.write(payload.bytes)
                }
                if (part.length() > maxBytes || !part.renameTo(target)) return
                target.setLastModified(now())
                var remaining = maxBytes
                var slots = 512
                directory.listFiles()?.sortedByDescending { it.lastModified() }?.forEach {
                    if (!valid(it) || it.length() > remaining || slots == 0) it.delete() else {
                        remaining -= it.length()
                        slots--
                    }
                }
            } finally {
                part.delete()
            }
        }
    }

    private fun entry(file: File, withBody: Boolean): Pair<EpisodeDownloadSubtitle, ByteArray?>? = runCatching {
        if (!valid(file)) return null
        DataInputStream(file.inputStream().buffered()).use {
            val language = it.readUTF()
            val label = it.readUTF()
            val mime = it.readUTF()
            val length = it.readInt()
            if (length !in 1..MAX_SUBTITLE_BYTES.toInt() || length != it.available()) return null
            val track = EpisodeDownloadSubtitle("cached:${file.name}", label, language, mimeType = mime)
            if (!file.name.endsWith(track.trackKey())) return null
            track to if (withBody) ByteArray(length).also(it::readFully) else null
        }
    }.getOrNull()

    fun read(metadata: EpisodeDownloadMetadata, subtitle: EpisodeDownloadSubtitle): ByteArray? = synchronized(lock) {
        entry(File(directory, subtitleStorageKey(metadata, subtitle)), true)?.second
    }

    /** A later resolve can omit tracks that arrived asynchronously during playback. */
    fun supplement(metadata: EpisodeDownloadMetadata): EpisodeDownloadMetadata = synchronized(lock) {
        val prefix = metadata.cachePrefix()
        val cached = directory.listFiles().orEmpty()
            .filter { it.name.startsWith(prefix) }
            .mapNotNull { entry(it, false)?.first }
            .associateBy { it.trackKey() }.toMutableMap()
        if (cached.isEmpty()) return metadata
        val live = metadata.subtitles.map { track ->
            val hit = cached.remove(track.trackKey())
            if (hit == null) track else track.copy(mimeType = hit.mimeType)
        }
        metadata.copy(subtitles = live + cached.values)
    }

    // Only tee a full provider sidecar. A segment, user attachment, aborted request or
    // unrelated player read must never be mistaken for a complete subtitle.
    fun capture(upstream: DataSource, metadata: EpisodeDownloadMetadata): DataSource = object : DataSource by upstream {
        private var track: EpisodeDownloadSubtitle? = null
        private var buffer: ByteArrayOutputStream? = null
        private var expected = C.LENGTH_UNSET.toLong()

        override fun open(dataSpec: DataSpec): Long {
            buffer = null
            expected = upstream.open(dataSpec)
            if (dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong() &&
                expected <= MAX_SUBTITLE_BYTES && dataSpec.uri.scheme in listOf("https", "http")) {
                val address = dataSpec.uri.toString()
                track = metadata.subtitles.firstOrNull { it.url == address }
                if (track != null) buffer = ByteArrayOutputStream()
            }
            return expected
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            val count = upstream.read(target, offset, length)
            val bytes = buffer ?: return count
            if (count > 0 && bytes.size() + count > MAX_SUBTITLE_BYTES) {
                buffer = null
                return count
            }
            if (count > 0) bytes.write(target, offset, count)
            if (count == C.RESULT_END_OF_INPUT || bytes.size().toLong() == expected) {
                buffer = null
                if (expected < 0 || bytes.size().toLong() == expected) {
                    // Media3 calls read on its loader thread. A cache failure cannot fail playback.
                    runCatching {
                        val captured = checkNotNull(track)
                        save(metadata, captured, subtitlePayload(bytes.toByteArray(), captured.language))
                    }
                }
            }
            return count
        }

        override fun close() {
            buffer = null
            track = null
            upstream.close()
        }
    }
}
