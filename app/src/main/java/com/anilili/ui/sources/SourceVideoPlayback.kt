package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.StreamItem
import com.anilili.data.model.SubtitleItem
import com.anilili.data.settings.DefaultQuality
import com.anilili.data.storage.AccountScope
import com.anilili.playback.*
import com.anilili.ui.watch.declaredVideoHeight
import java.io.IOException

internal class SourceVideoMedia(val session: LocalStreamProxy.SourceSession, val stream: StreamItem,
    val subtitles: List<SubtitleItem>) : AutoCloseable {
    override fun close() = session.close()
    override fun toString() = "SourceVideoMedia"
}

internal class SourceVideoState(val unit: SourceMediaUnit, val result: SourceVideoResult, val selected: Int,
    val media: SourceVideoMedia, val account: AccountScope, val stamp: Pair<String?, Long>, val startMs: Long,
    val title: String, val privateSession: Boolean, val previous: SourceMediaUnit? = null, val next: SourceMediaUnit? = null,
    val autoAdvanced: Boolean = false) {
    fun close() { PlaybackService.stopSourcePlayback(media.session.key); media.close() }
    override fun toString() = "SourceVideoState"
}

internal fun sourceVideoSupported(source: SourceVideoSource): Boolean =
    source.container in setOf(SourceVideoContainer.HLS, SourceVideoContainer.MP4) &&
        source.subtitles.all { subtitle -> sourceSubtitleMime(subtitle)?.let { mime ->
            kotlin.math.abs(source.subtitleSkewSeconds ?: 0.0) < .05 || mime in setOf("text/vtt", "application/x-subrip")
        } == true }

private fun sourceVideoHeight(source: SourceVideoSource): Int? = declaredVideoHeight(source.quality)
    ?: source.quality?.trim()?.toIntOrNull()?.takeIf { it in 144..4320 }

private fun sourceSubtitleMime(subtitle: SourceVideoSubtitle): String? {
    val format = subtitle.format?.lowercase()?.removePrefix(".")
    return subtitleMimeTypeFor(subtitle.url, format) ?: format?.let { subtitleMimeTypeFor("caption.$it", null) }
        ?: if (format == null || format == "webvtt") "text/vtt" else null
}

internal fun initialSourceVideo(sources: List<SourceVideoSource>, quality: DefaultQuality, preferDub: Boolean): Int? {
    val supported = sources.indices.filter { sourceVideoSupported(sources[it]) }
    val audio = if (preferDub) SourceVideoAudio.DUB else SourceVideoAudio.SUB
    val matching = supported.filter { sources[it].audio == audio }.ifEmpty { supported }
    val height = quality.pickHeight(matching.mapNotNull { sourceVideoHeight(sources[it]) })
    return matching.firstOrNull { height != null && sourceVideoHeight(sources[it]) == height } ?: matching.firstOrNull()
}

/** Native player metadata never carries an original URL, header or plugin-granted local-file permission. */
internal fun sourceVideoMedia(source: SourceVideoSource, transport: SourceVideoTransport): SourceVideoMedia {
    var session: LocalStreamProxy.SourceSession? = null
    var transferred = false
    try {
        require(sourceVideoSupported(source))
        transport.requireCurrent()
        val type = if (source.container == SourceVideoContainer.HLS) "hls" else "mp4"
        val role = if (source.container == SourceVideoContainer.HLS) SourceVideoResource.MANIFEST else SourceVideoResource.MEDIA
        val relay = LocalStreamProxy.publishSource(source.url, role, transport).also { session = it }
        val tracks = source.subtitles.sortedByDescending { it.isDefault }.map { subtitle ->
            val mime = requireNotNull(sourceSubtitleMime(subtitle))
            SubtitleItem(relay.registerReference(subtitle.url, SourceVideoResource.SUBTITLES,
                adjustSubtitleTiming = kotlin.math.abs(source.subtitleSkewSeconds ?: 0.0) >= .05), subtitle.displayLabel,
                subtitle.language, mimeType = mime)
        }
        return SourceVideoMedia(relay, StreamItem(relay.url, type, source.quality,
            source.audioLanguage ?: source.audio.name.lowercase(), null, true, null, sourceVideoHeight(source)), tracks)
            .also { transferred = true }
    } catch (_: Exception) {
        throw IOException("Source playback unavailable")
    } finally { if (!transferred) { session?.close(); transport.close() } }
}
