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
class LegacyEpisodeEditTest {
    private lateinit var database: MediaDatabase
    private val name = "episode-edit.db"
    private val history = HistoryEntry(42, "Title", null, 2.0, provider = "chosen", category = "dub", positionMs = 200, durationMs = 1000,
        watchedEpisodes = setOf(1.0), resumePoints = mapOf("2" to EpisodeResume(200, 1000), "3" to EpisodeResume(300, 1000)))
    private val stops = listOf(EpisodeStop(1.0), EpisodeStop(2.0), EpisodeStop(3.0))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name); IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun seed(row: HistoryEntry = history) = database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(listOf(row)), "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved", null, "TV", 80, 5))),
        "watch_activity_days" to "{\"100\":2}", "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(42, 1))),
    )))
    private suspend fun edit(account: AccountScope, number: Double = 2.0, watched: Boolean = true, aired: List<EpisodeStop> = stops,
        total: Int? = null, locally: Boolean = false) = database.transaction("profile") {
        editLegacyEpisode(account, 42, number, watched, "Title", null, true, aired, total, locally, true)
    }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun markAdvancesUsingExistingRuleAndUnmarkRetainsThePhysicalClock() = runBlocking<Unit> {
        seed(); val account = database.accountScope("profile")
        assertTrue(IncognitoMode.set(true)); assertTrue(edit(account))
        database.transaction("profile") {
            val current = legacyLibraryState().history.single()
            assertEquals(3.0, current.episodeNumber, 0.0); assertEquals(300L, current.positionMs)
            assertTrue(current.isEpisodeWatched(2.0)); assertNull(current.resumeFor(2.0)); assertEquals("chosen", current.provider)
            assertEquals(200L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertEquals(1000L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2")!!.value.getValue("durationMs").jsonPrimitive.long)
            assertEquals(mapOf(100L to 2), legacyLibraryState().activityDays); assertTrue(legacyLibraryState().dismissals.isEmpty())
        }
        val before = snapshot(); val revision = database.changes.value
        assertFalse(edit(account)); assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        assertTrue(edit(account, watched = false))
        database.transaction("profile") {
            assertFalse(legacyLibraryState().history.single().isEpisodeWatched(2.0))
            assertEquals(200L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertFalse(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2")!!.value.getValue("completed").jsonPrimitive.boolean)
        }
    }

    @Test fun hiddenHistoryRetainsFlagsFractionalClockAndInferenceCorrections() = runBlocking<Unit> {
        seed(history.copy(episodeNumber = 2.5, inferredWatchedBefore = 5.0, unwatchedEpisodes = setOf(2.0),
            resumePoints = mapOf("2.5" to EpisodeResume(250, 1000))))
        val account = database.accountScope("profile")
        database.transaction("profile") { removeLegacyHistory(account, setOf(42)) }
        assertTrue(edit(account, number = 2.5, aired = emptyList()))
        assertTrue(edit(account, number = 3.0, watched = false, aired = emptyList()))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val current = legacyLibraryState().history.single()
            assertTrue(current.isEpisodeWatched(1.0)); assertTrue(current.isEpisodeWatched(2.5))
            assertFalse(current.isEpisodeWatched(2.0)); assertFalse(current.isEpisodeWatched(3.0)); assertTrue(current.isEpisodeWatched(4.0))
            assertEquals(250L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:2.5")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertEquals("dub", current.category); assertFalse(current.fromRemote)
            assertNull(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:4"))
        }
    }

    @Test fun firstManualMarkAndTitleCompletionKeepContinueAndRemoveSavedAtomicallyWithoutActivity() = runBlocking<Unit> {
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf("watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved", null, "OVA", 70, 5))))))
        val account = database.accountScope("profile")
        assertFalse(edit(account, watched = false))
        assertTrue(edit(account, number = 3.0, total = 3, locally = true))
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(3.0, state.history.single().episodeNumber, 0.0); assertTrue(state.history.single().isEpisodeWatched(3.0))
            assertTrue(state.watchlist.isEmpty()); assertEquals(listOf(42), state.pendingSavedSync)
            assertEquals("OVA", state.watched.single().format); assertEquals(70, state.watched.single().averageScore)
            assertTrue(state.activityDays.isEmpty())
        }
    }

    @Test fun hiddenFlagsBeyondOnePageAreNotTruncated() = runBlocking<Unit> {
        seed(history.copy(episodeNumber = 1002.0, watchedEpisodes = (1..1001).map(Int::toDouble).toSet(), resumePoints = emptyMap()))
        val account = database.accountScope("profile")
        database.transaction("profile") { removeLegacyHistory(account, setOf(42)) }
        assertTrue(edit(account, number = 999.0, watched = false, aired = emptyList()))
        database.transaction("profile") {
            val current = legacyLibraryState().history.single()
            assertEquals(1000, current.watchedEpisodes.size); assertFalse(current.isEpisodeWatched(999.0)); assertTrue(current.isEpisodeWatched(1001.0))
        }
    }

    @Test fun invalidStaleAndNonlocalEditsCannotChangeData() = runBlocking<Unit> {
        seed(); val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { edit(account, number = Double.NaN); fail("Invalid episode accepted") } catch (_: IllegalArgumentException) { }
        try { edit(account, aired = listOf(EpisodeStop(Double.POSITIVE_INFINITY))); fail("Invalid stop accepted") } catch (_: IllegalArgumentException) { }
        try { edit(account, total = -1); fail("Invalid total accepted") } catch (_: IllegalArgumentException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { edit(account); fail("Stale edit accepted") } catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) {
                editLegacyEpisode(current, 42, 2.0, true, "Title", null, false, stops, null, false, false)
            }; fail("Nonlocal edit accepted") } catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptedTitleCompletionRollsBackEveryClockMarkSaveAndClaimedIntent() = runBlocking<Unit> {
        seed(); val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            editLegacyEpisode(account, 42, 3.0, true, "Title", null, true, stops, 3, true, true); throw IOException("fixture interruption")
        }; fail("Interrupted edit committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertTrue(edit(account, number = 3.0, total = 3, locally = true))
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}
