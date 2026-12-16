package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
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
class LegacySavedHydrationTest {
    private lateinit var database: MediaDatabase
    private val name = "saved-hydration.db"
    private val saved = listOf(WatchlistEntry(42, "Old remote title", null, addedAt = 10),
        WatchlistEntry(77, "Local only", null, addedAt = 20), WatchlistEntry(88, "Removed remotely", null, addedAt = 30),
        WatchlistEntry(-1, "Native", null, addedAt = 40))
    private val history = HistoryEntry(77, "Newer canonical playback title", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    private val remote = listOf(WatchlistEntry(42, "Fresh remote title", "https://example.org/fresh.jpg", "TV", 80), WatchlistEntry(99, "Remote new", null))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
            "watchlist" to storageJson.encodeToString(saved), "history" to storageJson.encodeToString(listOf(history)),
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(saved[2]), 5))), "pending_saved_sync" to "[42,88]",
        )))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun remoteMergeKeepsLocalOrderTimesIndependentCanonicalMetadataAndRetryIntent() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        // This title was delivered before a later remote deletion; pending local choices below win until ACK.
        database.transaction("profile") { settleLegacySaves(account, mapOf(88 to true)) }
        val before = database.transaction("profile") { legacyLibraryState() }
        val untouched = database.transaction("profile") { entity(LocalCollection.LIBRARY, "ANIME:al-77") }
        assertTrue(IncognitoMode.set(true))
        assertTrue(database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) })
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(listOf(42, 77, -1, 99), state.watchlist.map { it.anilistId })
            assertEquals(remote.first().copy(addedAt = 10), state.watchlist.first())
            assertEquals(saved[1], state.watchlist[1]); assertEquals(saved[3], state.watchlist[2]); assertTrue(state.watchlist.last().addedAt > 40)
            assertEquals(before.history, state.history); assertEquals(before.customLists, state.customLists)
            assertEquals(before.pendingSavedSync, state.pendingSavedSync); assertTrue(state.remoteStatuses.isEmpty())
            assertEquals(untouched, entity(LocalCollection.LIBRARY, "ANIME:al-77"))
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-88")!!.value["savedAt"])
            assertEquals(JsonPrimitive("Fresh remote title"), entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["title"])
        }
        val unchanged = snapshot(); val revision = database.changes.value
        assertFalse(database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) })
        assertEquals(unchanged, snapshot()); assertEquals(revision, database.changes.value)
        assertFalse(database.transaction("profile") { hydrateLegacySaves(account, emptyList(), emptySet(), setOf(42, 99)) })
        assertEquals(unchanged, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun inFlightRemoteReadCannotErasePendingSavesOrResurrectPendingUnsaves() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) }
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(listOf(42, 77, 88, -1, 99), state.watchlist.map { it.anilistId })
            assertEquals(30L, state.watchlist.first { it.anilistId == 88 }.addedAt)
            assertEquals(listOf(42, 88), state.pendingSavedSync)
            changeLegacySaves(account, emptyList(), setOf(42), true)
        }
        database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) }
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertFalse(state.watchlist.any { it.anilistId == 42 }); assertTrue(state.watchlist.any { it.anilistId == 88 })
            assertEquals(listOf(42, 88), state.pendingSavedSync)
            assertEquals(setOf(88), settleLegacySaves(account, mapOf(88 to true)))
        }
        // A new read after that acknowledgment can follow a subsequent removal on the account.
        database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            assertFalse(legacyLibraryState().watchlist.any { it.anilistId in setOf(42, 88) })
            assertEquals(listOf(42), legacyLibraryState().pendingSavedSync)
        }
    }

    @Test fun invalidLaterCardsAndStaleOrNonlocalResponsesCannotPartiallyReconcile() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            hydrateLegacySaves(account, remote + WatchlistEntry(100, "Invalid", null, averageScore = 101), setOf(42, 99, 100), setOf(42, 88))
        }; fail("Invalid hydration accepted") } catch (_: IllegalArgumentException) { }
        try { database.transaction("profile") { hydrateLegacySaves(account, listOf(saved.last()), emptySet(), emptySet()) }; fail("Native remote card accepted") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) }; fail("Stale hydration accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { hydrateLegacySaves(current, remote, setOf(42, 99), setOf(42, 88)) }; fail("Nonlocal hydration accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptedReconciliationRetainsClaimsAndAllSavedOwnersAfterReopen() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertTrue(hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88))); throw IOException("fixture interruption")
        }; fail("Interrupted hydration committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertTrue(database.transaction("profile") { hydrateLegacySaves(account, remote, setOf(42, 99), setOf(42, 88)) })
        database.transaction("profile") {
            assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable })
            assertEquals(listOf(42, 88), legacyLibraryState().pendingSavedSync)
        }
    }
}
