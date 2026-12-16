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
class LegacyHistoryRestoreTest {
    private lateinit var database: MediaDatabase
    private val name = "history-restore.db"
    private fun row(id: Int, date: Long = 10) = HistoryEntry(id, "Title $id", null, 3.0,
        provider = "provider", category = "sub", positionMs = 120, durationMs = 1000, updatedAt = date,
        watchedEpisodes = setOf(1.0), unwatchedEpisodes = setOf(2.0), inferredWatchedBefore = 3.0,
        resumePoints = mapOf("1.5" to EpisodeResume(15, 100), "3" to EpisodeResume(120, 1000)))
    private fun source(rows: List<HistoryEntry>) = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(rows),
        "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved", null, addedAt = 5))),
        "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(42, 2))),
    ))
    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun state() = database.transaction("profile") { legacyLibraryState() }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }
    private suspend fun restore(entries: List<HistoryEntry>, account: AccountScope? = null): Int {
        val captured = account ?: database.accountScope("profile")
        return database.transaction("profile") { restoreLegacyHistory(captured, entries) }
    }

    @Test fun datedMergeUsesLocalOnTiesDeduplicatesAndPreservesUnrelatedStateAfterReopen() = runBlocking<Unit> {
        val local = listOf(row(42, 20), row(7, 30))
        database.importLegacyProfile("profile", source(local))
        val before = state()
        val newer = row(42, 40).copy(episodeNumber = 4.5, watchedEpisodes = emptySet(), inferredWatchedBefore = null,
            unwatchedEpisodes = setOf(1.0, 2.0), positionMs = 450, resumePoints = mapOf("4.5" to EpisodeResume(450, 1000)))
        val entries = listOf(row(42, 19), row(7, 30).copy(title = "Losing tie"), row(9, 35), newer, row(9, 34))
        assertEquals(2, restore(entries))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        val actual = state()
        assertEquals(listOf(newer, row(9, 35), local[1]), actual.history)
        assertEquals(before.watchlist, actual.watchlist); assertEquals(before.dismissals, actual.dismissals)
        assertEquals(before.activityDays, actual.activityDays); assertEquals(before.watched, actual.watched)
        val committed = snapshot(); val revision = database.changes.value
        assertEquals(0, restore(entries)); assertEquals(committed, snapshot()); assertEquals(revision, database.changes.value)
        database.transaction("profile") {
            assertEquals(15L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:1.5")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertFalse(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:1")!!.value.getValue("completed").jsonPrimitive.boolean)
        }
    }

    @Test fun finalCapIsAppliedBeforeWritingWinnersAndNeverTouchesEvictedBackupTitles() = runBlocking<Unit> {
        val local = (1..100).map { row(it, 1000L + it) }
        database.importLegacyProfile("profile", source(local))
        // Every existing row remains a winner with a new date. A sequential writer's cap could
        // evict not-yet-replaced rows and lose their previous explicit state.
        val replacements = local.map { it.copy(updatedAt = it.updatedAt + 1000, watchedEpisodes = emptySet(), unwatchedEpisodes = emptySet(),
            resumePoints = emptyMap(), inferredWatchedBefore = null) }
        assertEquals(100, restore(replacements + row(101, 1)))
        database.transaction("profile") {
            assertEquals(replacements.reversed(), legacyLibraryState().history)
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-101"))
            for (id in 1..100) {
                val flag = entity(LocalCollection.ANIME_LOCAL, "unit:$id:legacy-episode:1")!!.value
                assertFalse(flag.getValue("watched").jsonPrimitive.boolean)
            }
        }
        assertEquals(1, restore(listOf(row(102, 10_000))))
        database.transaction("profile") {
            assertEquals(100, legacyLibraryState().history.size)
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-1")!!.value["currentUnitId"])
            assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-1:unit:legacy-episode:1.5"))
        }
    }

    @Test fun hiddenNewerAndEqualClocksFlagsAndInferenceSurviveAnOlderRestore() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source(listOf(row(42, 200))))
        val account = database.accountScope("profile")
        database.transaction("profile") { removeLegacyHistory(account, setOf(42)) }
        val backup = row(42, 100).copy(positionMs = 1, watchedEpisodes = emptySet(), unwatchedEpisodes = emptySet(),
            resumePoints = mapOf("3" to EpisodeResume(1, 1000)), inferredWatchedBefore = null)
        assertEquals(1, restore(listOf(backup)))
        val actual = state().history.single()
        assertEquals(100L, actual.updatedAt); assertEquals(120L, actual.positionMs)
        assertEquals(setOf(1.0), actual.watchedEpisodes); assertEquals(setOf(2.0), actual.unwatchedEpisodes)
        assertEquals(3.0, actual.inferredWatchedBefore!!, 0.0); assertEquals(EpisodeResume(15, 100), actual.resumePoints["1.5"])
        val committed = snapshot(); val revision = database.changes.value
        assertEquals(0, restore(listOf(backup))); assertEquals(committed, snapshot()); assertEquals(revision, database.changes.value)
        // Equal unit dates also keep the current device's explicit correction.
        database.transaction("profile") { removeLegacyHistory(account, setOf(42)) }
        assertEquals(1, restore(listOf(backup.copy(updatedAt = 200))))
        assertEquals(setOf(1.0), state().history.single().watchedEpisodes)
    }

    @Test fun hiddenFlagPaginationAndDisplayCapRetainAllClocks() = runBlocking<Unit> {
        val many = row(42, 10).copy(watchedEpisodes = (1..1002).map(Int::toDouble).toSet(), unwatchedEpisodes = emptySet(),
            inferredWatchedBefore = null, resumePoints = emptyMap())
        database.importLegacyProfile("profile", source(listOf(many)))
        val account = database.accountScope("profile")
        database.transaction("profile") { removeLegacyHistory(account, setOf(42)) }
        val restored = row(42, MAX_JSON_INTEGER).copy(episodeNumber = 2000.0, watchedEpisodes = emptySet(), unwatchedEpisodes = emptySet(),
            inferredWatchedBefore = null, resumePoints = (1..30).associate { it.toString() to EpisodeResume(it * 10L, 1000) })
        assertEquals(1, restore(listOf(restored)))
        database.transaction("profile") {
            val current = legacyLibraryState().history.single()
            assertTrue(current.watchedEpisodes.isEmpty())
            assertEquals((7..30).map(Int::toString).toSet(), current.resumePoints.keys)
            assertFalse(entity(LocalCollection.ANIME_LOCAL, "unit:42:legacy-episode:999")!!.value.getValue("watched").jsonPrimitive.boolean)
            for (number in 1..30) assertEquals(number * 10L,
                entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:$number")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
    }

    @Test fun invalidLosingCandidatesStaleScopeAndNonlocalOriginsLeaveNoPartialRestore() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source(listOf(row(42, 100))))
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        for (invalid in listOf(row(42, 1).copy(episodeNumber = Double.NaN), row(42, -1), row(42, 1).copy(positionMs = -1),
            row(42, 1).copy(resumePoints = mapOf("1" to EpisodeResume(1, 2), "1.0" to EpisodeResume(3, 4))),
            row(42, 1).copy(resumePoints = mapOf("4" to EpisodeResume(1, Long.MAX_VALUE))),
            row(42, 1).copy(provider = "x".repeat(2049)), row(42, 1).copy(unwatchedEpisodes = setOf(Double.POSITIVE_INFINITY)))) {
            try { restore(listOf(row(9, 200), invalid)); fail("Invalid losing candidate accepted") } catch (_: IllegalArgumentException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { restore(listOf(row(9, 200)), account); fail("Stale scope accepted") } catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { restoreLegacyHistory(current, listOf(row(9, 200))) }
                fail("Nonlocal restore accepted") } catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun failedCommitPreservesClaimedIntentsAndAllRowsAcrossReopen() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source(listOf(row(42))))
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertEquals(2, restoreLegacyHistory(account, listOf(row(42, 200), row(7, 300)))); throw IOException("fixture interruption")
        }; fail("Interrupted restore committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertEquals(2, restore(listOf(row(42, 200), row(7, 300))))
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)) }
    }
}
