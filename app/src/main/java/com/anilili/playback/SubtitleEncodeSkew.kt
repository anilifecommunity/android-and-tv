package com.anilili.playback

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** Native port of pinned subtitle_encode_skew.dart; timing lines retain their original surrounding text. */
private val SKEW_TIMELINE = Regex("""((?:\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3})""")

private fun skewTimestamp(raw: String): Double? {
    val parts = raw.replace(',', '.').split(':').map { it.toDoubleOrNull() ?: return null }
    return when (parts.size) {
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        2 -> parts[0] * 60 + parts[1]
        else -> null
    }
}

internal fun vttOpeningGapSeconds(text: String, window: Double = 400.0, minGap: Double = 60.0): Pair<Double, Double>? {
    require(window.isFinite() && window >= 0 && minGap.isFinite() && minGap >= 0)
    val cues = mutableListOf<Pair<Double, Double>>()
    for (match in SKEW_TIMELINE.findAll(text)) {
        val start = skewTimestamp(match.groupValues[1]) ?: continue
        val end = skewTimestamp(match.groupValues[2]) ?: continue
        if (end <= start) continue
        if (start > window) break
        cues += start to end
    }
    if (cues.size < 4) return null
    var best: Pair<Double, Double>? = null
    var largest = 0.0
    for (index in 1 until cues.size) {
        val gap = cues[index].first - cues[index - 1].second
        if (gap >= minGap && gap > largest) { largest = gap; best = cues[index - 1].second to cues[index].first }
    }
    return best
}

internal fun refineSubtitleSkewWithVttGap(text: String, playingIntroEnd: Double): Pair<Double, Double>? {
    require(playingIntroEnd.isFinite())
    val gap = vttOpeningGapSeconds(text) ?: return null
    val skew = playingIntroEnd - gap.second
    return if (abs(skew) in 5.0..45.0) skew to gap.second else null
}

internal fun applySubtitleSkewToText(raw: String, skewSeconds: Double, afterSeconds: Double = 0.0): String {
    require(skewSeconds.isFinite() && abs(skewSeconds) <= 86400 && afterSeconds.isFinite() && afterSeconds in 0.0..604800.0)
    if (abs(skewSeconds) < .05) return raw
    return SKEW_TIMELINE.replace(raw) { match ->
        val start = skewTimestamp(match.groupValues[1])
        val end = skewTimestamp(match.groupValues[2])
        if (start == null || end == null || start < afterSeconds) match.value else {
            val separator = if (',' in match.groupValues[1]) ',' else '.'
            "${skewFormatted(start + skewSeconds, separator)} --> ${skewFormatted(end + skewSeconds, separator)}"
        }
    }
}

private fun skewFormatted(seconds: Double, separator: Char): String {
    val time = seconds.coerceAtLeast(0.0)
    val hours = (time / 3600).toInt()
    val minutes = ((time % 3600) / 60).toInt()
    val whole = floor(time % 60).toInt()
    val millis = (((time % 60) - whole) * 1000).roundToInt().coerceIn(0, 999)
    return "${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}:${whole.toString().padStart(2, '0')}$separator${millis.toString().padStart(3, '0')}"
}

internal fun materializeSubtitleSkew(raw: String, skewSeconds: Double, afterSeconds: Double): String {
    if (kotlin.math.abs(skewSeconds) < .05) return raw
    val refined = refineSubtitleSkewWithVttGap(raw, afterSeconds + skewSeconds)
    val blended = if (refined == null) skewSeconds else (skewSeconds + refined.first) / 2
    return applySubtitleSkewToText(raw, blended, afterSeconds)
}
