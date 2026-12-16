package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.StreamItem
import com.anilili.data.model.SubtitleItem
import com.anilili.data.settings.DefaultQuality
import com.anilili.playback.*
import com.anilili.ui.watch.declaredVideoHeight
import java.io.IOException
import androidx.media3.common.MimeTypes
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun sourceVideoSupported(source: SourceVideoSource): Boolean =
    source.container in setOf(SourceVideoContainer.HLS, SourceVideoContainer.DASH, SourceVideoContainer.MP4) &&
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
        val type = when (source.container) { SourceVideoContainer.HLS -> "hls"; SourceVideoContainer.DASH -> "dash"; else -> "mp4" }
        val role = when (source.container) { SourceVideoContainer.HLS -> SourceVideoResource.MANIFEST; SourceVideoContainer.DASH -> SourceVideoResource.DASH_MANIFEST; else -> SourceVideoResource.MEDIA }
        val relay = LocalStreamProxy.publishSource(source.url, role, transport).also { session = it }
        if (source.parts.isNotEmpty() || source.audioTracks.isNotEmpty()) {
            val mime = when (source.container) { SourceVideoContainer.HLS -> MimeTypes.APPLICATION_M3U8; SourceVideoContainer.DASH -> MimeTypes.APPLICATION_MPD; else -> MimeTypes.VIDEO_MP4 }
            val parts = source.parts.map { part -> SourcePlayerPart(relay.registerReference(part.url, role, headers = part.headers), mime, part.durationUs) }
            val audio = source.audioTracks.map { track ->
                val path = track.url.toHttpUrl().encodedPath.lowercase()
                val audioRole = when { path.endsWith(".m3u8") -> SourceVideoResource.MANIFEST; path.endsWith(".mpd") -> SourceVideoResource.DASH_MANIFEST; else -> SourceVideoResource.MEDIA }
                val audioMime = when (audioRole) { SourceVideoResource.MANIFEST -> MimeTypes.APPLICATION_M3U8; SourceVideoResource.DASH_MANIFEST -> MimeTypes.APPLICATION_MPD; else -> null }
                SourcePlayerPart(relay.registerReference(track.url, audioRole, headers = track.headers), audioMime, null)
            }
            relay.configureComposition(SourcePlayerComposition(parts, audio))
        }
        val tracks = sourceVideoCaptions(source, relay)
        return SourceVideoMedia(relay, StreamItem(relay.url, type, source.quality,
            source.audioLanguage ?: source.audio.name.lowercase(), null, true, null, sourceVideoHeight(source)), tracks, source.subtitles.size)
            .also { transferred = true }
    } catch (_: Exception) {
        throw IOException("Source playback unavailable")
    } finally { if (!transferred) { session?.close(); transport.close() } }
}

/** Late captions reuse the same guarded relay; PlayerSurface retains current position on reprepare. */
internal fun sourceVideoCaptions(source: SourceVideoSource, relay: LocalStreamProxy.SourceSession): List<SubtitleItem> {
    relay.upstream.requireCurrent()
    return source.subtitles.sortedByDescending { it.isDefault }.map { subtitle ->
        val mime = requireNotNull(sourceSubtitleMime(subtitle))
        SubtitleItem(relay.registerReference(subtitle.url, SourceVideoResource.SUBTITLES,
            adjustSubtitleTiming = kotlin.math.abs(source.subtitleSkewSeconds ?: 0.0) >= .05, headers = subtitle.headers), subtitle.displayLabel,
            subtitle.language, mimeType = mime)
    }
}
