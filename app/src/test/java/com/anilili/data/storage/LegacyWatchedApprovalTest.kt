package com.anilili.data.storage

import android.app.Application
import com.anilili.data.auth.AccountService
import com.anilili.data.backup.MediaBackup
import com.anilili.data.backup.BackupMediaRow
import com.anilili.data.backup.exportMediaBackup
import com.anilili.data.backup.prepare
import com.anilili.data.library.HistoryEntry
import com.anilili.data.library.WatchedEntry
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
class LegacyWatchedApprovalTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private val profile = "one"
    private val mark = WatchedEntry(42, "Local mark", null, "TV", 77, 12, 50)
    private val target = LegacyTrackerTarget(AccountService.ANILIST, "a".repeat(64))
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath("watched-approval.db").parentFile!!.mkdirs(); database = MediaDatabase(context, "watched-approval.db")
        database.importLegacyProfile(profile, LegacyMediaSnapshot(mapOf(
            "local_watched" to storageJson.encodeToString(listOf(mark)),
            "history" to storageJson.encodeToString(listOf(HistoryEntry(42, "Continue", null, 2.5, provider = "chosen", category = "dub", positionMs = 45, durationMs = 100)))
        )))
    }
    @After fun close() { database.close(); context.deleteDatabase("watched-approval.db") }

    @Test fun explicitApprovalCoversOnlyTheExactMarkAndLoginAndStaysOutOfPortableBackup() = runBlocking<Unit> {
        database.transaction(profile) {
            val before = legacyLibraryState()
            assertTrue(approvedLocalWatched(target).isEmpty())
            approveLocalWatchedUpload(accountScope(), target, listOf(mark))
            assertEquals(listOf(mark), approvedLocalWatched(target))
            assertTrue(approvedLocalWatched(LegacyTrackerTarget(AccountService.MAL, target.identity)).isEmpty())
            assertTrue(approvedLocalWatched(LegacyTrackerTarget(AccountService.ANILIST, "b".repeat(64))).isEmpty())
            assertEquals(before, legacyLibraryState())
            assertFalse(storageJson.encodeToString(MediaBackup.serializer(), exportMediaBackup(accountScope())).contains("watchedUpload-"))
        }
        database.importLegacyProfile("other", LegacyMediaSnapshot(emptyMap()))
        database.transaction("other") { assertTrue(approvedLocalWatched(target).isEmpty()) }
    }

    @Test fun removingAndRemarkingATitleRequiresAnotherExplicitChoiceAndLateAckCannotEraseItsNewMarkOrClock() = runBlocking<Unit> {
        database.transaction(profile) {
            approveLocalWatchedUpload(accountScope(), target, listOf(mark))
            editLegacyWatched(accountScope(), mark, false, false, false)
            editLegacyWatched(accountScope(), mark.copy(title = "New local choice"), true, false, false)
            val before = legacyLibraryState()
            assertTrue(approvedLocalWatched(target).isEmpty())
            assertTrue(settleApprovedLocalWatched(accountScope(), target, listOf(mark)).isEmpty())
            assertEquals(before, legacyLibraryState())
            try { approveLocalWatchedUpload(accountScope(), target, listOf(mark)); fail("Old batch approved") } catch (_: IllegalStateException) {}
        }
    }

    @Test fun approvalAndSettlementRollbackAtomicallyAndCannotAuthorizeAnUnreviewedOrOversizedBatch() = runBlocking<Unit> {
        val revision = database.changes.value
        try {
            database.transaction(profile) { approveLocalWatchedUpload(accountScope(), target, listOf(mark)); throw IOException("Fixture rollback") }
            fail("Partial approval committed")
        } catch (_: IOException) {}
        assertEquals(revision, database.changes.value)
        database.transaction(profile) {
            assertTrue(approvedLocalWatched(target).isEmpty())
            assertTrue(settleApprovedLocalWatched(accountScope(), target, listOf(mark)).isEmpty())
            try { approveLocalWatchedUpload(accountScope(), target, List(41) { mark.copy(anilistId = it + 1) }); fail("Unbounded batch accepted") } catch (_: IllegalArgumentException) {}
            approveLocalWatchedUpload(accountScope(), target, listOf(mark))
            val history = legacyLibraryState().history
            assertEquals(setOf(42), settleApprovedLocalWatched(accountScope(), target, listOf(mark)))
            assertEquals(history, legacyLibraryState().history); assertTrue(approvedLocalWatched(target).isEmpty())
        }
    }

    @Test fun identicalMarksInANewCloudBindingCannotBorrowGuestApprovalAndBackupsCannotCreatePrivateApproval() = runBlocking<Unit> {
        database.transaction(profile) {
            approveLocalWatchedUpload(accountScope(), target, listOf(mark))
            val binding = CloudBinding("account", "remote")
            activateBinding(binding)
            importLegacyWatched(accountScope(), listOf(mark))
            assertTrue(approvedLocalWatched(target).isEmpty())
            signOut(binding)
            assertEquals(listOf(mark), approvedLocalWatched(target))
        }
        val forged = MediaBackup(listOf(BackupMediaRow("LOCAL_SETTING", buildJsonObject {
            put("key", "watchedUpload-" + "a".repeat(64)); put("value", "approved")
        })))
        assertThrows(IllegalStateException::class.java) { forged.prepare() }
    }
}
