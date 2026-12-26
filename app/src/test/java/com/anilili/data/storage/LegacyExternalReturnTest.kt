package com.anilili.data.storage

import android.app.Application
import com.anilili.data.auth.AccountService
import com.anilili.data.backup.MediaBackup
import com.anilili.data.backup.exportMediaBackup
import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.privacy.IncognitoMode
import java.io.IOException
import java.util.UUID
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
class LegacyExternalReturnTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "external-return-core.db"
    private val profile = "one"
    private lateinit var database: MediaDatabase
    private val original = HistoryEntry(42, "Original title", null, 3.0, provider = "chosen", category = "dub",
        positionMs = 30_000, durationMs = 100_000, updatedAt = 20, watchedEpisodes = setOf(1.0),
        resumePoints = mapOf("2.50" to EpisodeResume(45_000, 100_000)))
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        database.importLegacyProfile(profile, LegacyMediaSnapshot(mapOf(
            "history" to storageJson.encodeToString(listOf(original)),
            "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved", null)))
        )))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); context.deleteDatabase(name); Unit }
    private fun result(episode: Double = 3.0, position: Long = 90_000, watched: Boolean = true) =
        LegacyExternalReturn(UUID.randomUUID().toString(), 42, episode, position, 100_000, watched, 3, null, null)
    private suspend fun origin() = database.transaction(profile) { physicalProgressOrigin() }
    private suspend fun snapshot(episode: Double) = database.transaction(profile) { externalReturnSnapshot(42, episode) }
    private suspend fun apply(result: LegacyExternalReturn, physical: PhysicalProgressOrigin? = null, reviewed: Boolean = false,
        expected: LegacyExternalSnapshot? = null, targets: List<LegacyTrackerTarget> = emptyList()): ExternalReturnApply {
        val launch = physical ?: origin()
        return database.transaction(profile) {
        applyLegacyExternalReturn(accountScope(), result, launch, reviewed, expected, reviewed,
            null, false, targets, 80)
        }
    }

    @Test fun differentCurrentEpisodeRequiresReviewBeforeConsumingCompletion() = runBlocking<Unit> {
        val before = snapshot(4.0)
        val returned = LegacyExternalReturn(UUID.randomUUID().toString(), 42, 4.0, 90_000, 100_000,
            true, 12, 5.0, "Next", before.baseline())
        val target = LegacyTrackerTarget(AccountService.ANILIST, "a".repeat(64))
        assertEquals(ExternalReturnApply.REVIEW_REQUIRED, apply(returned, targets = listOf(target)))
        assertEquals(before.baseline(), snapshot(4.0).baseline())
        database.transaction(profile) {
            assertFalse(externalReturnApplied(returned.receiptId))
            assertTrue(pendingLegacyProgress(target).isEmpty())
        }
        assertEquals(ExternalReturnApply.APPLIED, apply(returned, reviewed = true, expected = before))
        database.transaction(profile) {
            assertTrue(externalReturnApplied(returned.receiptId))
            assertTrue(pendingLegacyProgress(target).isEmpty())
            assertEquals(5.0, legacyLibraryState().history.single().episodeNumber, 0.0)
        }
    }

    @Test fun returnedCompletionAndIndependentTargetsCommitOnceAndFailedReceiptCleanupCannotReplayOverANewerClock() = runBlocking<Unit> {
        val base = result()
        val returned = LegacyExternalReturn(base.receiptId, base.animeId, base.episode, base.positionMs, base.durationMs,
            base.watched, base.totalEpisodes, base.nextEpisode, base.nextTitle, snapshot(3.0).baseline())
        val primary = LegacyTrackerTarget(AccountService.ANILIST, "a".repeat(64))
        val simkl = LegacyTrackerTarget(LegacyProgressService.SIMKL, "b".repeat(64))
        assertEquals(ExternalReturnApply.APPLIED, apply(returned, targets = listOf(primary, simkl)))
        database.transaction(profile) {
            assertTrue(externalReturnApplied(returned.receiptId)); assertTrue(legacyLibraryState().history.isEmpty())
            assertEquals(1, animeLocalRoleRows("progress-event").size)
            assertEquals(1, pendingLegacyProgress(primary).size); assertEquals(1, pendingLegacyProgress(simkl).size)
            assertEquals(1, legacyLibraryState().activityDays.values.sum())
        }
        database.close(); database = MediaDatabase(context, name)
        database.transaction(profile) { upsertLegacyHistory(accountScope(), original.copy(episodeNumber = 4.0, positionMs = 65_000), false, false) }
        val before = database.transaction(profile) { legacyLibraryState() }
        assertEquals(ExternalReturnApply.ALREADY_APPLIED, apply(returned, targets = listOf(primary, simkl)))
        assertEquals(before, database.transaction(profile) { legacyLibraryState() })
        database.transaction(profile) {
            assertEquals(1, animeLocalRoleRows("progress-event").size)
            assertFalse(storageJson.encodeToString(MediaBackup.serializer(), exportMediaBackup(accountScope())).contains("externalReturn-"))
        }
    }

    @Test fun explicitFractionalLocalAttributionPreservesOtherClocksAndFlagsWithoutCreatingTrackerIntent() = runBlocking<Unit> {
        val returned = result(2.5, 10_000, false)
        val before = snapshot(2.5); val oldOrigin = origin()
        assertEquals(ExternalReturnApply.APPLIED, apply(returned, reviewed = true, expected = before))
        database.transaction(profile) {
            val state = legacyLibraryState(); val history = state.history.single()
            assertEquals(2.5, history.episodeNumber, 0.0); assertEquals(10_000L, history.positionMs)
            assertTrue(history.isEpisodeWatched(1.0)); assertEquals("chosen", history.provider); assertEquals("dub", history.category)
            assertEquals(30_000L, entity(LocalCollection.PROGRESS, "ANIME:al-42:unit:legacy-episode:3")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertEquals(oldOrigin.generation + 1, physicalProgressOrigin().generation)
            assertTrue(animeLocalRoleRows("progress-event").isEmpty()); assertTrue(animeLocalRoleRows("tracker-intent").isEmpty())
            assertTrue(state.pendingSavedSync.isEmpty()); assertEquals(listOf(42), state.watchlist.map { it.anilistId })
        }
    }

    @Test fun nativeFailureRollsBackThePositionFloorActivityAndReceiptAckAndTheExactSnapshotCanRetry() = runBlocking<Unit> {
        val returned = result(); val before = snapshot(3.0); val physical = origin()
        val revision = database.changes.value
        try { database.transaction(profile) {
            applyLegacyExternalReturn(accountScope(), returned, physical, true, before, true, null, false, emptyList(), 80)
            throw IOException("Fixture storage rollback")
        }; fail("Return partially committed") } catch (_: IOException) {}
        assertEquals(revision, database.changes.value)
        assertEquals(before.history, snapshot(3.0).history); assertEquals(physical.generation, origin().generation)
        database.transaction(profile) { assertFalse(externalReturnApplied(returned.receiptId)); assertTrue(legacyLibraryState().activityDays.isEmpty()) }
        assertEquals(ExternalReturnApply.APPLIED, apply(returned, reviewed = true, expected = before))
        assertEquals(ExternalReturnApply.ALREADY_APPLIED, apply(returned, reviewed = true, expected = before))
    }

    @Test fun aChangedCurrentPositionOrRestoreFloorRequiresReviewAndPrivacyDoesNotAcknowledgeAnUnwrittenResult() = runBlocking<Unit> {
        val returned = result(watched = false); val before = snapshot(3.0); val old = origin()
        database.transaction(profile) { checkpointLegacyEpisode(accountScope(), 42, 3.0, 55_000, 100_000, false) }
        assertEquals(ExternalReturnApply.CHANGED, apply(returned, reviewed = true, expected = before))
        database.transaction(profile) {
            assertFalse(externalReturnApplied(returned.receiptId)); adoptPhysicalProgress(setOf(legacyAndroidAnimeRef(42).target))
        }
        try { apply(returned, physical = old); fail("Old external launch borrowed restore authority") } catch (_: StalePhysicalProgressException) {}
        assertTrue(IncognitoMode.set(true))
        assertEquals(ExternalReturnApply.PRIVATE, apply(returned, reviewed = true, expected = snapshot(3.0)))
        database.transaction(profile) { assertFalse(externalReturnApplied(returned.receiptId)); assertEquals(55_000L, legacyLibraryState().history.single().positionMs) }
    }

    @Test fun anAutomaticReturnNeedsItsOriginalClockAndCannotOverwriteNewPlaybackOrUnknownHistoricalClocks() = runBlocking<Unit> {
        val base = result(watched = false)
        val returned = LegacyExternalReturn(base.receiptId, base.animeId, base.episode, base.positionMs, base.durationMs,
            base.watched, base.totalEpisodes, base.nextEpisode, base.nextTitle, snapshot(3.0).baseline())
        database.transaction(profile) { checkpointLegacyEpisode(accountScope(), 42, 3.0, 55_000, 100_000, false) }
        assertEquals(ExternalReturnApply.REVIEW_REQUIRED, apply(returned))
        assertEquals(ExternalReturnApply.REVIEW_REQUIRED, apply(base))
        database.transaction(profile) {
            assertEquals(55_000L, legacyLibraryState().history.single().positionMs)
            assertFalse(externalReturnApplied(returned.receiptId)); assertFalse(externalReturnApplied(base.receiptId))
        }
    }

    @Test fun reviewedMissingMetadataKeepsTheOriginalSourceIdentityAndIncompleteReturnsCannotUnwatchFinishedEpisodes() = runBlocking<Unit> {
        val id = -1_000_000_000
        val returned = LegacyExternalReturn(UUID.randomUUID().toString(), id, 1.5, 25_000, 100_000, false, null, null, null)
        val expected = database.transaction(profile) { externalReturnSnapshot(id, 1.5) }
        assertEquals(ExternalReturnApply.APPLIED, apply(returned, reviewed = true, expected = expected))
        database.transaction(profile) {
            val ref = legacyAndroidAnimeRef(id)
            assertEquals(ref, entity(LocalCollection.LIBRARY, "${ref.kind}:${ref.mediaKey}")!!.ref)
            assertEquals(25_000L, legacyLibraryState().history.single { it.anilistId == id }.positionMs)
        }
        val watched = result(1.0, 20_000, false)
        assertEquals(ExternalReturnApply.REVIEW_REQUIRED, apply(watched, reviewed = true, expected = snapshot(1.0)))
        database.transaction(profile) { assertFalse(externalReturnApplied(watched.receiptId)); assertTrue(legacyLibraryState().history.single { it.anilistId == 42 }.isEpisodeWatched(1.0)) }
    }
}
