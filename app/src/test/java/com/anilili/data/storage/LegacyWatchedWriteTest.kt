package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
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
class LegacyWatchedWriteTest {
    private lateinit var database: MediaDatabase
    private val name = "watched-write.db"
    private val saved = WatchlistEntry(42, "Saved", null, addedAt = 10)
    private val mark = WatchedEntry(42, "Finished", null, "TV", 80, 12, 50)
    private val older = WatchedEntry(77, "Earlier", null, watchedAt = 20)
    private val history = HistoryEntry(42, "Playing", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
            "watchlist" to storageJson.encodeToString(listOf(saved)), "history" to storageJson.encodeToString(listOf(history)),
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(saved), 5))),
            "local_watched" to storageJson.encodeToString(listOf(older)), "watch_activity_days" to "{\"100\":2}",
        )))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun fullTitleMarkCommitsSaveAndContinueRemovalWithoutLosingClocksOrCustomMembership() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val preferred = legacyAndroidAnimeRef(42).copy(aliases = legacyAndroidAnimeRef(42).aliases +
            MediaAlias("mal:anime", JsonPrimitive(900), true, IdentityProvenance("fixture")))
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42"))
            put(LocalEntity(row.collection, JsonObject(row.value + ("ref" to storageJson.encodeToJsonElement(preferred)))))
        }
        val before = database.transaction("profile") { legacyLibraryState() }
        assertTrue(IncognitoMode.set(true))
        val revision = database.changes.value
        assertTrue(database.transaction("profile") { editLegacyWatched(account, mark, true, true, true) })
        assertEquals(revision + 1, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(listOf(42, 77), state.watched.map { it.anilistId }); assertTrue(state.watched.first().watchedAt > 50)
            assertEquals(mark.copy(watchedAt = state.watched.first().watchedAt), state.watched.first())
            assertTrue(state.watchlist.isEmpty()); assertTrue(state.history.isEmpty())
            assertEquals(before.customLists, state.customLists); assertEquals(before.activityDays, state.activityDays)
            assertEquals(listOf(42), state.pendingSavedSync); assertTrue(state.dismissals.isEmpty())
            val library = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42"))
            assertEquals(preferred, library.ref); assertNotNull(library.value["watchedAt"])
            assertEquals(123L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
        val unchanged = snapshot(); val noChange = database.changes.value
        assertFalse(database.transaction("profile") { editLegacyWatched(account, mark, true, true, true) })
        assertEquals(unchanged, snapshot()); assertEquals(noChange, database.changes.value)
        assertTrue(database.transaction("profile") { editLegacyWatched(account, mark, false, true, true) })
        database.transaction("profile") {
            assertEquals(listOf(older), legacyLibraryState().watched)
            assertTrue(legacyLibraryState().watchlist.isEmpty()); assertTrue(legacyLibraryState().history.isEmpty())
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["watchedAt"])
        }
    }

    @Test fun episodeMarkCanRetainContinueAndNativeMarksNeverQueueProviderSavedDelivery() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        assertTrue(database.transaction("profile") { editLegacyWatched(account, mark, true, false, false) })
        database.transaction("profile") {
            assertEquals(listOf(history), legacyLibraryState().history)
            assertTrue(legacyLibraryState().pendingSavedSync.isEmpty()); assertEquals(mapOf(100L to 2), legacyLibraryState().activityDays)
        }
        val native = WatchedEntry(-1, "Native", null)
        database.transaction("profile") {
            changeLegacySaves(account, listOf(WatchlistEntry(-1, "Native", null)), emptySet(), true)
            assertTrue(editLegacyWatched(account, native, true, true, true))
            assertTrue(legacyLibraryState().pendingSavedSync.isEmpty())
        }
    }

    @Test fun backupMergePreservesExistingMarksAndKeepsSaveHistoryAndImportedTimes() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val before = database.transaction("profile") { legacyLibraryState() }
        assertEquals(1, database.transaction("profile") { importLegacyWatched(account, listOf(older.copy(title = "Ignored"), mark, mark.copy(title = "Duplicate"))) })
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(listOf(older, mark), state.watched); assertEquals(before.watchlist, state.watchlist)
            assertEquals(before.history, state.history); assertEquals(before.customLists, state.customLists)
        }
        val revision = database.changes.value
        assertEquals(0, database.transaction("profile") { importLegacyWatched(account, listOf(mark)) })
        assertEquals(revision, database.changes.value)
        assertTrue(database.transaction("profile") { settleLegacyWatched(account, listOf(mark.copy(watchedAt = 49))) }.isEmpty())
        assertEquals(setOf(42), database.transaction("profile") { settleLegacyWatched(account, listOf(mark)) })
        database.transaction("profile") {
            assertEquals(listOf(older), legacyLibraryState().watched)
            assertEquals(before.watchlist, legacyLibraryState().watchlist); assertEquals(before.history, legacyLibraryState().history)
        }
    }

    @Test fun invalidBatchesAndStaleAccountsOrOriginsCannotChangeMarks() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { importLegacyWatched(account, listOf(mark, mark.copy(anilistId = 99, watchedAt = -1))) }; fail("Invalid batch accepted") }
        catch (_: IllegalArgumentException) { }
        try { database.transaction("profile") { editLegacyWatched(account, mark.copy(episodes = -1), true, true, true) }; fail("Invalid mark accepted") }
        catch (_: IllegalArgumentException) { }
        try { database.transaction("profile") { settleLegacyWatched(account, listOf(older, older)) }; fail("Ambiguous acknowledgment accepted") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { database.transaction("profile") { editLegacyWatched(account, mark, true, true, true) }; fail("Stale mark accepted") }
        catch (_: StaleAccountScopeException) { }
        try { database.transaction("profile") { importLegacyWatched(account, listOf(mark)) }; fail("Stale import accepted") }
        catch (_: StaleAccountScopeException) { }
        try { database.transaction("profile") { settleLegacyWatched(account, listOf(older)) }; fail("Stale delivery accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { editLegacyWatched(current, mark, true, true, true) }; fail("Nonlocal mark accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptionRollsBackMarkSaveHistoryAndClaimedOutboxAcrossReopen() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { editLegacyWatched(account, mark, true, true, true); throw IOException("fixture interruption") }
            fail("Interrupted edit committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertTrue(database.transaction("profile") { editLegacyWatched(account, mark, true, true, true) })
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}
