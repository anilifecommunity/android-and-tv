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
class LegacySavedWriteTest {
    private lateinit var database: MediaDatabase
    private val name = "saved-write.db"
    private val existing = listOf(WatchlistEntry(42, "First", null, addedAt = 5), WatchlistEntry(77, "Second", null, addedAt = 10))
    private val addition = WatchlistEntry(88, "New", null, "MOVIE", 80, 999)
    private val source = LegacyMediaSnapshot(mapOf(
        "watchlist" to storageJson.encodeToString(existing),
        "history" to storageJson.encodeToString(listOf(HistoryEntry(42, "Playing", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456))),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(existing.first()), 20))),
        "pending_saved_sync" to "[42]",
    ))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        database.importLegacyProfile("profile", source)
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun batchChangesPreserveExistingOrderTimesAliasesAndIndependentHistoryAndLists() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val preferred = legacyAndroidAnimeRef(88).copy(aliases = legacyAndroidAnimeRef(88).aliases +
            MediaAlias("mal:anime", JsonPrimitive(900), true, IdentityProvenance("fixture")))
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(preferred)); put("title", "Old title"); put("score", 8.5)
            }))
        }
        val before = database.transaction("profile") { legacyLibraryState() }
        assertTrue(IncognitoMode.set(true))
        val revision = database.changes.value
        assertEquals(setOf(88, 99, 42), database.transaction("profile") {
            changeLegacySaves(account, listOf(addition, addition.copy(title = "Duplicate ignored"), WatchlistEntry(99, "Other new", null), existing.last().copy(title = "Do not replace")), setOf(42), true)
        })
        assertEquals(revision + 1, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(listOf(88, 99, 77), state.watchlist.map { it.anilistId })
            assertEquals("New", state.watchlist.first().title); assertEquals(80, state.watchlist.first().averageScore)
            assertTrue(state.watchlist.first().addedAt > 999); assertEquals(existing.last(), state.watchlist.last())
            assertEquals(before.history, state.history); assertEquals(before.customLists, state.customLists)
            assertEquals(listOf(42, 88, 99), state.pendingSavedSync)
            assertNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["currentUnitId"])
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["savedAt"])
            val library = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-88"))
            assertEquals(preferred, library.ref); assertEquals(JsonPrimitive(8.5), library.value["score"])
        }
        val unchanged = snapshot(); val noChange = database.changes.value
        assertTrue(database.transaction("profile") { changeLegacySaves(account, listOf(addition), setOf(1234), true) }.isEmpty())
        assertEquals(unchanged, snapshot()); assertEquals(noChange, database.changes.value)
    }

    @Test fun pendingDeliveryPrecedesSuccessAndOnlyMatchingAcknowledgmentsSettle() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        assertEquals(setOf(42), database.transaction("profile") { changeLegacySaves(account, emptyList(), setOf(42), true) })
        val before = snapshot(); val revision = database.changes.value
        assertTrue(database.transaction("profile") { settleLegacySaves(account, mapOf(42 to true, 77 to true)) }.isEmpty())
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        assertEquals(setOf(42), database.transaction("profile") { settleLegacySaves(account, mapOf(42 to false)) })
        assertTrue(database.transaction("profile") { legacyLibraryState().pendingSavedSync.isEmpty() })
        assertEquals(setOf(42), database.transaction("profile") { changeLegacySaves(account, listOf(existing.first()), emptySet(), true) })
        assertTrue(database.transaction("profile") { settleLegacySaves(account, mapOf(42 to false)) }.isEmpty())
        assertEquals(setOf(42), database.transaction("profile") { settleLegacySaves(account, mapOf(42 to true)) })
        assertTrue(database.transaction("profile") { settleLegacySaves(account, mapOf(42 to true)) }.isEmpty())
    }

    @Test fun providerPolicyAndNativeIdsCannotQueueIneligibleDelivery() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        assertEquals(setOf(88), database.transaction("profile") { changeLegacySaves(account, listOf(addition), emptySet(), false) })
        val native = WatchlistEntry(-1, "Native", null)
        assertEquals(setOf(-1), database.transaction("profile") { changeLegacySaves(account, listOf(native), emptySet(), true) })
        assertEquals(setOf(-1), database.transaction("profile") { changeLegacySaves(account, emptyList(), setOf(-1), true) })
        database.transaction("profile") { assertEquals(listOf(42), legacyLibraryState().pendingSavedSync) }
    }

    @Test fun deliveryPreflightPersistsExistingAndRemovedIdsWithoutChangingCanonicalData() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val before = database.transaction("profile") { entities(LocalCollection.LIBRARY) }
        assertTrue(database.transaction("profile") { queueLegacySavedDelivery(account, listOf(77, 99, -1, 77)) })
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            assertEquals(listOf(42, 77, 99), legacyLibraryState().pendingSavedSync)
            assertEquals(before, entities(LocalCollection.LIBRARY)); assertTrue(outbox(true).isEmpty())
        }
        val unchanged = snapshot(); val revision = database.changes.value
        assertFalse(database.transaction("profile") { queueLegacySavedDelivery(account, listOf(42, 77, 99, -1)) })
        try { database.transaction("profile") { queueLegacySavedDelivery(account, listOf(88, 0)) }; fail("Zero tracker ID accepted") }
        catch (_: IllegalArgumentException) { }
        assertEquals(unchanged, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun invalidBatchLateAccountsAndNonlocalOriginsCannotPublishChanges() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { changeLegacySaves(account, listOf(addition), setOf(88), true) }; fail("Conflicting desired state accepted") }
        catch (_: IllegalArgumentException) { }
        try { database.transaction("profile") { changeLegacySaves(account, listOf(addition, addition.copy(anilistId = 99, averageScore = 101)), emptySet(), true) }; fail("Invalid later row accepted") }
        catch (_: IllegalArgumentException) { }
        try { database.transaction("profile") { settleLegacySaves(account, mapOf(-1 to true)) }; fail("Native acknowledgment accepted") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { database.transaction("profile") { changeLegacySaves(account, listOf(addition), emptySet(), true) }; fail("Stale write accepted") }
        catch (_: StaleAccountScopeException) { }
        try { database.transaction("profile") { settleLegacySaves(account, mapOf(42 to true)) }; fail("Stale acknowledgment accepted") }
        catch (_: StaleAccountScopeException) { }
        try { database.transaction("profile") { queueLegacySavedDelivery(account, listOf(77)) }; fail("Stale preflight accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { changeLegacySaves(current, listOf(addition), emptySet(), true) }; fail("Nonlocal write accepted") }
            catch (_: IllegalStateException) { }
            try { database.transaction("profile", origin, binding) { settleLegacySaves(current, mapOf(42 to true)) }; fail("Nonlocal acknowledgment accepted") }
            catch (_: IllegalStateException) { }
            try { database.transaction("profile", origin, binding) { queueLegacySavedDelivery(current, listOf(77)) }; fail("Nonlocal preflight accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptionAndQueueOverflowRollbackAllRowsAndClaimedDeliveryAcrossReopen() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            changeLegacySaves(account, listOf(addition), setOf(42), true); throw IOException("fixture interruption")
        }; fail("Interrupted batch committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "pending:42"))
            put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(Int.MAX_VALUE)))))
        }
        val full = snapshot(); val fullRevision = database.changes.value
        try { database.transaction("profile") { queueLegacySavedDelivery(account, listOf(88)) }; fail("Preflight queue overflow accepted") }
        catch (_: IllegalStateException) { }
        try { database.transaction("profile") { changeLegacySaves(account, listOf(addition), setOf(42), true) }; fail("Queue overflow accepted") }
        catch (_: IllegalStateException) { }
        assertEquals(full, snapshot()); assertEquals(fullRevision, database.changes.value)
        assertEquals(setOf(88, 42), database.transaction("profile") { changeLegacySaves(account, listOf(addition), setOf(42), false) })
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}
