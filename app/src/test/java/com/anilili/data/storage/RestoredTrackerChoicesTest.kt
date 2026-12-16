package com.anilili.data.storage

import android.app.Application
import com.anilili.data.backup.*
import com.anilili.data.library.*
import com.anilili.data.auth.AccountService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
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
class RestoredTrackerChoicesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "restore-tracker-intent.db"
    private val profile = "one"
    private lateinit var database: MediaDatabase
    private val primary = LegacyTrackerTarget(AccountService.ANILIST, "a".repeat(64))
    private val simkl = LegacyTrackerTarget(LegacyProgressService.SIMKL, "b".repeat(64))
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
    }
    @After fun close() { database.close(); context.deleteDatabase(name) }

    @Test fun adoptionCancelsOnlyReplacedTitleWorkAndFreshChoicesUseTheRestoredSnapshotWithoutSimklImport() = runBlocking<Unit> {
        val saved = WatchlistEntry(42, "Restored saved title", null)
        database.importLegacyProfile(profile, LegacyMediaSnapshot(mapOf(
            "watchlist" to storageJson.encodeToString(listOf(saved)),
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Favourites", listOf(saved), 1)))
        )))
        val backup = database.transaction(profile) { exportMediaBackup(accountScope()).prepare() }
        database.transaction(profile) {
            changeLegacySaves(accountScope(), listOf(WatchlistEntry(43, "Unrelated", null)), emptySet(), true)
            setLegacyListMember(accountScope(), "Favourites", WatchlistEntry(43, "Unrelated", null), member = true, keepEmptyMalList = false)
            queueLegacySavedDelivery(accountScope(), listOf(42))
            queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(primary, simkl))
            queueLegacyProgress(accountScope(), 43, "legacy-episode:3", 3, 12, listOf(primary, simkl))
            queueLegacyTrackerIntent(accountScope(), 42, simkl, "status", "DROPPED")
            queueLegacyTrackerIntent(accountScope(), 43, simkl, "saved", "true")
            val ops = legacyLibraryState().customListOps
            writeListOps(ops, ops.added("Favourites", 42).added("Favourites", 43))
        }
        val plan = database.transaction(profile) { prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.USE_BACKUP) }
        database.transaction(profile) { applyMediaRestore(plan) }
        database.transaction(profile) {
            assertEquals(listOf(43), pendingLegacyProgress(primary).map { it.event.animeId })
            assertEquals(listOf(43), pendingLegacyProgress(simkl).map { it.event.animeId })
            assertEquals(listOf(43), pendingLegacyTrackerIntents(simkl).map { it.animeId })
            assertFalse(42 in legacyLibraryState().pendingSavedSync); assertTrue(43 in legacyLibraryState().pendingSavedSync)
            assertFalse(42 in legacyLibraryState().customListOps.adds["favourites"].orEmpty())
            queueRestoredTrackerChoices(accountScope(), plan, savedSync = true)
            val state = legacyLibraryState()
            assertTrue(state.pendingSavedSync.containsAll(listOf(42, 43)))
            assertTrue(state.customListOps.adds["favourites"].orEmpty().containsAll(listOf(42, 43)))
            assertTrue(pendingLegacyTrackerIntents(simkl).none { it.animeId == 42 })
            assertTrue(pendingLegacyProgress(primary).none { it.event.animeId == 42 })
        }
    }

    @Test fun backupAccountAdoptionCanClearOldTrackerProjectionsWithoutImportingEveryDeviceList() = runBlocking<Unit> {
        val saved = WatchlistEntry(42, "Device title", null)
        database.importLegacyProfile(profile, LegacyMediaSnapshot(mapOf(
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Device only", listOf(saved), 1)))
        )))
        database.transaction(profile) {
            synchronizeLegacyTrackerOwner(accountScope(), "ANILIST:" + "c".repeat(64), requeueDeviceLists = false)
            assertTrue(legacyLibraryState().customListOps.isEmpty)
            assertEquals(listOf(42), legacyLibraryState().customLists.single().entries.map { it.anilistId })
        }
    }
}
