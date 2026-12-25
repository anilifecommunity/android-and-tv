package com.anilili.playback

import com.anilili.data.settings.ProviderFallback

internal enum class RecoveryAction { RETRY_ONLY, ASK, RESUME }

internal fun ProviderFallback.recovery(verified: Boolean): RecoveryAction = when (this) {
    ProviderFallback.DISABLED -> RecoveryAction.RETRY_ONLY
    ProviderFallback.ASSISTED -> RecoveryAction.ASK
    ProviderFallback.AUTOMATIC -> if (verified) RecoveryAction.RESUME else RecoveryAction.ASK
}

private val languageTag = Regex("([a-z]{2,3})(-[a-z0-9]{2,8})*")
private val knownLanguages by lazy {
    buildMap {
        for (code in java.util.Locale.getISOLanguages()) {
            val locale = java.util.Locale.forLanguageTag(code)
            put(code, code)
            put(locale.getDisplayLanguage(java.util.Locale.ENGLISH).lowercase(), code)
            try { put(locale.isO3Language, code) } catch (_: java.util.MissingResourceException) {
                // Some Android releases lack a three-letter code for newer languages.
            }
        }
    }
}

private fun language(raw: String?): String? {
    val value = raw?.trim()?.lowercase()?.replace('_', '-') ?: return null
    if (value in setOf("und", "sub", "dub", "mul", "zxx")) return null
    knownLanguages[value]?.let { return it }
    val base = languageTag.matchEntire(value)?.groupValues?.get(1) ?: return null
    return knownLanguages[base]?.let { it + value.removePrefix(base) }
}

internal fun compatibleTracks(
    audio: String?, candidateAudio: String?, captions: List<String>, candidateCaptions: List<String>,
    preferredAudio: String = "", preferredSubtitle: String = "",
): Boolean {
    val required = language(audio) ?: return false
    if (required != language(candidateAudio)) return false
    if (preferredAudio.isNotBlank() && required.substringBefore('-') != language(preferredAudio)) return false
    val available = candidateCaptions.mapNotNull(::language)
    if (preferredSubtitle.isNotBlank() && available.none { it.substringBefore('-') == language(preferredSubtitle) }) return false
    return captions.all { language(it)?.let(available::contains) == true }
}

internal fun recoveryTime(positionMs: Long): String {
    val seconds = positionMs.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    val clock = (minutes % 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')
    return if (minutes >= 60) "${minutes / 60}:$clock" else clock
}

// In-memory only. A confirmation is directional and valid for one exact pair of units.
internal class ConfirmedDestinations<T>(private val capacity: Int = 32) {
    private val pairs = linkedMapOf<T, T>()

    @Synchronized fun confirm(from: T, to: T) {
        if (from == to) return
        pairs.remove(from)
        pairs[from] = to
        if (pairs.size > capacity) pairs.remove(pairs.keys.first())
    }

    @Synchronized fun destination(from: T): T? = pairs[from]
}
