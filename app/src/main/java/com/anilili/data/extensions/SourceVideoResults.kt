package com.anilili.data.extensions

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl

internal enum class SourceVideoContainer { HLS, MP4, TORRENT, UNKNOWN }
internal enum class SourceVideoAudio { SUB, DUB, RAW, UNKNOWN }

internal class SourceVideoSubtitle(val url: String, val language: String, val label: String?, val providerName: String?,
    val format: String?, val isDefault: Boolean) {
    val displayLabel: String get() = (label ?: language) + providerName?.trim()?.takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()
    override fun toString() = "SourceVideoSubtitle"
}

/** Metadata only; actual playback must retain the receipt and guard every native connection. */
internal class SourceVideoSource(val url: String, val quality: String?, val label: String?, val container: SourceVideoContainer,
    val headers: Headers, val audio: SourceVideoAudio, val audioLanguage: String?, val subtitles: List<SourceVideoSubtitle>,
    val subtitleSkewSeconds: Double?, val subtitleSkewAfterSeconds: Double?) {
    override fun toString() = "SourceVideoSource"
}

internal class SourceVideoResult(val sources: List<SourceVideoSource>, val authority: SourceResourceAuthority) {
    override fun toString() = "SourceVideoResult"
}

internal class InvalidSourceVideoResult : IllegalArgumentException("Source returned invalid video content")

/** Port the serialized video contract; runtime-only proxy/DRM/file privileges never come from JSON. */
internal suspend fun decodeSourceVideoSources(value: JsonElement): List<SourceVideoSource> = withContext(Dispatchers.Default) {
    try {
        var subtitles = 0
        value.extensionArray(500).map { item ->
            val row = item as? JsonObject ?: error("Invalid source video")
            val container = when (row.sourceText("container", 64)) {
                "hls" -> SourceVideoContainer.HLS; "mp4" -> SourceVideoContainer.MP4; "torrent" -> SourceVideoContainer.TORRENT
                else -> SourceVideoContainer.UNKNOWN
            }
            val url = requireNotNull(row.sourceText("url", 8192))
            if (url.startsWith("magnet:", true)) {
                require(url.none { it < ' ' || it == '\u007f' } && URI(url).scheme.equals("magnet", true))
            } else requireSourceUrl(url.toHttpUrl())
            val tracks = row["subtitles"]?.takeUnless { it == JsonNull }?.extensionArray(256).orEmpty().map { raw ->
                val track = raw as? JsonObject ?: error("Invalid source subtitle")
                require(++subtitles <= 2000)
                val address = requireNotNull(track.sourceText("url", 8192)); requireSourceUrl(address.toHttpUrl())
                SourceVideoSubtitle(address, requireNotNull(track.sourceText("lang", 128)), track.sourceText("label", 2048),
                    track.sourceText("providerName", 1024), track.sourceText("format", 128), track.sourceBoolean("default") ?: false)
            }
            val headers = row["headers"]?.takeUnless { it == JsonNull }?.let { it as? JsonObject ?: error("Invalid source headers") } ?: JsonObject(emptyMap())
            require(headers.values.all { it is JsonPrimitive && it.isString })
            fun seconds(key: String, minimum: Double, maximum: Double): Double? = row[key]?.takeUnless { it == JsonNull }?.let {
                val number = it as? JsonPrimitive ?: error("Invalid source timing")
                require(!number.isString)
                requireNotNull(number.doubleOrNull).also { value -> require(value.isFinite() && value in minimum..maximum) }
            }
            SourceVideoSource(url, row.sourceText("quality", 1024), row.sourceText("label", 2048), container, sourceRequestHeaders(headers),
                when (row.sourceText("kind", 64)) { "sub" -> SourceVideoAudio.SUB; "dub" -> SourceVideoAudio.DUB; "raw" -> SourceVideoAudio.RAW; else -> SourceVideoAudio.UNKNOWN },
                row.sourceText("audioLang", 128), tracks, seconds("subtitleSkewSeconds", -86400.0, 86400.0), seconds("subtitleSkewAfterSeconds", 0.0, 604800.0))
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw InvalidSourceVideoResult() }
}
