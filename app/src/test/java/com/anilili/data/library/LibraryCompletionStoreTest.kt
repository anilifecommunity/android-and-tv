package com.anilili.data.library

import android.app.Application
import android.content.Context
import com.anilili.data.privacy.IncognitoMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LibraryCompletionStoreTest {
    @Test fun staleFinalCallbackCannotFinishUnsaveOrAlterTheCurrentEpisode() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false)); assertFalse(IncognitoMode.on)
        val json = Json { encodeDefaults = true }
        val current = HistoryEntry(42, "Current title", null, 3.0, "Current episode", "auto", "SUB",
            1234, 9999, 100, setOf(1.0), resumePoints = mapOf("3" to EpisodeResume(1234, 9999)))
        val saved = WatchlistEntry(42, "Saved title", null, addedAt = 50)
        val prefs = context.getSharedPreferences("miruro_library", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("history", json.encodeToString(listOf(current)))
            .putString("watchlist", json.encodeToString(listOf(saved))).putString("local_watched", "[]")
            .putString("watch_activity_days", "{\"20784\":2}").putString("dismissed_remote_history", "[]").commit())
        LibraryStore.init(context)
        val before = prefs.all.toMap()
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, null, null, seriesCompleted = true, totalEpisodes = 2))
        assertEquals(before, prefs.all)
        assertEquals(listOf(current), LibraryStore.history.value)
        assertEquals(listOf(saved), LibraryStore.watchlist.value)
        assertTrue(LocalWatchedStore.entries.value.isEmpty())
        assertEquals(mapOf(20784L to 2), WatchActivityStore.days.value)
    }
}
