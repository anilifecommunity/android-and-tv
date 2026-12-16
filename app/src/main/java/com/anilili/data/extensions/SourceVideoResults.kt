package com.anilili.data.extensions

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl

internal enum class SourceVideoContainer { HLS, DASH, MP4, TORRENT, UNKNOWN }
internal enum class SourceVideoAudio { SUB, DUB, RAW, UNKNOWN }

internal class SourceVideoPart(val url: String, val durationUs: Long, val headers: Headers) {
    init { require(url.length in 1..8192); requireSourceUrl(url.toHttpUrl()); require(durationUs in 1..604800000000L) }
    override fun toString() = "SourceVideoPart"
}
internal class SourceVideoAudioTrack(val url: String, val headers: Headers) {
    init { require(url.length in 1..8192); requireSourceUrl(url.toHttpUrl()) }
    override fun toString() = "SourceVideoAudioTrack"
}

internal class SourceVideoSubtitle(val url: String, val language: String, val label: String?, val providerName: String?,
    val format: String?, val isDefault: Boolean, val headers: Headers = Headers.Builder().build()) {
    val displayLabel: String get() = (label ?: language) + providerName?.trim()?.takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()
    override fun toString() = "SourceVideoSubtitle"
}

/** Metadata only; actual playback must retain the receipt and guard every native connection. */
internal class SourceVideoSource(val url: String, val quality: String?, val label: String?, val container: SourceVideoContainer,
    val headers: Headers, val audio: SourceVideoAudio, val audioLanguage: String?, val subtitles: List<SourceVideoSubtitle>,
    val subtitleSkewSeconds: Double?, val subtitleSkewAfterSeconds: Double?, val drm: SourceVideoDrm? = null,
    parts: List<SourceVideoPart> = emptyList(), audioTracks: List<SourceVideoAudioTrack> = emptyList()) {
    val parts = parts.toList()
    val audioTracks = audioTracks.toList()
    init { require(this.parts.size <= 128 && this.audioTracks.size <= 16 && this.parts.sumOf { it.durationUs } <= 604800000000L) }
    override fun toString() = "SourceVideoSource"
}

internal enum class SourceResolutionStatus { RESOLVING, COMPLETE, PARTIAL_FAILURE, CANCELLED }

internal class SourceVideoResult(sources: List<SourceVideoSource>, val authority: SourceResourceAuthority) {
    init { require(sources.size <= 500 && sources.sumOf { it.subtitles.size.toLong() + it.parts.size + it.audioTracks.size } <= 2000) }
    private val values = MutableStateFlow(sources.toList())
    val available = values.asStateFlow()
    val sources: List<SourceVideoSource> get() = values.value
    private val status = MutableStateFlow(SourceResolutionStatus.COMPLETE)
    val resolutionStatus = status.asStateFlow()
    internal fun resolution(value: SourceResolutionStatus) { status.value = value }
    /** A progressive snapshot may append variants/captions but never repoint an existing index. */
    internal fun update(next: SourceVideoResult) {
        require(authority.profileId == next.authority.profileId && authority.installation.ownerKey == next.authority.installation.ownerKey
            && authority.authoritySha256 == next.authority.authoritySha256 && authority.configurationSha256 == next.authority.configurationSha256)
        val before = sources; val after = next.sources
        require(after.size in before.size..500 && after.sumOf { it.subtitles.size.toLong() + it.parts.size + it.audioTracks.size } <= 2000)
        fun subtitle(a: SourceVideoSubtitle, b: SourceVideoSubtitle) = a.url == b.url && a.language == b.language && a.label == b.label
            && a.providerName == b.providerName && a.format == b.format && a.isDefault == b.isDefault && a.headers == b.headers
        var changed = after.size != before.size
        before.zip(after).forEach { (a, b) ->
            require(a.url == b.url && a.quality == b.quality && a.label == b.label && a.container == b.container && a.headers == b.headers
                && a.audio == b.audio && a.audioLanguage == b.audioLanguage && a.subtitleSkewSeconds == b.subtitleSkewSeconds
                && a.subtitleSkewAfterSeconds == b.subtitleSkewAfterSeconds && a.drm === b.drm && a.parts == b.parts && a.audioTracks == b.audioTracks
                && b.subtitles.size >= a.subtitles.size && a.subtitles.zip(b.subtitles).all { subtitle(it.first, it.second) }) { "Source variant identity changed" }
            if (a.subtitles.size != b.subtitles.size) changed = true
        }
        if (changed) values.value = after.toList()
    }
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
                "hls" -> SourceVideoContainer.HLS; "dash" -> SourceVideoContainer.DASH; "mp4" -> SourceVideoContainer.MP4; "torrent" -> SourceVideoContainer.TORRENT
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
