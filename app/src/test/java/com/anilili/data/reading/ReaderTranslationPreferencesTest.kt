package com.anilili.data.reading

import android.app.Application
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReaderTranslationPreferencesTest {
    private val appearance = listOf("translationFontSize", "translationTextColor", "translationBackgroundColor", "translationBackgroundOpacity")
    @Test fun pinnedDefaultsAndCustomColorNormalizationAreDefensive() {
        val defaults = ReaderPreferences()
        assertEquals("ja", defaults.text("translationSourceLanguage")); assertEquals("en", defaults.text("translationTargetLanguage"))
        assertEquals("online", defaults.text("translationEngine")); assertEquals("google", defaults.text("translationProvider"))
        assertEquals(14.0, defaults.number("translationFontSize"), 0.0)
        assertEquals("#FFFFFFFF", defaults.text("translationTextColor")); assertEquals("#FF000000", defaults.text("translationBackgroundColor"))
        assertEquals(1.0, defaults.number("translationBackgroundOpacity"), 0.0)
        assertEquals("#FFAABBCC", readerTranslationColor(" aabbcc ")); assertEquals("#80AABBCC", readerTranslationColor("#80aabbcc"))
        assertNull(readerTranslationColor("#ff")); assertNull(readerTranslationColor("https://secret")); assertNull(readerTranslationColor("<script>"))
        val corrupt = ReaderPreferences(buildJsonObject {
            put("translationFontSize", 200); put("translationEngine", "unknown"); put("translationSourceLanguage", "private-file")
            put("translationBackgroundColor", "bad"); put("translationProvider", "secret")
        })
        assertEquals(14.0, corrupt.number("translationFontSize"), 0.0); assertEquals("online", corrupt.text("translationEngine"))
        assertEquals("ja", corrupt.text("translationSourceLanguage")); assertEquals("#FF000000", corrupt.text("translationBackgroundColor"))
    }

    @Test fun choicesAndAppearanceSurviveReopenRemainProfileLocalAndResetIndependently() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.deleteDatabase("translation-prefs.db")
        var database = MediaDatabase(context, "translation-prefs.db")
        try {
            ReaderPreferencesStore(database).setDefaults("profile1", mapOf(
                "translationSourceLanguage" to JsonPrimitive("ko"), "translationTargetLanguage" to JsonPrimitive("fr"),
                "translationEngine" to JsonPrimitive("offline"), "translationProvider" to JsonPrimitive("groq"),
                "translationFontSize" to JsonPrimitive(20), "translationTextColor" to JsonPrimitive("#FF123456"),
                "translationBackgroundColor" to JsonPrimitive("#FFABCDEF"), "translationBackgroundOpacity" to JsonPrimitive(.4)))
            database.close(); database = MediaDatabase(context, "translation-prefs.db")
            val store = ReaderPreferencesStore(database); val prefs = store.load("profile1").defaults
            assertEquals("ko", prefs.text("translationSourceLanguage")); assertEquals("fr", prefs.text("translationTargetLanguage"))
            assertEquals("offline", prefs.text("translationEngine")); assertEquals("groq", prefs.text("translationProvider"))
            assertEquals(20.0, prefs.number("translationFontSize"), 0.0); assertEquals(.4, prefs.number("translationBackgroundOpacity"), 0.0)
            assertEquals("#FF123456", prefs.text("translationTextColor")); assertEquals("#FFABCDEF", prefs.text("translationBackgroundColor"))
            assertEquals("ja", store.load("profile2").defaults.text("translationSourceLanguage"))
            store.setDefaults("profile1", appearance.associateWith { null })
            val reset = store.load("profile1").defaults
            assertEquals(14.0, reset.number("translationFontSize"), 0.0); assertEquals("#FFFFFFFF", reset.text("translationTextColor"))
            assertEquals("ko", reset.text("translationSourceLanguage")); assertEquals("groq", reset.text("translationProvider"))
            assertFalse(LocalCollection.LOCAL_SETTING.portable)
        } finally { database.close() }
    }

    @Test fun oneInvalidMemberRejectsTheWholeBatchWithoutPartialDefaultsOrCredentialFields() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.deleteDatabase("translation-invalid.db")
        val database = MediaDatabase(context, "translation-invalid.db")
        try {
            val store = ReaderPreferencesStore(database)
            for ((field, value) in listOf("translationProvider" to JsonPrimitive("unexpected"), "providerApiKey" to JsonPrimitive("secret"),
                "translationTargetLanguage" to JsonPrimitive("ja_JP"), "translationFontSize" to JsonPrimitive(100),
                "translationBackgroundOpacity" to JsonPrimitive(-1), "translationTextColor" to JsonPrimitive("#zzz"))) {
                try { store.setDefaults("profile", mapOf("fontSize" to JsonPrimitive(20), field to value)); fail("Invalid batch accepted") }
                catch (_: IllegalArgumentException) { }
                assertEquals(16.0, store.load("profile").defaults.number("fontSize"), 0.0)
            }
        } finally { database.close() }
    }
}
