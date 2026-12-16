package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LegacyRemoteCacheTest {
    private lateinit var database: MediaDatabase
    private val name = "remote-cache.db"
    private val saved = WatchlistEntry(42, "Saved", null, addedAt = 10)
    private val history = HistoryEntry(42, "Playing", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
            "watchlist" to storageJson.encodeToString(listOf(saved)), "history" to storageJson.encodeToString(listOf(history)),
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(saved), 20))),
            "remote_statuses" to storageJson.encodeToString(listOf(RemoteListStatus(42, "CURRENT"), RemoteListStatus(99, "PAUSED"))),
            "remote_scores" to storageJson.encodeToString(listOf(RemoteListScore(42, 8.5), RemoteListScore(99, 7.5))),
        )))
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun replacementAndClearUpdateOnlyCachedFieldsAndDoNotManufactureRemoteOnlyTitles() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val before = database.transaction("profile") { legacyLibraryState() }
        val statuses = listOf(RemoteListStatus(100, "PLANNING"), RemoteListStatus(42, "COMPLETED"))
        val scores = listOf(RemoteListScore(100, 6.0))
        assertTrue(database.transaction("profile") { replaceLegacyRemoteCache(account, statuses, scores) })
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(statuses, state.remoteStatuses); assertEquals(scores, state.remoteScores)
            assertEquals(before.history, state.history); assertEquals(before.watchlist, state.watchlist); assertEquals(before.customLists, state.customLists)
            assertEquals(1, entities(LocalCollection.LIBRARY).size)
            val library = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42"))
            assertEquals(JsonPrimitive("COMPLETED"), library.value["status"]); assertNull(library.value["score"])
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-100")); assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-99"))
            assertEquals(123L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
        val unchanged = snapshot(); val revision = database.changes.value
        assertFalse(database.transaction("profile") { replaceLegacyRemoteCache(account, statuses, scores) })
        assertEquals(unchanged, snapshot()); assertEquals(revision, database.changes.value)
        assertTrue(database.transaction("profile") { replaceLegacyRemoteCache(account, emptyList(), emptyList()) })
        database.transaction("profile") {
            assertTrue(legacyLibraryState().remoteStatuses.isEmpty()); assertTrue(legacyLibraryState().remoteScores.isEmpty())
            val library = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42"))
            assertNull(library.value["status"]); assertNull(library.value["score"])
            assertEquals(before.history, legacyLibraryState().history); assertNotNull(library.value["savedAt"])
        }
    }

    @Test fun replacementBeyondOnePageKeepsOrderAndCanBeRemovedCompletely() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val statuses = (1000..2000).map { RemoteListStatus(it, "CURRENT") }
        val scores = statuses.map { RemoteListScore(it.anilistId, 7.5) }
        assertTrue(database.transaction("profile") { replaceLegacyRemoteCache(account, statuses, scores) })
        database.transaction("profile") {
            assertEquals(statuses, legacyLibraryState().remoteStatuses); assertEquals(scores, legacyLibraryState().remoteScores)
            assertEquals(1, entities(LocalCollection.LIBRARY).size)
        }
        assertTrue(database.transaction("profile") { replaceLegacyRemoteCache(account, emptyList(), emptyList()) })
        database.transaction("profile") {
            assertTrue(legacyLibraryState().remoteStatuses.isEmpty()); assertTrue(legacyLibraryState().remoteScores.isEmpty())
        }
    }

    @Test fun invalidInputsStaleAccountsAndNonlocalOriginsCannotChangeEitherCache() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        for ((statuses, scores) in listOf(
            listOf(RemoteListStatus(-1, "CURRENT")) to emptyList(),
            listOf(RemoteListStatus(42, "CURRENT"), RemoteListStatus(42, "PAUSED")) to emptyList(),
            emptyList<RemoteListStatus>() to listOf(RemoteListScore(42, 8.0), RemoteListScore(42, 7.0)),
            listOf(RemoteListStatus(42, "COMPLETED")) to listOf(RemoteListScore(42, Double.NaN)),
            emptyList<RemoteListStatus>() to listOf(RemoteListScore(42, 10.1)),
        )) {
            try { database.transaction("profile") { replaceLegacyRemoteCache(account, statuses, scores) }; fail("Invalid replacement accepted") }
            catch (_: IllegalArgumentException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { database.transaction("profile") { replaceLegacyRemoteCache(account, emptyList(), emptyList()) }; fail("Stale response accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { replaceLegacyRemoteCache(current, emptyList(), emptyList()) }; fail("Nonlocal cache write accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptionRollsBackBothCachesCanonicalProjectionAndClaimedOutboxAcrossReopen() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            replaceLegacyRemoteCache(account, listOf(RemoteListStatus(42, "COMPLETED")), listOf(RemoteListScore(42, 9.0)))
            throw IOException("fixture interruption")
        }; fail("Interrupted replacement committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertTrue(database.transaction("profile") { replaceLegacyRemoteCache(account, listOf(RemoteListStatus(42, "COMPLETED")), listOf(RemoteListScore(42, 9.0))) })
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}
