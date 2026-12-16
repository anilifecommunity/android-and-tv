package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.model.*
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
class LegacyTrackerDisconnectTest {
    private lateinit var database: MediaDatabase
    private val name = "tracker-disconnect.db"
    private val local = HistoryEntry(42, "Local play", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    private val seed = HistoryEntry(99, "Remote seed", null, 3.0, provider = "auto", category = "sub", fromRemote = true)
    private val saved = WatchlistEntry(42, "Saved", null, addedAt = 10)
    private val source = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(listOf(local, seed)), "watchlist" to storageJson.encodeToString(listOf(saved)),
        "local_watched" to storageJson.encodeToString(listOf(WatchedEntry(77, "Finished", null, watchedAt = 20))),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(saved, WatchlistEntry(-1, "Native", null)), 30), CustomList("Empty", emptyList(), 40))),
        "custom_list_ops" to storageJson.encodeToString(CustomListOps(deletes = listOf("Obsolete"), removes = mapOf("old" to listOf(55)))),
        "remote_statuses" to storageJson.encodeToString(listOf(RemoteListStatus(42, "CURRENT"), RemoteListStatus(99, "CURRENT"))),
        "remote_scores" to storageJson.encodeToString(listOf(RemoteListScore(42, 8.5))),
        "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(100, 5))),
        "pending_saved_sync" to "[42]", "watch_activity_days" to "{\"100\":2}",
    ))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name); database.importLegacyProfile("profile", source)
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot(profile: String = "profile") = database.transaction(profile) { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun disconnectClearsOnlyTrackerDerivedStateAndRegeneratesCompatibleListIntent() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        database.importLegacyProfile("other", source)
        val other = snapshot("other")
        val lists = SourceListStore(database); val id = lists.page(account).single { it.name == "Keep" }.id
        val manga = MediaRef(MediaKind.MANGA, "al-700", listOf(MediaAlias("anilist:manga", JsonPrimitive(700), true, IdentityProvenance("fixture"))))
        database.transaction("profile") { put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(manga)); put("title", "Manga")
        })) }
        lists.setMember(account, id, manga, true)
        val before = database.transaction("profile") { legacyLibraryState() }
        val clocks = database.transaction("profile") { entities(LocalCollection.PROGRESS) }
        assertTrue(database.transaction("profile") { clearLegacyTrackerState(account) })
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val after = legacyLibraryState()
            assertEquals(listOf(local), after.history); assertEquals(before.watchlist, after.watchlist); assertEquals(before.watched, after.watched)
            assertEquals(before.customLists, after.customLists); assertEquals(before.activityDays, after.activityDays)
            assertTrue(after.remoteStatuses.isEmpty()); assertTrue(after.remoteScores.isEmpty())
            assertTrue(after.dismissals.isEmpty()); assertTrue(after.pendingSavedSync.isEmpty())
            assertEquals(CustomListOps(creates = listOf("Keep", "Empty"), adds = mapOf("keep" to listOf(42))), after.customListOps)
            assertEquals(clocks, entities(LocalCollection.PROGRESS))
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-99")!!.value["currentUnitId"])
            assertNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["currentUnitId"])
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["score"])
            assertNotNull(legacySection("history"))
        }
        assertTrue(SourceListStore(database).members(account, id).contains(manga)); assertEquals(other, snapshot("other"))
        val unchanged = snapshot(); val revision = database.changes.value
        assertFalse(database.transaction("profile") { clearLegacyTrackerState(account) })
        assertEquals(unchanged, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun staleAndNonlocalDisconnectsCannotClearTheNewScope() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { clearLegacyTrackerState(account) }; fail("Stale disconnect accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { clearLegacyTrackerState(current) }; fail("Nonlocal disconnect accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun interruptionRollsBackCleanupAndClaimsWithoutChangingAnilifeCloudBinding() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { clearLegacyTrackerState(account); throw IOException("fixture interruption") }
            fail("Interrupted cleanup committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot()); assertEquals(binding, database.accountScope("profile").binding)
        assertTrue(database.transaction("profile") { clearLegacyTrackerState(account) })
        assertEquals(binding, database.accountScope("profile").binding)
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}
