package com.anilili.data.storage

import android.app.Application
import com.anilili.data.backup.exportMediaBackup
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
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
class TrackerWorkReviewTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "tracker-review.db"
    private lateinit var database: MediaDatabase
    @Before fun open() { context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name) }
    @After fun close() { database.close(); context.deleteDatabase(name) }
    private fun receipt(profile: String? = null) = TrackerWorkReceipt(UUID.randomUUID().toString(), profile,
        profile?.let { "a".repeat(64) }, profile?.let { "b".repeat(64) }, buildJsonObject {
            put("service", "SIMKL"); put("animeId", 42); put("op", "progress"); put("value", "2"); put("valid", true)
        })

    @Test fun receiptSurvivesReopenWithoutAdoptingAnActiveProfileOrChangingPortableAndSourceRevisions() = runBlocking<Unit> {
        val unknown = receipt(); val owned = receipt("one"); val other = receipt("two")
        val global = database.changes.value; val registry = database.registryChanges.value
        val legacy = database.legacyChanges.value; val library = database.libraryChanges.value
        val retained = database.retainTrackerWork(unknown, TrackerWorkReason.UNKNOWN_ORIGIN)
        database.retainTrackerWork(owned, TrackerWorkReason.SIGNED_OUT)
        database.retainTrackerWork(other, TrackerWorkReason.UNMAPPED)
        assertEquals(global, database.changes.value); assertEquals(registry, database.registryChanges.value)
        assertEquals(legacy, database.legacyChanges.value); assertEquals(library, database.libraryChanges.value)
        assertEquals(3L, database.trackerReviewChanges.value)
        database.transaction("one") {
            assertTrue(exportMediaBackup(accountScope()).rows.isEmpty()); assertTrue(outbox().isEmpty())
        }
        assertEquals(listOf(retained), database.trackerWorkReviews(null))
        assertEquals(listOf(owned), database.trackerWorkReviews("one").map { it.receipt })
        assertEquals(listOf(other), database.trackerWorkReviews("two").map { it.receipt })
        database.close(); database = MediaDatabase(context, name)
        assertEquals(retained, database.trackerWorkReceipt(unknown.workId))
        assertEquals(listOf(retained), database.trackerWorkReviews(null))
        assertEquals(retained, database.retainTrackerWork(unknown, TrackerWorkReason.RETRY_LIMIT))
        assertEquals(0L, database.trackerReviewChanges.value)
    }

    @Test fun explicitDiscardIsCompareAndSetAndAReplayedWorkerCannotResurrectIt() = runBlocking<Unit> {
        val operation = receipt()
        val retained = database.retainTrackerWork(operation, TrackerWorkReason.UNKNOWN_ORIGIN)
        assertFalse(database.discardTrackerWork(retained.copy(revision = 5)))
        assertTrue(database.discardTrackerWork(retained)); assertFalse(database.discardTrackerWork(retained))
        assertTrue(database.trackerWorkReviews(null).isEmpty())
        val replayed = database.retainTrackerWork(operation, TrackerWorkReason.UNKNOWN_ORIGIN)
        assertEquals(TrackerWorkReason.DISCARDED, replayed.reason); assertEquals(2L, replayed.revision)
        assertEquals(2L, database.trackerReviewChanges.value)
        try { database.retainTrackerWork(operation.copy(payload = buildJsonObject { put("different", true) }), TrackerWorkReason.REJECTED); fail("Identity reused") }
        catch (_: IllegalStateException) {}
        assertEquals(replayed, database.trackerWorkReceipt(operation.workId))
    }

    @Test fun rolledBackWritesCannotPublishAReviewOrLoseTheOriginalSchedulingReceipt() = runBlocking<Unit> {
        val original = database.retainTrackerWork(receipt(), TrackerWorkReason.UNKNOWN_ORIGIN)
        val revision = database.trackerReviewChanges.value
        try {
            database.trackerReviewTransaction<Unit> {
                delete("tracker_work_review", null, null)
                throw IOException("Fixture storage failure")
            }
            fail("Failed transaction committed")
        } catch (_: IOException) {}
        assertEquals(listOf(original), database.trackerWorkReviews(null))
        assertEquals(revision, database.trackerReviewChanges.value)
    }

    @Test fun paginationIsStableAndExplicitProfileDeletionPreservesOtherAndUnownedWork() = runBlocking<Unit> {
        val unknown = (1..5).map { database.retainTrackerWork(receipt(), TrackerWorkReason.UNKNOWN_ORIGIN) }
        val removed = database.retainTrackerWork(receipt("removed"), TrackerWorkReason.ORIGIN_CHANGED)
        val kept = database.retainTrackerWork(receipt("kept"), TrackerWorkReason.UNMAPPED)
        assertEquals(unknown.take(2), database.trackerWorkReviews(null, limit = 2))
        assertEquals(unknown.drop(2).take(2), database.trackerWorkReviews(null, after = unknown[1].sequence, limit = 2))
        val scopes = database.profileStorageScopes("removed") { "kept" }
        assertEquals(1, database.purgeInactiveProfile("removed", scopes) { "kept" })
        assertNull(database.trackerWorkReceipt(removed.receipt.workId))
        assertEquals(listOf(kept), database.trackerWorkReviews("kept")); assertEquals(unknown, database.trackerWorkReviews(null))
    }

    @Test fun schemaElevenUpgradeAddsOnlyRecoveryStorageAndPreservesOriginalLibraryAndOutbox() = runBlocking<Unit> {
        val row = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(com.anilili.data.model.legacyAndroidAnimeRef(42))); put("title", "Original")
        })
        database.transaction("one") { activateBinding(CloudBinding("account", "remote")); put(row) }
        val pending = database.transaction("one") { outbox() }
        database.writableDatabase.apply { execSQL("DROP TABLE tracker_work_review"); version = 11 }
        database.close(); database = MediaDatabase(context, name)
        assertEquals(MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        database.transaction("one") { assertEquals(row, entity(row.collection, row.key)); assertEquals(pending, outbox()) }
        assertTrue(database.trackerWorkReviews(null).isEmpty())
        val retained = database.retainTrackerWork(receipt(), TrackerWorkReason.UNKNOWN_ORIGIN)
        assertEquals(retained, database.trackerWorkReceipt(retained.receipt.workId))
    }

    @Test fun partialOwnersRawGrantLikeIdentitiesOversizedPayloadsAndUnboundedQueriesAreRejected() = runBlocking<Unit> {
        val original = receipt("one")
        for (candidate in listOf<() -> Unit>(
            { original.copy(profile = null) }, { original.copy(loginKey = "private-grant") },
            { original.copy(scopeKey = "https://account.example") },
            { original.copy(payload = buildJsonObject { put("oversized", "x".repeat(2049)) }) }
        )) { try { candidate(); fail("Unsafe receipt accepted") } catch (_: IllegalArgumentException) {} }
        try { database.trackerWorkReviews(null, limit = 101); fail("Unbounded review") } catch (_: IllegalArgumentException) {}
        try { database.trackerWorkReviews(null, after = -1); fail("Invalid cursor") } catch (_: IllegalArgumentException) {}
    }

    @Test fun explicitAttributionAndItsNativeEventAreOneTransactionAndTheOldWorkerCannotRecreateIt() = runBlocking<Unit> {
        val unowned = receipt()
        val retained = database.retainTrackerWork(unowned, TrackerWorkReason.UNKNOWN_ORIGIN)
        val target = LegacyTrackerTarget(LegacyProgressService.SIMKL, "c".repeat(64))
        val before = database.trackerReviewChanges.value
        try { database.transaction("one") {
            check(transferTrackerWork(retained))
            queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(target), LegacyProgressOrigin.REVIEW)
            throw IOException("Fixture failed before adoption commit")
        }; fail("Partial adoption committed") } catch (_: IOException) {}
        assertEquals(retained, database.trackerWorkReceipt(unowned.workId)); assertEquals(before, database.trackerReviewChanges.value)
        database.transaction("one") { assertTrue(pendingLegacyProgress(target).isEmpty()) }
        database.transaction("one") {
            assertTrue(transferTrackerWork(retained))
            queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(target), LegacyProgressOrigin.REVIEW)
        }
        assertEquals(before + 1, database.trackerReviewChanges.value)
        assertTrue(database.trackerWorkReviews(null).isEmpty())
        assertEquals(TrackerWorkReason.TRANSFERRED, database.retainTrackerWork(unowned, TrackerWorkReason.UNKNOWN_ORIGIN).reason)
        database.close(); database = MediaDatabase(context, name)
        database.transaction("one") {
            assertFalse(transferTrackerWork(retained))
            assertEquals(LegacyProgressOrigin.REVIEW, pendingLegacyProgress(target).single().event.origin)
        }
        database.transaction("another") { assertTrue(pendingLegacyProgress(target).isEmpty()) }
    }
}
