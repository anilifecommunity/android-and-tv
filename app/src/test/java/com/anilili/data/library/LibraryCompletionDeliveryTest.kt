package com.anilili.data.library

import android.app.Application
import android.content.Context
import com.anilili.data.privacy.IncognitoMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LibraryCompletionDeliveryTest {
    private val current = HistoryEntry(42, "Title", null, 2.0, provider = "chosen", category = "sub", updatedAt = 100, watchedEpisodes = setOf(1.0))
    private suspend fun init(row: HistoryEntry?) {
        val context = RuntimeEnvironment.getApplication()
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        val prefs = context.getSharedPreferences("miruro_library", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().putString("history", Json.encodeToString(listOfNotNull(row)))
            .putString("watchlist", "[]").putString("local_watched", "[]").putString("watch_activity_days", "{}")
            .putString("dismissed_remote_history", "[]").commit())
        LibraryStore.init(context)
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false) }
    private fun snapshot() = RuntimeEnvironment.getApplication().getSharedPreferences("miruro_library", Context.MODE_PRIVATE).all.toMap()

    @Test fun newCompletionIsEligibleOnceAndLateFinalCallbackIsRejected() = runBlocking<Unit> {
        init(current)
        assertTrue(LibraryStore.markEpisodeWatched(42, 2.0, 3.0, "Next", false))
        assertEquals(3.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
        assertEquals(1, WatchActivityStore.days.value.values.sum())
        val before = snapshot()
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, null, null, true, 2))
        assertEquals(before, snapshot()); assertTrue(LocalWatchedStore.entries.value.isEmpty())
    }

    @Test fun alreadyCountedEpisodeCanAdvanceWithoutAnotherDeliveryOrActivityEvent() = runBlocking<Unit> {
        init(current.copy(watchedEpisodes = setOf(1.0, 2.0)))
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, null, null, false))
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, 3.0, "Next", false))
        assertEquals(3.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
        assertTrue(WatchActivityStore.days.value.isEmpty())
    }

    @Test fun finalizingAnAlreadyCountedRowRemainsEligibleOnce() = runBlocking<Unit> {
        init(current.copy(watchedEpisodes = setOf(1.0, 2.0)))
        assertTrue(LibraryStore.markEpisodeWatched(42, 2.0, null, null, true, 2))
        assertNull(LibraryStore.historyFor(42)); assertEquals(42, LocalWatchedStore.entries.value.single().anilistId)
        val before = snapshot()
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, null, null, true, 2))
        assertEquals(before, snapshot()); assertTrue(WatchActivityStore.days.value.isEmpty())
    }

    @Test fun privateAndMissingRowsAreNeverEligible() = runBlocking<Unit> {
        init(current); assertTrue(IncognitoMode.set(true)); val before = snapshot()
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, 3.0, null, false)); assertEquals(before, snapshot())
        init(null)
        assertFalse(LibraryStore.markEpisodeWatched(42, 2.0, null, null, true, 2))
    }
}
