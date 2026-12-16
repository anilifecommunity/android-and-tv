package com.anilili.data.privacy

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.settings.SettingsSearchHistory
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class IncognitoModeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("anilife_privacy", 0)
    @Before fun open() {
        prefs.edit().clear().commit(); IncognitoMode.init(context)
        context.getSharedPreferences("miruro_library", 0).edit().clear().commit()
        LibraryStore.init(context); SearchHistoryStore.init(context); SearchHistoryStore.clear()
        SettingsSearchHistory.init(context); SettingsSearchHistory.clear()
    }
    @After fun close() { prefs.edit().clear().commit(); IncognitoMode.init(context) }

    @Test fun recordingChoiceSurvivesInitializationWithoutErasingExistingActivityAndManualEditsStillWork() = runBlocking<Unit> {
        val original = HistoryEntry(21, "Original", null, 1.0, null, "source", "sub")
        LibraryStore.upsertHistory(original)
        SearchHistoryStore.record("existing"); SettingsSearchHistory.record("existing")
        assertTrue(IncognitoMode.set(true)); IncognitoMode.init(context); assertTrue(IncognitoMode.on)
        SearchHistoryStore.record("private show"); SettingsSearchHistory.record("private setting")
        LibraryStore.upsertHistory(original.copy(anilistId = 22, title = "Private"), automatic = true)
        LibraryStore.updateProgress(21, 1.0, 4000, 10000)
        LibraryStore.markEpisodeWatched(21, 1.0, 2.0, null, false)
        // The guard runs before constructing tracker workers or accessing any network service.
        LibraryStore.enqueueProgressSync(21, 1, 12, automatic = true)
        assertEquals(listOf("existing"), SearchHistoryStore.history.value)
        assertEquals(listOf("existing"), SettingsSearchHistory.history.value)
        assertEquals(listOf(21), LibraryStore.history.value.map { it.anilistId })
        assertEquals(0L, LibraryStore.historyFor(21)!!.positionMs)
        assertFalse(LibraryStore.historyFor(21)!!.isEpisodeWatched(1.0))
        LibraryStore.setEpisodeWatched(21, 1.0, true)
        assertTrue(LibraryStore.historyFor(21)!!.isEpisodeWatched(1.0))
        assertTrue(IncognitoMode.set(false)); IncognitoMode.init(context); assertFalse(IncognitoMode.on)
        SearchHistoryStore.record("normal"); assertEquals("normal", SearchHistoryStore.history.value.first())
    }

    @Test fun unreadableChoiceFailsClosedAndCannotSilentlyEnableRecording() = runBlocking<Unit> {
        prefs.edit().putString("incognito", "broken").commit()
        IncognitoMode.init(context)
        assertTrue(IncognitoMode.on); assertFalse(IncognitoMode.set(false)); assertTrue(IncognitoMode.on)
        prefs.edit().putBoolean("incognito", true).commit(); IncognitoMode.init(context)
        assertTrue(IncognitoMode.set(false)); assertFalse(IncognitoMode.on)
    }
}
