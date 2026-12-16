package com.anilili.playback

/** Player-facing components contain only opaque session references and positive known durations. */
internal class SourcePlayerPart(val uri: String, val mimeType: String?, val durationUs: Long?)
internal class SourcePlayerComposition(parts: List<SourcePlayerPart>, audio: List<SourcePlayerPart>) {
    val parts = parts.toList()
    val audio = audio.toList()
    init {
        require(parts.size <= 128 && audio.size <= 16 && (parts.isNotEmpty() || audio.isNotEmpty()))
        require(parts.all { it.durationUs != null && it.durationUs in 1..604800000000L } && audio.all { it.durationUs == null })
    }
    override fun toString() = "SourcePlayerComposition"
}
