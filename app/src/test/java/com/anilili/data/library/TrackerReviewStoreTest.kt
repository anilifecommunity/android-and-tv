package com.anilili.data.library

import android.app.Application
import com.anilili.data.auth.*
import com.anilili.data.backup.exportMediaBackup
import com.anilili.data.storage.*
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
class TrackerReviewStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "tracker-review-ui.db"
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private lateinit var store: TrackerReviewStore
    private var profile = "one"
    private var scheduled = 0
    private val target = LegacyTrackerTarget(LegacyProgressService.SIMKL, "a".repeat(64))
    private val row = HistoryEntry(42, "Original title", null, 2.0, provider = "auto", category = "sub", positionMs = 45_000, durationMs = 100_000)
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
        runtime = LegacyLibraryRuntime(database, { profile }, {})
        runtime.initialize(LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(listOf(row)))))
        store = TrackerReviewStore(database, runtime, { profile }, { expected, action -> check(expected == profile); action() }, { _, _ -> scheduled++ })
    }
    @After fun close() { database.close(); context.deleteDatabase(name) }

    private fun reviewedStore(recipient: () -> LegacyTrackerTarget? = { target }, clock: () -> Long = { 0L },
        accountHash: String = "c".repeat(64), failScheduling: Boolean = false): TrackerReviewStore =
        TrackerReviewStore(database, runtime, { profile }, { expected, action -> check(expected == profile); action() },
            { _, _ -> scheduled++; if (failScheduling) throw IOException("Fixture scheduling unavailable") },
            { service ->
                val verified = requireNotNull(recipient()).also { check(it.service == service) }
                VerifiedTrackerDestination(verified, accountHash, "Verified fixture (#7)", { check(recipient() == verified) }, clock)
            }, { service -> recipient()?.takeIf { it.service == service } })

    @Test fun reconnectApprovalKeepsTheSourceEventAndOtherProviderAndRejectsAnOldAck() = runBlocking<Unit> {
        val other = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
        database.transaction(profile) { queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(target, other)) }
        val replacement = target.copy(identity = "d".repeat(64))
        val reviewed = reviewedStore({ replacement })
        val page = reviewed.page(TrackerReviewGroup.EPISODES)
        val item = page.items.filterIsInstance<TrackerReviewItem.Episode>().single { it.delivery.target == target }
        val before = runtime.snapshot()
        val approval = reviewed.reviewAccount(page, item, LegacyProgressService.SIMKL)
        assertNull(approval.originalAccountMatches); assertEquals(0, scheduled)
        assertTrue(reviewed.confirmAccount(approval)); assertFalse(reviewed.confirmAccount(approval))
        assertEquals(1, scheduled); assertEquals(before, runtime.snapshot())
        database.transaction(profile) {
            val reassigned = pendingLegacyProgress(replacement).single()
            assertEquals(item.delivery.event, reassigned.event)
            assertFalse(acknowledgeLegacyProgress(accountScope(), item.delivery))
            assertEquals(item.delivery.event, pendingLegacyProgress(other).single().event)
            assertEquals(1, animeLocalRoleRows("progress-event").size)
        }
    }

    @Test fun unassignedHistoricalApprovalIsAtomicIdempotentAndDoesNotImportAClock() = runBlocking<Unit> {
        val payload = buildJsonObject { put("animeId", 42); put("op", "progress"); put("value", "2"); put("service", "SIMKL"); put("valid", true) }
        val receipt = TrackerWorkReceipt(UUID.randomUUID().toString(), null, null, null, payload)
        database.retainTrackerWork(receipt, TrackerWorkReason.UNKNOWN_ORIGIN)
        val reviewed = reviewedStore(failScheduling = true)
        val page = reviewed.page(TrackerReviewGroup.UNASSIGNED); val item = page.items.single()
        val before = runtime.snapshot()
        val approval = reviewed.reviewAccount(page, item, LegacyProgressService.SIMKL)
        assertTrue(reviewed.confirmAccount(approval)); assertFalse(reviewed.confirmAccount(approval))
        assertEquals(before, runtime.snapshot()); assertEquals(1, scheduled)
        assertEquals(TrackerWorkReason.TRANSFERRED, database.retainTrackerWork(receipt, TrackerWorkReason.UNKNOWN_ORIGIN).reason)
        assertTrue(reviewed.page(TrackerReviewGroup.UNASSIGNED).items.isEmpty())
        database.transaction(profile) { assertEquals(LegacyProgressOrigin.REVIEW, pendingLegacyProgress(target).single().event.origin) }
    }

    @Test fun replacementOrExpiredVerificationCannotApproveAndUnknownListWorkDoesNotSwitchServicesSilently() = runBlocking<Unit> {
        val payload = buildJsonObject { put("animeId", 42); put("op", "progress"); put("value", "2"); put("service", "LIST_UNKNOWN"); put("valid", true) }
        database.retainTrackerWork(TrackerWorkReceipt(UUID.randomUUID().toString(), null, null, null, payload), TrackerWorkReason.UNKNOWN_ORIGIN)
        var elapsed = 0L
        var current: LegacyTrackerTarget? = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
        val reviewed = reviewedStore({ current }, { elapsed })
        val page = reviewed.page(TrackerReviewGroup.UNASSIGNED); val item = page.items.single()
        assertEquals(listOf(LegacyProgressService.ANILIST, LegacyProgressService.MAL), reviewed.accountReviewServices(item))
        try { reviewed.reviewAccount(page, item, LegacyProgressService.SIMKL); fail("Unknown list work switched to Simkl") } catch (_: IllegalArgumentException) {}
        val approval = reviewed.reviewAccount(page, item, LegacyProgressService.MAL)
        elapsed = 120_001
        try { reviewed.confirmAccount(approval); fail("Expired approval sent") } catch (_: IllegalStateException) {}
        elapsed = 0; current = null
        try { reviewed.confirmAccount(approval); fail("Disconnected account sent") } catch (_: IllegalStateException) {}
        assertEquals(0, scheduled); assertEquals(1, reviewed.page(TrackerReviewGroup.UNASSIGNED).items.size)
        database.transaction(profile) { assertTrue(animeLocalRoleRows("progress-event").isEmpty()) }
    }

    @Test fun verifiedAccountFactsAreProfilePrivateAndCannotChangeIdentityWithinOneLogin() = runBlocking<Unit> {
        val oldHash = "e".repeat(64)
        database.transaction(profile) { recordVerifiedTrackerAccount(accountScope(), target, oldHash) }
        database.transaction("another") { assertNull(verifiedTrackerAccount(target)) }
        database.transaction(profile) {
            assertEquals(oldHash, verifiedTrackerAccount(target))
            assertFalse(storageJson.encodeToString(com.anilili.data.backup.MediaBackup.serializer(), exportMediaBackup(accountScope())).contains("trackerAccount-"))
            assertTrue(outbox().isEmpty())
        }
        try { database.transaction(profile) { recordVerifiedTrackerAccount(accountScope(), target, "f".repeat(64)) }; fail("Login identity changed") }
        catch (_: IllegalStateException) {}
        database.transaction(profile) {
            assertEquals(oldHash, verifiedTrackerAccount(target))
            queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "true", prepared = true)
        }
        val reviewed = reviewedStore(accountHash = oldHash)
        val page = reviewed.page(TrackerReviewGroup.CHOICES)
        assertEquals(true, reviewed.reviewAccount(page, page.items.single(), LegacyProgressService.SIMKL).originalAccountMatches)
        assertEquals(0, scheduled)
    }

    @Test fun reviewPagesAreBoundedAndRetainBothServicesForTheSameSourceEvent() = runBlocking<Unit> {
        val other = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
        database.transaction(profile) {
            repeat(25) { queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(target, other)) }
        }
        val first = store.page(TrackerReviewGroup.EPISODES)
        assertEquals(40, first.items.size); assertNotNull(first.next)
        assertTrue(first.items.all { it.title == "Original title" })
        val last = store.page(TrackerReviewGroup.EPISODES, first.next)
        assertEquals(10, last.items.size); assertNull(last.next)
        assertEquals(50, (first.items + last.items).map { it.key }.distinct().size)
    }

    @Test fun discardingOneDeliveryDoesNotChangeTheClockOrConsumeAnotherProvider() = runBlocking<Unit> {
        val other = LegacyTrackerTarget(AccountService.MAL, "b".repeat(64))
        database.transaction(profile) { queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(target, other)) }
        val page = store.page(TrackerReviewGroup.EPISODES)
        val selected = page.items.filterIsInstance<TrackerReviewItem.Episode>().single { it.delivery.target == target }
        val before = runtime.snapshot()
        assertTrue(store.discard(page, selected)); assertFalse(store.discard(page, selected))
        assertEquals(before, runtime.snapshot()); assertEquals(0, scheduled)
        database.transaction(profile) {
            assertEquals(1, pendingLegacyProgress(other).size); assertTrue(pendingLegacyProgress(target).isEmpty())
            assertEquals(1, animeLocalRoleRows("progress-event").size)
        }
    }

    @Test fun aDifferentLoginOrPreparedChoiceCannotBeRetriedAndStalePagesCannotDiscardAnotherProfile() = runBlocking<Unit> {
        database.transaction(profile) { queueLegacyTrackerIntent(accountScope(), 42, target, "status", "DROPPED", prepared = true) }
        val page = store.page(TrackerReviewGroup.CHOICES); val item = page.items.single()
        assertFalse(store.canRetry(item))
        try { store.retry(page, item); fail("Unverified choice retried") } catch (_: IllegalStateException) {}
        assertEquals(0, scheduled)
        profile = "another"
        try { store.discard(page, item); fail("Profile changed behind the review") } catch (_: IllegalStateException) {}
        database.transaction("one") { assertEquals(1, pendingLegacyTrackerIntents(target, includeBlocked = true).size) }
    }

    @Test fun retryUsesTheMatchingLoginAndSchedulesOnlyAfterAnExactDurableChange() = runBlocking<Unit> {
        val consent = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<Boolean>>(
            com.anilili.data.settings.SettingsStore::class.java, "_aniListCompletion")
        val previousConsent = consent.value; consent.value = true
        val sync = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<Boolean>>(
            com.anilili.data.settings.SettingsStore::class.java, "_autoSyncAniList")
        val previous = sync.value; sync.value = true
        val secure = SecureTokenStore(context)
        try {
            runtime.changeTracker { secure.save("fixture-review-session"); AuthManager.init(context) }
            val login = requireNotNull(AuthManager.session())
            val owned = LegacyTrackerTarget(login.service, login.key)
            database.transaction(profile) { queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(owned)) }
            val page = store.page(TrackerReviewGroup.EPISODES); val item = page.items.single()
            assertTrue(store.canRetry(item)); assertTrue(store.retry(page, item)); assertEquals(1, scheduled)
            assertFalse(store.retry(page, item)); assertEquals(1, scheduled)
            database.transaction(profile) { assertEquals(1, pendingLegacyProgress(owned).single().attempts) }
            runtime.changeTracker { secure.save("fixture-replacement-review-session"); AuthManager.init(context) }
            assertFalse(store.canRetry(item))
            try { store.retry(page, item); fail("Replacement login borrowed old work") } catch (_: IllegalStateException) {}
            assertEquals(1, scheduled)
        } finally { sync.value = previous; consent.value = previousConsent; secure.clear(); AuthManager.init(context) }
    }

    @Test fun ownedAndUnassignedOlderWorkStaySeparateAndDiscardCannotBeRecreatedByAWorkerReplay() = runBlocking<Unit> {
        val payload = buildJsonObject { put("animeId", 42); put("op", "progress"); put("value", "2"); put("service", "SIMKL"); put("valid", true) }
        val unowned = TrackerWorkReceipt(UUID.randomUUID().toString(), null, null, null, payload)
        val owned = TrackerWorkReceipt(UUID.randomUUID().toString(), profile, "a".repeat(64), "b".repeat(64), payload)
        val foreign = owned.copy(workId = UUID.randomUUID().toString(), profile = "another")
        database.retainTrackerWork(unowned, TrackerWorkReason.UNKNOWN_ORIGIN)
        database.retainTrackerWork(owned, TrackerWorkReason.ORIGIN_CHANGED)
        database.retainTrackerWork(foreign, TrackerWorkReason.ORIGIN_CHANGED)
        val page = store.page(TrackerReviewGroup.UNASSIGNED)
        assertEquals(unowned, (page.items.single() as TrackerReviewItem.Older).review.receipt)
        assertEquals(owned, (store.page(TrackerReviewGroup.RETAINED).items.single() as TrackerReviewItem.Older).review.receipt)
        assertTrue(store.discard(page, page.items.single()))
        assertEquals(TrackerWorkReason.DISCARDED, database.retainTrackerWork(unowned, TrackerWorkReason.UNKNOWN_ORIGIN).reason)
        assertTrue(store.page(TrackerReviewGroup.UNASSIGNED).items.isEmpty())
        assertEquals(1, database.trackerWorkReviews("another").size); assertEquals(0, scheduled)
    }

    @Test fun deliveryReviewInvalidationIsCommittedAndDoesNotFollowOrdinaryClockTicks() = runBlocking<Unit> {
        val before = database.trackerDeliveryChanges.value
        database.transaction(profile) { checkpointLegacyEpisode(accountScope(), 42, 2.0, 50_000, 100_000, false) }
        assertEquals(before, database.trackerDeliveryChanges.value)
        try { database.transaction(profile) {
            queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "true")
            throw IOException("Fixture rollback")
        }; fail("Rollback committed") } catch (_: IOException) {}
        assertEquals(before, database.trackerDeliveryChanges.value)
        database.transaction(profile) { queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "true") }
        assertEquals(before + 1, database.trackerDeliveryChanges.value)
        val page = store.page(TrackerReviewGroup.CHOICES)
        assertTrue(store.discard(page, page.items.single()))
        assertEquals(before + 2, database.trackerDeliveryChanges.value)
    }
}
