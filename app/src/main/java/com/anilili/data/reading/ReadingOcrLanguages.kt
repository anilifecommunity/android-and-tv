package com.anilili.data.reading

import java.util.Locale

/** Pinned predecessor script catalogue; unsupported scripts never silently fall back to Latin. */
internal object ReadingOcrLanguages {
    private val latin = setOf("af", "sq", "az", "eu", "bs", "ca", "ceb", "co", "hr", "cs", "da", "nl", "en", "eo", "et", "tl", "fi", "fr", "fy", "gl",
        "de", "ht", "ha", "haw", "hmn", "hu", "is", "ig", "id", "ga", "it", "jv", "rw", "ku", "la", "lv", "lt", "lb", "mg", "ms", "mt", "mi", "no", "ny", "pl", "pt", "ro", "sm", "gd", "st",
        "sn", "sk", "sl", "so", "es", "su", "sw", "sv", "tr", "tk", "uz", "vi", "cy", "xh", "yo", "zu", "ace", "ach", "ban", "bem", "bik", "din", "fj", "ilo", "kha", "kri", "lus", "mos", "pap", "scn", "tum", "war", "mak")
    private val devanagari = setOf("hi", "mr", "ne", "awa", "bho", "doi", "dty", "gom", "mai", "sa")
    val supported: Set<String> = latin + devanagari + setOf("zh", "ja", "ko")
    fun script(language: String): ReadingOcrScript = when (language.trim().replace('_', '-').lowercase(Locale.ROOT).substringBefore('-')) {
        in latin -> ReadingOcrScript.LATIN
        in devanagari -> ReadingOcrScript.DEVANAGARI
        "zh" -> ReadingOcrScript.CHINESE
        "ja" -> ReadingOcrScript.JAPANESE
        "ko" -> ReadingOcrScript.KOREAN
        else -> throw ReadingTranslationException("unsupported_source_language")
    }
}
