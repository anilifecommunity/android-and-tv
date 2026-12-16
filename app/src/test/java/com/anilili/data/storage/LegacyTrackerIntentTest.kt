package com.anilili.data.storage

import android.app.Application
import com.anilili.data.backup.exportMediaBackup
import com.anilili.data.library.WatchlistEntry
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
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
class LegacyTrackerIntentTest {
    private val name = "tracker-intent.db"
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private val target = LegacyTrackerTarget(LegacyProgressService.SIMKL, "a".repeat(64))
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
        database.importLegacyProfile("one", LegacyMediaSnapshot(emptyMap()))
    }
    @After fun close() { database.close(); context.deleteDatabase(name) }

    @Test fun aLocalSaveAndItsChoiceCommitTogetherOrNeitherDoesAndSurviveColdReopen() = runBlocking<Unit> {
        try {
            database.transaction("one") {
                changeLegacySaves(accountScope(), listOf(WatchlistEntry(42, "Saved", null)), emptySet(), false)
                queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "true")
                throw IOException("Fixture failed before commit")
            }
            fail("Failed save committed")
        } catch (_: IOException) {}
        database.transaction("one") { assertTrue(legacyLibraryState().watchlist.isEmpty()); assertTrue(pendingLegacyTrackerIntents(target).isEmpty()) }
        val saved = database.transaction("one") {
            changeLegacySaves(accountScope(), listOf(WatchlistEntry(42, "Saved", null)), emptySet(), false)
            queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "true")
        }
        database.close(); database = MediaDatabase(context, name)
        database.transaction("one") {
            assertEquals(listOf(saved), pendingLegacyTrackerIntents(target))
            assertEquals(42, legacyLibraryState().watchlist.single().anilistId)
            assertTrue(exportMediaBackup(accountScope()).rows.none { it.value["role"] == JsonPrimitive("tracker-intent") })
            assertTrue(outbox().isEmpty())
        }
    }

    @Test fun aPreparedProviderRequestStaysBlockedAcrossRestartUntilTheExactChoiceIsConfirmed() = runBlocking<Unit> {
        val prepared = database.transaction("one") { queueLegacyTrackerIntent(accountScope(), 42, target, "status", "DROPPED", prepared = true) }
        database.close(); database = MediaDatabase(context, name)
        database.transaction("one") {
            assertTrue(pendingLegacyTrackerIntents(target).isEmpty())
            assertEquals(listOf(prepared), pendingLegacyTrackerIntents(target, includeBlocked = true))
            assertFalse(changeLegacyTrackerIntent(accountScope(), prepared.copy(value = "COMPLETED"), LegacyIntentState.PENDING))
            assertTrue(changeLegacyTrackerIntent(accountScope(), prepared, LegacyIntentState.PENDING))
            assertFalse(changeLegacyTrackerIntent(accountScope(), prepared, null))
            assertEquals(LegacyIntentState.PENDING, pendingLegacyTrackerIntents(target).single().state)
        }
    }

    @Test fun newerExplicitChoicesSupersedeOnlyTheirOwnOlderIntentAndAnOldAckCannotConsumeThem() = runBlocking<Unit> {
        database.transaction("one") {
            val old = queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "true")
            val other = queueLegacyTrackerIntent(accountScope(), 43, target, "saved", "true")
            val latest = queueLegacyTrackerIntent(accountScope(), 42, target, "saved", "false")
            assertFalse(changeLegacyTrackerIntent(accountScope(), old, null))
            assertEquals(setOf(other.id, latest.id), pendingLegacyTrackerIntents(target).map { it.id }.toSet())
            val status = queueLegacyTrackerIntent(accountScope(), 42, target, "status", "CURRENT")
            assertEquals(3, pendingLegacyTrackerIntents(target).size)
            val removal = queueLegacyTrackerIntent(accountScope(), 42, target, "remove", "")
            assertNull(legacyTrackerIntent(latest.id, target)); assertNull(legacyTrackerIntent(status.id, target))
            assertEquals(setOf(other.id, removal.id), pendingLegacyTrackerIntents(target).map { it.id }.toSet())
            assertTrue(changeLegacyTrackerIntent(accountScope(), removal, null))
            assertEquals(listOf(other), pendingLegacyTrackerIntents(target))
        }
    }

    @Test fun blockedRetriesArePrivateAndCannotFollowOtherLoginsProfilesOrCloudBindings() = runBlocking<Unit> {
        val choice = database.transaction("one") { queueLegacyTrackerIntent(accountScope(), 42, target, "status", "COMPLETED") }
        database.transaction("one") {
            assertTrue(changeLegacyTrackerIntent(accountScope(), choice, LegacyIntentState.UNMAPPED, attempt = true))
            assertFalse(changeLegacyTrackerIntent(accountScope(), choice, null))
            assertTrue(pendingLegacyTrackerIntents(target).isEmpty())
            val blocked = pendingLegacyTrackerIntents(target, includeBlocked = true).single()
            assertEquals(1, blocked.attempts); assertEquals(LegacyIntentState.UNMAPPED, blocked.state)
            assertNull(legacyTrackerIntent(choice.id, target.copy(identity = "b".repeat(64))))
            val oldAccount = accountScope(); activateBinding(CloudBinding("account", "remote"))
            assertTrue(pendingLegacyTrackerIntents(target, includeBlocked = true).isEmpty())
            try { changeLegacyTrackerIntent(oldAccount, blocked, null); fail("Old binding ACK") } catch (_: StaleAccountScopeException) {}
        }
        database.transaction("two") { assertTrue(pendingLegacyTrackerIntents(target, includeBlocked = true).isEmpty()) }
    }
}
