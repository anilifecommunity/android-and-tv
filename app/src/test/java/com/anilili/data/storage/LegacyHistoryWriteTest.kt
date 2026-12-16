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
class LegacyHistoryWriteTest {
    private lateinit var database: MediaDatabase
    private val name = "history-write.db"
    private val initial = HistoryEntry(42, "Title", null, 3.0, provider = "old-provider", category = "sub", updatedAt = 10,
        watchedEpisodes = setOf(1.0), inferredWatchedBefore = 3.0, unwatchedEpisodes = setOf(2.0),
        resumePoints = mapOf("1.5" to EpisodeResume(123, 1000), "3" to EpisodeResume(900, 1000)))
    private val saved = WatchlistEntry(42, "Saved title", null, addedAt = 5)
    private fun source(rows: List<HistoryEntry> = listOf(initial)) = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(rows), "watchlist" to storageJson.encodeToString(listOf(saved)),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(saved), 20))),
        "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(42, 1), DismissedRemoteRow(99, 5))),
    ))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }
    private suspend fun write(account: AccountScope, row: HistoryEntry = initial, automatic: Boolean = false, privateSession: Boolean = false) =
        database.transaction("profile") { upsertLegacyHistory(account, row, automatic, privateSession) }

    @Test fun replacementKeepsCanonicalIdentityUnrelatedFieldsAndClocksWhileUpdatingExplicitState() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        val preferred = legacyAndroidAnimeRef(42).copy(aliases = legacyAndroidAnimeRef(42).aliases +
            MediaAlias("mal:anime", JsonPrimitive(900), true, IdentityProvenance("fixture")))
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42"))
            put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(preferred)); put("score", 8.5); put("isAdult", false)
            })))
        }
        val before = database.transaction("profile") { legacyLibraryState() }
        val entry = initial.copy(title = "New title", episodeNumber = 4.5, provider = "chosen-provider", category = "dub",
            watchedEpisodes = setOf(1.0, 3.0), resumePoints = mapOf("4.50" to EpisodeResume(456, 1000)))
        assertTrue(write(account, entry))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState(); val current = state.history.single()
            assertEquals("New title", current.title); assertEquals(4.5, current.episodeNumber, 0.0)
            assertEquals("chosen-provider", current.provider); assertEquals("dub", current.category)
            assertEquals(456L, current.positionMs); assertEquals(mapOf("4.5" to EpisodeResume(456, 1000)), current.resumePoints)
            assertEquals(setOf(1.0, 3.0), current.watchedEpisodes); assertEquals(setOf(2.0), current.unwatchedEpisodes)
            assertEquals(3.0, current.inferredWatchedBefore!!, 0.0); assertFalse(current.isEpisodeWatched(2.0))
            assertEquals(before.watchlist, state.watchlist); assertEquals(before.customLists, state.customLists)
            assertEquals(listOf(DismissedRemoteRow(99, 5)), state.dismissals)
            val library = requireNotNull(entity(LocalCollection.LIBRARY, "ANIME:al-42"))
            assertEquals(preferred, library.ref); assertEquals(JsonPrimitive(8.5), library.value["score"])
            assertEquals(JsonPrimitive(5), library.value["savedAt"])
            assertEquals(123L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:1.5")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertEquals(900L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertTrue(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("completed").jsonPrimitive.boolean)
            assertNotNull(legacySection("history"))
        }
        assertTrue(write(account, entry.copy(watchedEpisodes = setOf(1.0), unwatchedEpisodes = setOf(2.0, 3.0), inferredWatchedBefore = null)))
        database.transaction("profile") {
            assertNull(legacyLibraryState().history.single().inferredWatchedBefore)
            assertFalse(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("completed").jsonPrimitive.boolean)
        }
    }

    @Test fun resumeDisplayIsNumericallyCappedButEveryClockAndCompactInferenceRemain() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        assertTrue(write(account, initial.copy(episodeNumber = 50.0, positionMs = 5000, durationMs = 10_000,
            inferredWatchedBefore = 1_000_000.0, watchedEpisodes = emptySet(), unwatchedEpisodes = (1..30).map(Int::toDouble).toSet(),
            resumePoints = (1..30).associate { it.toString() to EpisodeResume(it * 10L, 1000) })))
        database.transaction("profile") {
            val current = legacyLibraryState().history.single()
            assertEquals((7..30).map(Int::toString).toSet(), current.resumePoints.keys)
            assertEquals(5000L, current.positionMs); assertEquals(1_000_000.0, current.inferredWatchedBefore!!, 0.0)
            assertFalse(entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:50")!!.value.getValue("completed").jsonPrimitive.boolean)
            for (number in 1..30) assertEquals(number * 10L,
                entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:$number")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertTrue(entities(LocalCollection.PROGRESS).size < 40)
        }
    }

    @Test fun sharedHistoryCapEvictsOnlyContinueAndHandlesFutureDatedRowsWithoutLosingClocks() = runBlocking<Unit> {
        val old = (1..LibraryStore.MAX_HISTORY).map { initial.copy(anilistId = it, updatedAt = it.toLong()) }
        database.importLegacyProfile("profile", source(old))
        val account = database.accountScope("profile")
        assertTrue(write(account, initial.copy(anilistId = 101)))
        database.transaction("profile") {
            val history = legacyLibraryState().history
            assertEquals(LibraryStore.MAX_HISTORY, history.size); assertEquals(101, history.first().anilistId)
            assertFalse(history.any { it.anilistId == 1 })
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-1")!!.value["currentUnitId"])
            assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-1:unit:legacy-episode:3"))
            val future = System.currentTimeMillis() + 86_400_000
            history.forEach { entry ->
                val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "history:${entry.anilistId}"))
                put(LocalEntity(row.collection, JsonObject(row.value + ("updatedAt" to JsonPrimitive(future)))))
            }
        }
        assertTrue(write(account, initial.copy(anilistId = 102)))
        database.transaction("profile") {
            assertEquals(LibraryStore.MAX_HISTORY, legacyLibraryState().history.size)
            assertFalse(legacyLibraryState().history.any { it.anilistId == 102 })
            assertNull(entity(LocalCollection.LIBRARY, "ANIME:al-102")!!.value["currentUnitId"])
            assertNotNull(entity(LocalCollection.PROGRESS, "ANIME:al-102:unit:legacy-episode:3"))
        }
    }

    @Test fun automaticPrivacyStaleScopesAndInvalidInputsCannotPublishPartialState() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        assertFalse(write(account, automatic = true, privateSession = true))
        assertTrue(IncognitoMode.set(true)); assertFalse(write(account, automatic = true)); assertTrue(IncognitoMode.set(false))
        for (entry in listOf(initial.copy(episodeNumber = Double.NaN), initial.copy(positionMs = -1),
            initial.copy(unwatchedEpisodes = setOf(Double.NaN)),
            initial.copy(resumePoints = mapOf("1" to EpisodeResume(1, 2), "1.0" to EpisodeResume(3, 4))),
            initial.copy(resumePoints = mapOf("1.5" to EpisodeResume(1, Long.MAX_VALUE))))) {
            try { write(account, entry); fail("Invalid history accepted") } catch (_: IllegalArgumentException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        assertTrue(IncognitoMode.set(true)); assertTrue(write(account)); assertTrue(IncognitoMode.set(false))
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { write(account); fail("Stale scope accepted") } catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { upsertLegacyHistory(current, initial, false, false) }; fail("Nonlocal write accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptionRollsBackTitleClocksDismissalAndClaimedDeliveryAcrossReopen() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertTrue(upsertLegacyHistory(account, initial.copy(episodeNumber = 4.5), false, false)); throw IOException("fixture interruption")
        }; fail("Interrupted history committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertTrue(write(account, initial.copy(episodeNumber = 4.5)))
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}
