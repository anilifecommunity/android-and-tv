package com.anilili.data.storage

import android.app.Application
import com.anilili.data.backup.exportMediaBackup
import com.anilili.data.auth.AccountService
import com.anilili.data.library.EpisodeResume
import com.anilili.data.library.HistoryEntry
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
class LegacyProgressDeliveryTest {
    private val name = "progress-delivery.db"
    private lateinit var database: MediaDatabase
    private val first = LegacyTrackerTarget(AccountService.ANILIST, "a".repeat(64))
    private val second = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
    private val simkl = LegacyTrackerTarget(LegacyProgressService.SIMKL, "c".repeat(64))
    private val history = HistoryEntry(42, "Title", null, 2.0, provider = "auto", category = "sub", positionMs = 90_000, durationMs = 100_000)
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(listOf(history)))))
    }
    @After fun close() = runBlocking<Unit> {
        IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name)
    }
    private suspend fun complete(targets: List<LegacyTrackerTarget> = listOf(first, second)) = database.transaction("profile") {
        completeLegacyEpisode(accountScope(), 42, 2.0, 3.0, "Next", false, 12, false, false, null, false,
            deliveryTargets = targets)
    }

    @Test fun failedPageCannotStarveFreshCompletions() = runBlocking<Unit> {
        database.transaction("profile") {
            repeat(3) { index ->
                queueLegacyProgress(accountScope(), 42, "legacy-episode:${index + 1}", index + 1, 12, listOf(first))
            }
            val page = pendingLegacyProgress(first, limit = 2)
            page.forEach { retryLegacyProgress(accountScope(), it) }
            val next = pendingLegacyProgress(first, limit = 2)
            assertEquals(2, next.size)
            assertEquals(1, next.count { it.attempts == 0 })
            assertEquals(3, pendingLegacyProgress(first).size)
        }
    }

    @Test fun liveClockBelowCustomThresholdWinsOverAnOlderEligibleCheckpoint() = runBlocking<Unit> {
        database.transaction("profile") {
            completeLegacyEpisode(accountScope(), 42, 2.0, 3.0, null, false, 12, false, false, null, false,
                deliveryTargets = listOf(first), deliveryThresholdPercent = 85, playbackClock = EpisodeResume(84_999, 100_000))
            assertTrue(pendingLegacyProgress(first).isEmpty())
        }
    }

    @Test fun finaleAtCustomThresholdQueuesOnceEvenBeforeEligibleCheckpoint() = runBlocking<Unit> {
        database.transaction("profile") {
            repeat(2) {
                completeLegacyEpisode(accountScope(), 42, 2.0, null, null, true, 2, false, false, null, false,
                    deliveryTargets = listOf(first, second, simkl), deliveryThresholdPercent = 95,
                    playbackClock = EpisodeResume(95_000, 100_000))
            }
            assertTrue(legacyLibraryState().history.isEmpty())
            val events = listOf(first, second, simkl).map { pendingLegacyProgress(it).single().event }
            assertEquals(2, events.distinct().single().progress)
        }
    }

    @Test fun oneCompletionAndBothIndependentDeliveryTargetsCommitTogetherAndSurviveReopen() = runBlocking<Unit> {
        assertEquals(LegacyCompletionResult.COMPLETED, complete())
        database.transaction("profile") {
            val one = pendingLegacyProgress(first).single(); val two = pendingLegacyProgress(second).single()
            assertEquals(one.event, two.event); assertEquals(2, one.event.progress)
            assertEquals("legacy-episode:2", one.event.unitId); assertEquals(12, one.event.totalEpisodes)
            assertEquals(3.0, legacyLibraryState().history.single().episodeNumber, 0.0)
            assertEquals(1, animeLocalRoleRows("progress-event").size)
            assertEquals(2, animeLocalRoleRows("progress-delivery").size)
            assertTrue(outbox(true).isEmpty()); assertFalse(LocalCollection.ANIME_LOCAL.portable)
        }
        assertEquals(LegacyCompletionResult.IGNORED, complete())
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") { assertEquals(1, pendingLegacyProgress(first).size); assertEquals(1, pendingLegacyProgress(second).size) }
    }

    @Test fun failedCompletionRollsBackProgressActivityAndAllDeliveryRows() = runBlocking<Unit> {
        try { database.transaction("profile") {
            completeLegacyEpisode(accountScope(), 42, 2.0, 3.0, null, false, 12, false, false, null, false,
                deliveryTargets = listOf(first, second))
            throw IOException("Completion readback failed")
        }; fail("Failed completion reported success") } catch (_: IOException) { }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            assertEquals(listOf(history), legacyLibraryState().history); assertTrue(legacyLibraryState().activityDays.isEmpty())
            assertTrue(animeLocalRoleRows("progress-event").isEmpty()); assertTrue(animeLocalRoleRows("progress-delivery").isEmpty())
        }
    }

    @Test fun oneTargetsRetryOrAcknowledgmentCannotConsumeTheOthersEvent() = runBlocking<Unit> {
        complete()
        database.transaction("profile") {
            val one = pendingLegacyProgress(first).single(); val two = pendingLegacyProgress(second).single()
            assertTrue(retryLegacyProgress(accountScope(), one, LegacyDeliveryState.UNMAPPED))
            assertTrue(pendingLegacyProgress(first).isEmpty())
            assertFalse(acknowledgeLegacyProgress(accountScope(), one))
            assertTrue(acknowledgeLegacyProgress(accountScope(), two))
            assertEquals(1, animeLocalRoleRows("progress-event").size)
            val retained = requireNotNull(legacyProgressDelivery(one.event.id, first))
            assertEquals(1, retained.attempts); assertEquals(LegacyDeliveryState.UNMAPPED, retained.state)
        }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val remaining = pendingLegacyProgress(first, includeBlocked = true).single()
            assertTrue(acknowledgeLegacyProgress(accountScope(), remaining))
            assertTrue(animeLocalRoleRows("progress-event").isEmpty()); assertTrue(animeLocalRoleRows("progress-delivery").isEmpty())
        }
    }

    @Test fun allThreeProvidersShareOneCompletionAndAcknowledgingBothListServicesStillRetainsSimkl() = runBlocking<Unit> {
        assertEquals(LegacyCompletionResult.COMPLETED, complete(listOf(first, second, simkl)))
        database.transaction("profile") {
            val one = pendingLegacyProgress(first).single(); val two = pendingLegacyProgress(second).single()
            val third = pendingLegacyProgress(simkl).single()
            assertEquals(one.event, third.event); assertEquals(two.event, third.event)
            assertTrue(acknowledgeLegacyProgress(accountScope(), one)); assertTrue(acknowledgeLegacyProgress(accountScope(), two))
            assertEquals(1, animeLocalRoleRows("progress-event").size)
            assertEquals(listOf(third), pendingLegacyProgress(simkl))
            assertTrue(retryLegacyProgress(accountScope(), third, LegacyDeliveryState.RECONNECT))
            assertFalse(acknowledgeLegacyProgress(accountScope(), third))
            assertTrue(pendingLegacyProgress(simkl).isEmpty())
        }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val third = pendingLegacyProgress(simkl, includeBlocked = true).single()
            assertEquals(LegacyDeliveryState.RECONNECT, third.state); assertEquals(1, third.attempts)
            assertTrue(pendingLegacyProgress(LegacyTrackerTarget(LegacyProgressService.SIMKL, "d".repeat(64))).isEmpty())
            assertTrue(acknowledgeLegacyProgress(accountScope(), third))
            assertTrue(animeLocalRoleRows("progress-event").isEmpty())
        }
    }

    @Test fun aBlockedSimklTargetDoesNotStopOtherDeliveryOrLeakIntoBackupAndUnreadCanSupersedeIt() = runBlocking<Unit> {
        complete(listOf(first, second, simkl))
        database.transaction("profile") {
            assertTrue(retryLegacyProgress(accountScope(), pendingLegacyProgress(simkl).single(), LegacyDeliveryState.UNMAPPED))
            assertEquals(1, pendingLegacyProgress(first).size); assertEquals(1, pendingLegacyProgress(second).size)
            assertTrue(exportMediaBackup(accountScope()).rows.none { it.value["role"]?.jsonPrimitive?.content in setOf("progress-event", "progress-delivery") })
            assertTrue(editLegacyEpisode(accountScope(), 42, 2.0, false, null, null, false, emptyList(), 12, false, false,
                deliveryTargets = listOf(simkl)))
            assertTrue(pendingLegacyProgress(simkl, includeBlocked = true).isEmpty())
            assertEquals(1, pendingLegacyProgress(first).size); assertEquals(1, pendingLegacyProgress(second).size)
            assertEquals(1, animeLocalRoleRows("progress-event").size)
        }
    }

    @Test fun trackerCleanupAndOtherProfileOrLoginCannotRetargetPendingCompletion() = runBlocking<Unit> {
        complete()
        database.transaction("profile") {
            assertTrue(pendingLegacyProgress(LegacyTrackerTarget(AccountService.ANILIST, "c".repeat(64))).isEmpty())
            clearLegacyTrackerState(accountScope())
            assertEquals(1, pendingLegacyProgress(first).size)
            assertEquals(1, pendingLegacyProgress(second).size)
        }
        database.transaction("other") { assertTrue(pendingLegacyProgress(first).isEmpty()) }
        database.transaction("profile") {
            val old = accountScope(); activateBinding(CloudBinding("account", "remote"))
            try { acknowledgeLegacyProgress(old, LegacyProgressDelivery(
                LegacyProgressEvent("00000000-0000-0000-0000-000000000000", 42, "legacy-episode:2", 2, 12, 0), first, 0, LegacyDeliveryState.PENDING))
                fail("Stale binding admitted an ACK") } catch (_: StaleAccountScopeException) { }
        }
    }

    @Test fun privateAutomaticAndShortClipCompletionQueueNothingButExplicitManualMarkCanQueue() = runBlocking<Unit> {
        assertTrue(IncognitoMode.set(true))
        assertEquals(LegacyCompletionResult.IGNORED, complete())
        database.transaction("profile") {
            assertTrue(animeLocalRoleRows("progress-event").isEmpty())
            assertTrue(editLegacyEpisode(accountScope(), 42, 2.0, true, null, null, false, emptyList(), 12, false, false,
                deliveryTargets = listOf(first)))
            assertEquals(1, pendingLegacyProgress(first).size)
            assertTrue(pendingLegacyProgress(second).isEmpty()); assertTrue(legacyLibraryState().activityDays.isEmpty())
        }
        assertFalse(eligibleLegacyEpisodeProgress(2.5, 90_000, 100_000, 80))
        assertFalse(eligibleLegacyEpisodeProgress(2.0, 9_000, 10_000, 80))
        assertFalse(eligibleLegacyEpisodeProgress(2.0, 79_999, 100_000, 80))
        assertTrue(eligibleLegacyEpisodeProgress(2.0, 80_000, 100_000, 80))
    }

    @Test fun explicitUnreadCancelsThatUnitsOlderIntentWithoutConsumingTheOtherProvider() = runBlocking<Unit> {
        complete()
        database.transaction("profile") {
            assertTrue(editLegacyEpisode(accountScope(), 42, 2.0, false, null, null, false, emptyList(), 12, false, false,
                deliveryTargets = listOf(first)))
            assertTrue(pendingLegacyProgress(first).isEmpty())
            assertEquals(1, pendingLegacyProgress(second).size)
            assertEquals(1, animeLocalRoleRows("progress-event").size)
        }
    }

    @Test fun ackFailureRollsBackAndMalformedOrReusableCredentialIdentitiesAreRefused() = runBlocking<Unit> {
        complete(listOf(first))
        try { database.transaction("profile") {
            assertTrue(acknowledgeLegacyProgress(accountScope(), pendingLegacyProgress(first).single()))
            throw IOException("ACK readback failed")
        }; fail("Failed ACK reported success") } catch (_: IOException) { }
        database.transaction("profile") { assertEquals(1, pendingLegacyProgress(first).size) }
        try { LegacyTrackerTarget(AccountService.ANILIST, "raw-bearer-token"); fail("Reusable credential accepted as identity") }
        catch (_: IllegalArgumentException) { }
        try { legacyLocalRow("progress-delivery") {
            put("eventId", "not-an-event"); put("service", "ANILIST"); put("identity", first.identity)
            put("attempts", 0); put("state", "PENDING")
        }; fail("Malformed event accepted") } catch (_: IllegalArgumentException) { }
    }
}
