package com.anilili.data.storage

import android.app.Application
import android.content.ContentValues
import com.anilili.data.auth.AccountService
import com.anilili.data.library.HistoryEntry
import com.anilili.data.model.legacyAndroidAnimeRef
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
class ProfileStorageRemovalTest {
    private val name = "profile-remove.db"
    private lateinit var database: MediaDatabase
    private val first = CloudBinding("first-account", "first-remote")
    private val second = CloudBinding("second-account", "second-remote")
    private var active: String? = "active"
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("removed", LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(listOf(HistoryEntry(42, "Title", null, 2.0, provider = "auto", category = "sub"))))))
        database.transaction("removed") {
            queueLegacyProgress(accountScope(), 42, "legacy-episode:2", 2, 12, listOf(LegacyTrackerTarget(AccountService.ANILIST, "a".repeat(64))))
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", "libraryViewNames"); put("value", "original") }))
            activateBinding(first); put(item(43)); claimOutbox()
            activateBinding(second, replaceExisting = true); put(item(44)); setCursor("a".repeat(16))
        }
        database.transaction("active") { put(item(99)) }
        database.registryTransaction(write = true) {
            insertOrThrow("extension_artifacts", null, ContentValues().apply { put("sha256", "retained-fixture"); put("byte_count", 1) })
        }
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private fun item(id: Int) = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
        put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(id))); put("title", "Title $id")
    })
    private suspend fun counts(profile: String) = database.registryTransaction {
        (LocalCollection.entries.map { it.table } + listOf("sync_outbox", "entity_revisions", "sync_cursors", "legacy_sections", "migration_state", "profile_bindings"))
            .associateWith { table -> rawQuery("SELECT COUNT(*) FROM $table WHERE profile_id=?", arrayOf(profile)).use { it.moveToFirst(); it.getLong(0) } }
    }

    @Test fun purgeCapturesAllOwnersAndRemovesOnlyTheRequestedProfilesRowsAcrossReopen() = runBlocking<Unit> {
        val scopes = database.profileStorageScopes("removed") { active }
        assertEquals(setOf("guest", "local-profile", first.scope, second.scope), scopes)
        val retained = counts("active")
        assertTrue(database.purgeInactiveProfile("removed", scopes) { active } > 0)
        assertTrue(counts("removed").values.all { it == 0L }); assertEquals(retained, counts("active"))
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_artifacts", null).use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) } }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertTrue(counts("removed").values.all { it == 0L }); assertEquals(retained, counts("active"))
        assertEquals(0, database.purgeInactiveProfile("removed", scopes) { active })
    }

    @Test fun activeAndUnprofiledDefaultCannotBeRemovedOrInventOwnership() = runBlocking<Unit> {
        val before = counts("removed"); active = "removed"
        try { database.profileStorageScopes("removed") { active }; fail("Active profile admitted") } catch (_: IllegalStateException) { }
        try { database.purgeInactiveProfile("removed", setOf("guest")) { active }; fail("Active purge admitted") } catch (_: IllegalStateException) { }
        try { database.profileStorageScopes("default") { null }; fail("Unprofiled active storage admitted") } catch (_: IllegalStateException) { }
        assertEquals(before, counts("removed"))
        try { profileStorageAccount("removed", "account:a:b:c"); fail("Ambiguous owner accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun changingOwnershipOrActivationCannotPartiallyPurgeTheProfile() = runBlocking<Unit> {
        val scopes = database.profileStorageScopes("removed") { active }
        database.transaction("removed") { activateBinding(CloudBinding("late-account", "late-profile"), replaceExisting = true); put(item(45)) }
        val before = counts("removed"); val revision = database.changes.value
        try { database.purgeInactiveProfile("removed", scopes) { active }; fail("Unrecorded owner purged") } catch (_: IllegalStateException) { }
        assertEquals(before, counts("removed")); assertEquals(revision, database.changes.value)
        val refreshed = database.profileStorageScopes("removed") { active }
        var checks = 0
        try { database.purgeInactiveProfile("removed", refreshed) { if (++checks == 1) "active" else "removed" }; fail("Activation race purged") }
        catch (_: IllegalStateException) { }
        assertEquals(before, counts("removed")); assertEquals(revision, database.changes.value)
    }
}
