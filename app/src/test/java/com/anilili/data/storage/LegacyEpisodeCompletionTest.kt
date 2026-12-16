package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
import java.io.IOException
import java.time.LocalDate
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
class LegacyEpisodeCompletionTest {
    private lateinit var database: MediaDatabase
    private val name = "completion.db"
    private val today = LocalDate.ofEpochDay(20784)
    private val saved = WatchlistEntry(42, "Saved title", null, "TV", 88, 50)
    private val history = HistoryEntry(42, "History title", null, 2.0, "Episode 2", "auto", "SUB",
        8000, 10_000, 100, setOf(1.0), true,
        mapOf("2" to EpisodeResume(8000, 10_000), "3" to EpisodeResume(1234, 9000)), unwatchedEpisodes = setOf(3.0))
    private fun source(count: Int = 2) = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(listOf(history)),
        "watchlist" to storageJson.encodeToString(listOf(saved, WatchlistEntry(77, "Unrelated save", null, addedAt = 40))),
        "local_watched" to storageJson.encodeToString(listOf(WatchedEntry(55, "Earlier finished title", null, watchedAt = 10))),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Faves", listOf(saved), 20))),
        "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(99, 5))),
        "pending_saved_sync" to "[99]", "watch_activity_days" to "{\"20384\":9,\"20385\":3,\"20784\":$count}",
    ))

    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }

    private suspend fun complete(account: AccountScope, episode: Double = 2.0, next: Double? = 3.0, final: Boolean = false,
        privateSession: Boolean = false, markLocally: Boolean = true, dismissal: DismissedRemoteRow? = null, queue: Boolean = false) =
        database.transaction(account.profileId) {
            completeLegacyEpisode(account, 42, episode, next, "Next episode", final, if (final) 3 else null,
                privateSession, markLocally, dismissal, queue, today)
        }
    private suspend fun snapshot() = database.transaction("profile") {
        LocalCollection.entries.associateWith { entities(it) } to outbox(true)
    }
    private suspend fun boundFixture(count: Int = 2): AccountScope {
        database.importLegacyProfile("profile", source(count))
        val rows = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        // Explicit account fixture seeding; production never adopts guest rows here.
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); rows.forEach { put(it) }; claimOutbox() }
        return database.accountScope("profile")
    }

    @Test fun nextAndFinalCompletionCommitAllRelatedStateOnceAndKeepExactResumeAndAliases() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        val ref = legacyAndroidAnimeRef(42).let { it.copy(aliases = it.aliases + MediaAlias("mal:anime", JsonPrimitive(900), true, IdentityProvenance("fixture"))) }
        val key = "ANIME:${ref.mediaKey}"
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.LIBRARY, key))
            put(LocalEntity(row.collection, JsonObject(row.value + buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(ref)); put("isAdult", true); put("score", 7.5)
            })))
        }
        val revision = database.changes.value
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account))
        assertEquals(revision + 1, database.changes.value)
        database.transaction("profile") {
            val state = legacyLibraryState()
            val current = state.history.single()
            assertEquals(3.0, current.episodeNumber, 0.0); assertEquals(1234L, current.positionMs); assertEquals(9000L, current.durationMs)
            assertTrue(current.isEpisodeWatched(2.0)); assertFalse(current.isEpisodeWatched(3.0)); assertFalse(current.fromRemote)
            assertEquals(listOf(saved, WatchlistEntry(77, "Unrelated save", null, addedAt = 40)), state.watchlist)
            assertEquals(mapOf(20385L to 3, 20784L to 3), state.activityDays)
            assertEquals(ref, entity(LocalCollection.LIBRARY, key)!!.ref)
            assertEquals(JsonPrimitive(true), entity(LocalCollection.LIBRARY, key)!!.value["isAdult"])
            assertEquals(JsonPrimitive(7.5), entity(LocalCollection.LIBRARY, key)!!.value["score"])
        }
        val afterNext = snapshot(); val nextRevision = database.changes.value
        assertEquals(LegacyCompletionResult.IGNORED, complete(account, episode = 2.0, next = null, final = true))
        assertEquals(afterNext, snapshot()); assertEquals(nextRevision, database.changes.value)
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account, episode = 3.0, next = null, final = true, dismissal = DismissedRemoteRow(42, 3), queue = true))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertTrue(state.history.isEmpty()); assertEquals(listOf(77), state.watchlist.map { it.anilistId })
            assertEquals(listOf(42, 55), state.watched.map { it.anilistId })
            assertEquals("TV", state.watched.first().format); assertEquals(88, state.watched.first().averageScore); assertEquals(3, state.watched.first().episodes)
            assertEquals(listOf(99, 42), state.pendingSavedSync); assertEquals(listOf(DismissedRemoteRow(99, 5), DismissedRemoteRow(42, 3)), state.dismissals)
            assertEquals(mapOf(20385L to 3, 20784L to 4), state.activityDays)
            assertEquals(listOf(saved), state.customLists.single().entries)
            val row = requireNotNull(entity(LocalCollection.LIBRARY, key))
            assertEquals(ref, row.ref); assertFalse("savedAt" in row.value); assertFalse("currentUnitId" in row.value)
            assertTrue(state.watched.first().watchedAt > 0)
            val positions = entities(LocalCollection.PROGRESS).associateBy { it.value.getValue("unitId").jsonPrimitive.content }
            assertTrue(positions.getValue("legacy-episode:2").value.getValue("completed").jsonPrimitive.boolean)
            assertEquals(8000L, positions.getValue("legacy-episode:2").value.getValue("positionMs").jsonPrimitive.long)
            assertTrue(positions.getValue("legacy-episode:3").value.getValue("completed").jsonPrimitive.boolean)
            assertEquals(1234L, positions.getValue("legacy-episode:3").value.getValue("positionMs").jsonPrimitive.long)
        }
        val finished = snapshot(); val finishedRevision = database.changes.value
        assertEquals(LegacyCompletionResult.IGNORED, complete(account, episode = 3.0, next = null, final = true, queue = true))
        assertEquals(finished, snapshot()); assertEquals(finishedRevision, database.changes.value)
    }

    @Test fun caughtUpCompletionClaimsLocalHistoryAndLaterAdvancementDoesNotCountTheEpisodeAgain() = runBlocking<Unit> {
        val account = boundFixture()
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account, next = null))
        database.transaction("profile") { assertFalse(legacyLibraryState().history.single().fromRemote); assertEquals(3, legacyLibraryState().activityDays[20784L]) }
        val before = snapshot(); val revision = database.changes.value
        assertEquals(LegacyCompletionResult.IGNORED, complete(account, next = null)); assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val completedIntents = database.transaction("profile") { outbox(true).filter { it.collection == LocalCollection.PROGRESS && it.entityKey.endsWith("unit:legacy-episode:2") } }
        assertEquals(LegacyCompletionResult.UPDATED, complete(account))
        database.transaction("profile") {
            assertEquals(3.0, legacyLibraryState().history.single().episodeNumber, 0.0); assertEquals(3, legacyLibraryState().activityDays[20784L])
            assertEquals(completedIntents, outbox(true).filter { it.collection == LocalCollection.PROGRESS && it.entityKey.endsWith("unit:legacy-episode:2") })
        }
    }

    @Test fun laterFinalizationCanUpdateTheTitleWithoutDuplicatingItsCompletedUnitIntent() = runBlocking<Unit> {
        val account = boundFixture()
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account, next = null))
        val completedIntents = database.transaction("profile") { outbox(true).filter { it.collection == LocalCollection.PROGRESS && it.entityKey.endsWith("unit:legacy-episode:2") } }
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account, next = null, final = true, dismissal = DismissedRemoteRow(42, 2), queue = true))
        database.transaction("profile") {
            assertTrue(legacyLibraryState().history.isEmpty()); assertEquals(3, legacyLibraryState().activityDays[20784L])
            assertEquals(completedIntents, outbox(true).filter { it.collection == LocalCollection.PROGRESS && it.entityKey.endsWith("unit:legacy-episode:2") })
        }
    }

    @Test fun automaticAdvanceKeepsAClockThatArrivedOutsideTheOldResumeMap() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        database.transaction("profile") {
            val row = entities(LocalCollection.PROGRESS).single { it.value["unitId"] == JsonPrimitive("legacy-episode:3") }
            put(LocalEntity(row.collection, JsonObject(row.value + ("positionMs" to JsonPrimitive(5555)))))
            val flags = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "unit:42:legacy-episode:3"))
            put(LocalEntity(flags.collection, JsonObject(flags.value + ("resumeKey" to JsonNull))))
            assertNull(legacyLibraryState().history.single().resumeFor(3.0))
        }
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account))
        database.transaction("profile") { assertEquals(EpisodeResume(5555, 9000), legacyLibraryState().history.single().resumeFor(3.0)) }
    }

    @Test fun callerPolicyCanLeaveLocalFinishedAndSavedStateToItsExistingAccountOwner() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account, next = null, final = true, markLocally = false, dismissal = DismissedRemoteRow(42, 2), queue = true))
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertTrue(state.history.isEmpty()); assertEquals(listOf(42, 77), state.watchlist.map { it.anilistId })
            assertEquals(listOf(55), state.watched.map { it.anilistId }); assertEquals(listOf(99), state.pendingSavedSync)
            assertEquals(DismissedRemoteRow(42, 2), state.dismissals.last()); assertEquals(3, state.activityDays[20784L])
        }
    }

    @Test fun nativeCatalogueCompletionCannotCreateAListProviderSaveIntent() = runBlocking<Unit> {
        val input = source().copy(sections = source().sections + mapOf(
            "history" to storageJson.encodeToString(listOf(history.copy(anilistId = -42))),
            "watchlist" to storageJson.encodeToString(listOf(saved.copy(anilistId = -42))),
        ))
        database.importLegacyProfile("profile", input)
        val account = database.accountScope("profile")
        database.transaction("profile") {
            assertEquals(LegacyCompletionResult.COMPLETED, completeLegacyEpisode(account, -42, 2.0, null, null, true, 2, false, true, null, true, today))
            assertEquals(listOf(99), legacyLibraryState().pendingSavedSync)
            assertEquals(-42, legacyLibraryState().watched.first().anilistId)
        }
    }

    @Test fun capturedAndLivePrivacyAndStaleScopesCannotMutateTheLibrary() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val guest = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        assertEquals(LegacyCompletionResult.IGNORED, complete(guest, privateSession = true)); assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        assertTrue(IncognitoMode.set(true)); assertEquals(LegacyCompletionResult.IGNORED, complete(guest)); assertTrue(IncognitoMode.set(false))
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val boundRevision = database.changes.value
        try { complete(guest); fail("Stale guest scope accepted") } catch (_: StaleAccountScopeException) { }
        assertEquals(boundRevision, database.changes.value)
        assertEquals(LegacyCompletionResult.IGNORED, complete(database.accountScope("profile"))) // No implicit guest adoption.
        try { database.transaction("other") {
            completeLegacyEpisode(guest, 42, 2.0, null, null, true, 3, false, true, null, false, today)
        }; fail("Other profile accepted") } catch (_: StaleAccountScopeException) { }
        database.transaction("profile") { signOut(binding) }
        assertEquals(before, snapshot())
    }

    @Test fun nonlocalTransactionsCannotRunTheCompletionMutation() = runBlocking<Unit> {
        val account = boundFixture()
        val before = snapshot(); val revision = database.changes.value
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, account.binding) {
                completeLegacyEpisode(account, 42, 2.0, null, null, true, 3, false, true, null, true, today)
            }; fail("Nonlocal completion accepted") } catch (_: IllegalStateException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun boundCompletionKeepsClaimedDeliveryImmutableAndQueuesOnlyPortableSuccessors() = runBlocking<Unit> {
        val account = boundFixture()
        val claimed = database.transaction("profile") { outbox(true) }
        assertTrue(claimed.isNotEmpty()); assertTrue(claimed.all { it.sent })
        assertEquals(LegacyCompletionResult.COMPLETED, complete(account))
        database.transaction("profile") {
            val pending = outbox(true)
            assertTrue(pending.containsAll(claimed)); assertTrue(pending.any { !it.sent })
            assertTrue(pending.all { it.collection.portable }); assertFalse(pending.any { it.collection == LocalCollection.ANIME_LOCAL })
        }
    }

    @Test fun failureAfterTheFullMutationRollsBackEveryRowAndOutboxAndPublishesNoRevision() = runBlocking<Unit> {
        val account = boundFixture()
        val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertEquals(LegacyCompletionResult.COMPLETED, completeLegacyEpisode(account, 42, 2.0, null, null, true, 3, false, true, DismissedRemoteRow(42, 2), true, today))
            throw IOException("fixture interruption")
        }; fail("Interruption committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
    }

    @Test fun activityOverflowRollsBackFinishedSavedDismissalAndProgressChanges() = runBlocking<Unit> {
        val account = boundFixture(Int.MAX_VALUE)
        val before = snapshot(); val revision = database.changes.value
        try { complete(account, next = null, final = true, dismissal = DismissedRemoteRow(42, 2), queue = true); fail("Counter overflow committed") }
        catch (_: IllegalStateException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
    }
}
