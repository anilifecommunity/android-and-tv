package com.anilili.data.reading

import android.app.Application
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
