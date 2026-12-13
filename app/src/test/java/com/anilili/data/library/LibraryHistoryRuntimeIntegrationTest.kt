package com.anilili.data.library

import android.app.Application
import android.content.Context
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.AccountService
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.model.*
import com.anilili.data.storage.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LibraryHistoryRuntimeIntegrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("miruro_library", Context.MODE_PRIVATE)
    private val client = OkHttpClient()
    private val name = "library-history-runtime.db"
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private var profile = "profile"
    private var failReadback = false
    private val row = HistoryEntry(42, "Current title", null, 3.0, provider = "chosen", category = "sub",
        positionMs = 30, durationMs = 100, updatedAt = 20, watchedEpisodes = setOf(1.0),
        resumePoints = mapOf("2.50" to EpisodeResume(40, 100)))
    private val source get() = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(listOf(row)),
        "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved title", null, addedAt = 10))),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", emptyList(), 5))),
    ))
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        AuthManager.init(context); MalAuthManager.init(context, client)
        assertTrue(prefs.edit().clear().putString("history", "untouched recovery input").commit())
        runtime = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted, {
            if (failReadback) throw IOException("Storage readback failed")
            legacyLibraryState()
        })
        LibraryStore.init(context, runtime)
    }
    @After fun close() {
        LibraryStore.init(context)
        database.close(); context.deleteDatabase(name)
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
    }
    private suspend fun stored() = database.transaction("profile") { legacyLibraryState() }

    @Test fun coldRemovalWaitsAndPublishesOnlyTheCommittedHistoryWithoutDeletingSavedClocksOrLists() = runBlocking<Unit> {
        val recovery = prefs.all.toMap()
        val remove = async(start = CoroutineStart.UNDISPATCHED) { LibraryStore.removeHistory(42, false) }
        assertFalse(remove.isCompleted); assertTrue(LibraryStore.history.value.isEmpty())
        runtime.initialize(source); remove.await()
        val state = stored()
        assertTrue(state.history.isEmpty()); assertEquals(state.history, LibraryStore.history.value)
        assertEquals(state.watchlist, LibraryStore.watchlist.value); assertEquals(listOf(42), state.watchlist.map { it.anilistId })
        assertEquals(state.customLists, CustomListStore.lists.value); assertEquals("Keep", state.customLists.single().name)
        database.transaction("profile") {
            assertEquals(40L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
        assertEquals(recovery, prefs.all)
    }

    @Test fun failedRemovalRollsBackAndDoesNotPublishSuccess() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); val shown = LibraryStore.history.value
        failReadback = true
        try { LibraryStore.removeHistory(42); fail("Failed transaction reported success") }
        catch (_: IOException) { }
        failReadback = false
        assertEquals(before, stored()); assertEquals(shown, LibraryStore.history.value)
    }

    @Test fun delayedClearOrRestoreCannotWriteToTheNextProfile() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored(); val ticket = LibraryStore.captureWriteTicket()
        profile = "other"
        try { LibraryStore.clearHistory(ticket); fail("Stale clear succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.restoreHistory(listOf(row.copy(anilistId = 43)), ticket); fail("Stale restore succeeded") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
    }

    @Test fun restoreUsesDatedMergeAndFailureRollsBackEveryCandidate() = runBlocking<Unit> {
        runtime.initialize(source)
        assertEquals(0, LibraryStore.restoreHistory(listOf(row.copy(updatedAt = 10, episodeNumber = 1.0))))
        val newer = row.copy(anilistId = 43, updatedAt = 30)
        assertEquals(1, LibraryStore.restoreHistory(listOf(newer)))
        assertEquals(listOf(43, 42), LibraryStore.history.value.map { it.anilistId })
        assertEquals(40L, LibraryStore.historyFor(43)!!.resumeFor(2.5)!!.positionMs)
        val before = stored()
        try { LibraryStore.restoreHistory(listOf(row.copy(anilistId = 44, updatedAt = 40), row.copy(anilistId = 45, positionMs = -1))); fail("Invalid restore succeeded") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
        database.close(); database = MediaDatabase(context, name)
        assertEquals(before, stored())
    }

    @Test fun confirmedCompletionCannotRemoveANewerRewatchAndClearKeepsPhysicalProgress() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.finishedOnAccount(42, 2)
        assertEquals(listOf(row), LibraryStore.history.value)
        LibraryStore.finishedOnAccount(42, 3)
        assertTrue(LibraryStore.history.value.isEmpty())
        LibraryStore.restoreHistory(listOf(row))
        LibraryStore.clearHistory()
        assertTrue(stored().history.isEmpty()); assertEquals(listOf(42), stored().watchlist.map { it.anilistId })
        database.transaction("profile") { assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")) }
    }

    private fun remote(id: Int, status: String = "CURRENT", progress: Int = 8, score: Double = 7.0,
        lists: List<String> = emptyList(), hidden: Boolean = false) = MediaListEntry(
        progress = progress, status = status, score = score, updatedAt = 30,
        media = Media(id, title = MediaTitle(english = "Remote $id"), episodes = 12),
        customLists = lists, hiddenFromStatusLists = hidden,
    )

    @Test fun accountRefreshCommitsHistoryCachesAndCustomOnlyMembershipTogether() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.hydrateRemoteLibrary(listOf(remote(42), remote(43, lists = listOf("Remote"), hidden = true)),
            listOf("Keep", "Remote"), AccountService.ANILIST)
        val state = stored()
        assertEquals(state.history, LibraryStore.history.value)
        assertEquals(9.0, LibraryStore.historyFor(42)!!.episodeNumber, 0.0)
        assertEquals("chosen", LibraryStore.historyFor(42)!!.provider)
        assertEquals(mapOf(42 to "CURRENT"), LibraryStore.remoteStatuses.value)
        assertEquals(mapOf(42 to 7.0), LibraryStore.remoteScores.value)
        assertEquals(listOf(43), CustomListStore.list("Remote")!!.entries.map { it.anilistId })
        assertNull(LibraryStore.historyFor(43)); assertFalse(LibraryStore.isInWatchlist(43))
        assertEquals(state.customLists, CustomListStore.lists.value)
        assertEquals(state.remoteStatuses.associate { it.anilistId to it.status }, LibraryStore.remoteStatuses.value)
        assertNull(LibraryStore.historyFor(42)!!.resumeFor(2.5))
        database.transaction("profile") {
            assertEquals(40L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
    }

    @Test fun invalidAccountSnapshotRollsBackThePrecedingHistoryAndCacheEdits() = runBlocking<Unit> {
        runtime.initialize(source); val before = stored()
        try {
            LibraryStore.hydrateRemoteLibrary(listOf(remote(42, score = 11.0), remote(43, lists = listOf("New"))),
                listOf("New"), AccountService.ANILIST)
            fail("Invalid snapshot succeeded")
        } catch (_: IllegalArgumentException) { }
        assertEquals(before, stored()); assertEquals(before.history, LibraryStore.history.value)
        assertEquals(before.customLists, CustomListStore.lists.value)
        assertTrue(LibraryStore.remoteStatuses.value.isEmpty()); assertTrue(LibraryStore.remoteScores.value.isEmpty())
    }

    @Test fun cacheEditsPreserveOtherRemoteRowsAndCannotCreateLocalTitlesOrCrossProfiles() = runBlocking<Unit> {
        runtime.initialize(source)
        LibraryStore.updateRemoteStatus(44, " completed "); LibraryStore.updateRemoteScore(45, 8)
        assertEquals(mapOf(44 to "COMPLETED"), LibraryStore.remoteStatuses.value)
        assertEquals(mapOf(45 to 8.0), LibraryStore.remoteScores.value)
        database.transaction("profile") { assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-44")); assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-45")) }
        val before = stored(); val ticket = LibraryStore.captureWriteTicket()
        profile = "other"
        try { LibraryStore.updateRemoteScore(45, 0, ticket); fail("Stale score succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.updateRemoteStatus(44, null, ticket); fail("Stale status succeeded") } catch (_: StaleAccountScopeException) { }
        try { LibraryStore.hydrateRemoteLibrary(listOf(remote(42)), service = null, ticket = ticket); fail("Stale snapshot succeeded") }
        catch (_: StaleAccountScopeException) { }
        profile = "profile"; assertEquals(before, stored())
        failReadback = true
        try { LibraryStore.updateRemoteStatus(44, null); fail("Failed cache write succeeded") } catch (_: IOException) { }
        failReadback = false; assertEquals(before, stored()); assertEquals(mapOf(44 to "COMPLETED"), LibraryStore.remoteStatuses.value)
        LibraryStore.updateRemoteScore(45, 0); LibraryStore.updateRemoteStatus(44, null)
        assertTrue(LibraryStore.remoteStatuses.value.isEmpty()); assertTrue(LibraryStore.remoteScores.value.isEmpty())
    }
}
