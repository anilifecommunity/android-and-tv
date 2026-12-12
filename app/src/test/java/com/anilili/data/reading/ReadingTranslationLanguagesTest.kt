package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class ReadingTranslationLanguagesTest {
    @Test fun catalogPreservesUniqueOrderedLanguageAndScriptMetadata() {
        val catalog = ReadingTranslationLanguages.online
        val codes = catalog.map { it.code }
        assertEquals(136, catalog.size); assertEquals(codes.size, codes.toSet().size)
        val languages = catalog.associateBy { it.code }
        assertEquals("Japanese", languages.getValue("ja").englishName)
        for ((code, script) in mapOf("ja" to "Jpan", "ko" to "Kore", "zh" to "Hans", "en" to "Latn", "hi" to "Deva"))
            assertEquals(script, languages.getValue(code).script)
        try { (catalog as MutableList<*>).clear(); fail("Mutable catalog") } catch (_: UnsupportedOperationException) { }
    }
    @Test fun tagsAndLegacyAliasesNormalizeWithoutInventingCoverage() {
        for ((tag, code) in mapOf("ja-JP" to "ja", "ZH_hant_TW" to "zh", "pt-BR" to "pt", "en_US" to "en",
            "fil-PH" to "tl", "iw-IL" to "he", "jw" to "jv", "nb-NO" to "no", "nn" to "no"))
            assertEquals(code, ReadingTranslationLanguages.canonicalCodeFor(tag))
        assertNull(ReadingTranslationLanguages.canonicalCodeFor("unknown-ZZ")); assertNull(ReadingTranslationLanguages.canonicalCodeFor(" "))
    }
    @Test fun ocrScriptsAndExactLocalesStaySeparateFromOfflineModelCoverage() {
        fun ocr(vararg tags: String) = ReadingTranslationLanguages.ocrIntersection(tags.toList()).map { it.code }
        assertEquals(listOf("zh", "ja"), ocr("ja-JP", "zh-Hant-TW"))
        assertEquals(listOf("ja"), ocr("Jpan")); assertEquals(listOf("zh"), ocr("Hant")); assertEquals(listOf("zh"), ocr("Hani"))
        assertTrue(ocr("Latn").containsAll(listOf("en", "es", "fr"))); assertFalse("hi" in ocr("Latn"))
        val models = ReadingTranslationLanguages.offlineIntersection(listOf("zh-Hans-CN", "ja_JP", "zh_TW", "not-in-catalog"))
        assertEquals(listOf("zh", "ja"), models.map { it.code })
        assertTrue(ReadingTranslationLanguages.offlineIntersection(listOf("Latn")).isEmpty())
        try { (models as MutableList<*>).clear(); fail("Mutable intersection") } catch (_: UnsupportedOperationException) { }
    }
}
