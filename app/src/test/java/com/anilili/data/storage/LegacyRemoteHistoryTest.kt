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
class LegacyRemoteHistoryTest {
    private lateinit var database: MediaDatabase
    private val name = "remote-history.db"
    private fun local(id: Int = 42) = HistoryEntry(id, "Local $id", null, 3.0, provider = "chosen", category = "sub",
        positionMs = 30, durationMs = 1000, updatedAt = 10, resumePoints = mapOf("3" to EpisodeResume(30, 1000), "9" to EpisodeResume(900, 1000), "9.5" to EpisodeResume(95, 1000)))
    private fun remote(id: Int, progress: Int = 8, status: String = "CURRENT", date: Long = 20, total: Int? = 12) =
        MediaListEntry(progress = progress, status = status, updatedAt = date, media = Media(id, title = MediaTitle(english = "Remote $id"), episodes = total))
    private suspend fun seed(history: List<HistoryEntry> = listOf(local()), dismissals: List<DismissedRemoteRow> = emptyList(),
        statuses: List<RemoteListStatus> = listOf(RemoteListStatus(42, "CURRENT"))) {
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(history),
            "dismissed_remote_history" to storageJson.encodeToString(dismissals), "remote_statuses" to storageJson.encodeToString(statuses),
            "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved", null, addedAt = 5))))))
    }
    @Before fun open() {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }
    private suspend fun refresh(entries: List<MediaListEntry>, account: AccountScope? = null): RemoteHistoryMerge {
        val captured = account ?: database.accountScope("profile")
        return database.transaction("profile") { reconcileLegacyRemoteHistory(captured, entries, preferDub = true) }
    }

    @Test fun localAdvancePreservesExactClocksNewerStampsMetadataAndUnrelatedStateAcrossReopen() = runBlocking<Unit> {
        seed()
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:9"))
            put(LocalEntity(row.collection, JsonObject(row.value + ("updatedAt" to JsonPrimitive(100_000)))))
        }
        val saved = database.transaction("profile") { legacyLibraryState().watchlist }
        val result = refresh(listOf(remote(42)))
        val row = result.history.single()
        assertEquals(9.0, row.episodeNumber, 0.0); assertEquals(900L, row.positionMs); assertEquals(20_000L, row.updatedAt)
        assertEquals("Local 42", row.title); assertEquals("chosen", row.provider); assertEquals("sub", row.category); assertFalse(row.fromRemote)
        assertEquals(setOf("9", "9.5"), row.resumePoints.keys); assertEquals((1..8).map(Int::toDouble).toSet(), row.watchedEpisodes)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState(); assertEquals(listOf(row), state.history); assertEquals(saved, state.watchlist)
            assertTrue(state.watched.isEmpty()); assertTrue(state.activityDays.isEmpty())
            val completed = entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value
            assertEquals(30L, completed.getValue("positionMs").jsonPrimitive.long); assertTrue(completed.getValue("completed").jsonPrimitive.boolean)
            assertEquals(100_000L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:9")!!.value.getValue("updatedAt").jsonPrimitive.long)
        }
        val committed = snapshot(); val revision = database.changes.value
        assertTrue(refresh(listOf(remote(42))).reconciled.isEmpty()); assertEquals(committed, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun seededRefreshRewatchAndRemovalNeverReplaceKnownPhysicalClocksWithZero() = runBlocking<Unit> {
        seed(emptyList())
        val account = database.accountScope("profile")
        assertTrue(refresh(listOf(remote(7, 4))).history.single().fromRemote)
        database.transaction("profile") {
            val row = entity(LocalCollection.PROGRESS, "ANIME:al-7:unit:legacy-episode:5")!!
            put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject { put("positionMs", 500); put("durationMs", 1000); put("updatedAt", 90_000) })))
        }
        val revision = database.changes.value
        assertEquals(500L, refresh(listOf(remote(7, 4))).history.single().positionMs)
        assertEquals(revision, database.changes.value)
        val rewatch = refresh(listOf(remote(7, 2, "REPEATING", 30))).history.single()
        assertEquals(3.0, rewatch.episodeNumber, 0.0); assertEquals(setOf(1.0, 2.0), rewatch.watchedEpisodes); assertEquals("dub", rewatch.category)
        assertTrue(refresh(emptyList()).history.isEmpty())
        database.transaction("profile") {
            assertEquals(500L, entity(LocalCollection.PROGRESS, "ANIME:al-7:unit:legacy-episode:5")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-7")!!.value["currentUnitId"])
        }
        assertEquals(account, database.accountScope("profile"))
    }

    @Test fun dismissalAdoptionAndLapseCommitTogetherWhileCustomOnlyRowsNeverSeed() = runBlocking<Unit> {
        seed(emptyList(), listOf(DismissedRemoteRow(42), DismissedRemoteRow(7, 3)))
        val first = refresh(listOf(remote(42, 4), remote(7, 3), remote(9).copy(hiddenFromStatusLists = true)))
        assertTrue(first.history.isEmpty()); assertEquals(listOf(DismissedRemoteRow(42, 4), DismissedRemoteRow(7, 3)), first.dismissals)
        val second = refresh(listOf(remote(42, 5), remote(7, 3)))
        assertEquals(listOf(42), second.history.map { it.anilistId }); assertEquals(listOf(DismissedRemoteRow(7, 3)), second.dismissals)
        database.transaction("profile") {
            assertEquals(second.dismissals, legacyLibraryState().dismissals)
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-9"))
        }
    }

    @Test fun finishedMovesAndLeftoversReturnRemovalReceiptWithoutMistakingRewatchOrAddingActivity() = runBlocking<Unit> {
        val rewatch = local(7).copy(episodeNumber = 2.0, watchedEpisodes = setOf(1.0))
        val leftover = local(8).copy(episodeNumber = 12.0, watchedEpisodes = setOf(12.0))
        seed(listOf(local(), rewatch, leftover), statuses = listOf(RemoteListStatus(42, "CURRENT"), RemoteListStatus(7, "COMPLETED"), RemoteListStatus(8, "COMPLETED")))
        val result = refresh(listOf(remote(42, 12, "COMPLETED"), remote(7, 12, "COMPLETED"), remote(8, 12, "COMPLETED")))
        assertEquals(listOf(42, 8), result.finishedElsewhere); assertEquals(listOf(rewatch), result.history)
        database.transaction("profile") {
            assertTrue(legacyLibraryState().activityDays.isEmpty()); assertTrue(legacyLibraryState().dismissals.isEmpty())
            assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3"))
        }
    }

    @Test fun sharedCapAndCompactInferenceRetainCanonicalClocksWithoutExpandingLargeCounts() = runBlocking<Unit> {
        seed((1..100).map { local(it).copy(updatedAt = it.toLong()) })
        val result = refresh(listOf(remote(101, 1_000_000, date = 1000, total = null)))
        assertEquals(100, result.history.size); assertEquals(101, result.history.first().anilistId)
        assertEquals(1_000_001.0, result.history.first().inferredWatchedBefore!!, 0.0)
        assertTrue(result.history.first().watchedEpisodes.isEmpty())
        database.transaction("profile") {
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-1")!!.value["currentUnitId"])
            assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-1:unit:legacy-episode:3"))
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-101")!!.portableValue()["legacyWatchedBefore"])
            assertTrue(entities(LocalCollection.PROGRESS).size < 500)
        }
    }

    @Test fun invalidSnapshotsStaleScopesAndNonlocalOriginsCannotPartiallyRefresh() = runBlocking<Unit> {
        seed(); val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        for (invalid in listOf(remote(0), remote(42, -1), remote(42, date = Long.MAX_VALUE), remote(42, total = -1))) {
            try { refresh(listOf(remote(9), invalid)); fail("Invalid remote snapshot accepted") } catch (_: IllegalArgumentException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { refresh(listOf(remote(9)), account); fail("Stale scope accepted") } catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { reconcileLegacyRemoteHistory(current, listOf(remote(9)), false) }; fail("Nonlocal refresh accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptedHistoryAndDismissalChangesRollbackWithClaimedOutboxAcrossReopen() = runBlocking<Unit> {
        seed(dismissals = listOf(DismissedRemoteRow(9, 1)))
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            reconcileLegacyRemoteHistory(account, listOf(remote(42), remote(9, 2)), false); throw IOException("fixture interruption")
        }; fail("Interrupted refresh committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        refresh(listOf(remote(42), remote(9, 2)))
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)) }
    }
}
