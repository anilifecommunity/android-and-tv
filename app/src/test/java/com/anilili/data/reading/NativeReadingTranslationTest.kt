package com.anilili.data.reading

import android.app.Application
import com.anilili.BuildConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22], manifest = Config.NONE, application = Application::class)
class NativeReadingTranslationTest {
    @Test @Config(sdk = [35], qualifiers = "television")
    fun tvCannotStartOfflineTranslationOrModelSetupEvenWithTheMobileApk() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication<Application>()
        val translation = NativeReadingTranslation(context)
        var verified = false
        val actions: List<suspend () -> Unit> = listOf(
            { translation.translate(listOf("text"), "en", "ja") { verified = true }; Unit },
            { translation.downloadTextModels("en", "ja") },
            { translation.downloadModels("en", "ja", ReadingTranslationEngine.OFFLINE) },
            { translation.modelStatus("en", "ja", ReadingTranslationEngine.OFFLINE); Unit },
            { translation.deleteModel("ja") },
        )
        for (action in actions) {
            try { action(); fail("TV offline SDK was allowed") }
            catch (error: ReadingTranslationException) { assertEquals("offline_translation_unavailable", error.code) }
        }
        assertFalse(verified)
        if (BuildConfig.FLAVOR == "tv") {
            assertTrue(translation.offlineLanguages().isEmpty())
            assertTrue(translation.installedLanguages().isEmpty())
            try { Class.forName("com.google.mlkit.nl.translate.Translation", false, javaClass.classLoader); fail("Phone translator packaged in TV") }
            catch (_: ClassNotFoundException) { }
        }
    }

    @Test fun api22KeepsReadingAndRefusesOptionalSdkWorkBeforeLoadingAnyImageOrModels() = runBlocking<Unit> {
        val translation = NativeReadingTranslation(RuntimeEnvironment.getApplication())
        var loads = 0; var verified = 0
        try { translation.recognize("ja", load = { loads++; error("Image loaded") }, verify = { verified++ }); fail("Unsupported SDK initialized") }
        catch (error: ReadingTranslationException) { assertEquals("unsupported_android_version", error.code) }
        assertEquals(0, loads); assertEquals(0, verified)
        try { translation.downloadModels("ja", "en", ReadingTranslationEngine.OFFLINE); fail("Unsupported model setup") }
        catch (error: ReadingTranslationException) { assertEquals("unsupported_android_version", error.code) }
        try { translation.modelStatus("ja", "en", ReadingTranslationEngine.ONLINE); fail("Unsupported model query") }
        catch (error: ReadingTranslationException) { assertEquals("unsupported_android_version", error.code) }
    }
}
