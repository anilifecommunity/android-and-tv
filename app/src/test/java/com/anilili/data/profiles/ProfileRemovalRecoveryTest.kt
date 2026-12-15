package com.anilili.data.profiles

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.anilili.data.library.HistoryEntry
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.reading.ReadingProfileFiles
import com.anilili.data.reading.readingScopeOwnerKey
import com.anilili.data.storage.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ProfileRemovalRecoveryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "profile-journal.db"
    private lateinit var database: MediaDatabase
    private val binding = CloudBinding("account", "remote")
    private fun reload() { ReflectionHelpers.setField(Profiles, "prefs", null); Profiles.init(context) }
    private fun refuseRegistryCommit(number: Int) {
        val original = context.getSharedPreferences("anilili_profiles", Context.MODE_PRIVATE)
        var commits = 0
        val wrapped = object : SharedPreferences by original {
            override fun edit(): SharedPreferences.Editor {
                val editor = original.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value); return this
                    }
                    override fun commit(): Boolean {
                        if (++commits == number) { editor.apply(); return false }
                        return editor.commit()
                    }
                }
            }
        }
        ReflectionHelpers.setField(Profiles, "prefs", wrapped)
    }
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        reload(); Profiles.createFirst("Active", null, 0)
    }
    @After fun close() { database.close(); context.deleteDatabase(name) }

    private suspend fun target(): LocalProfile {
        val profile = Profiles.add("Remove", null, 1)!!
        database.importLegacyProfile(profile.id, LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(
            listOf(HistoryEntry(42, "Title", null, 2.0, provider = "auto", category = "sub"))))))
        database.transaction(profile.id) {
            activateBinding(binding)
            put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(43))); put("title", "Bound title")
            }))
        }
        val saved = File(context.filesDir, "profiles/${profile.id}").apply { assertTrue(mkdirs()) }
        File(saved, "miruro_auth.xml").writeText("private-fixture")
        val chapter = File(context.filesDir, "reading-chapters/${readingScopeOwnerKey(AccountScope(profile.id, binding))}/${"a".repeat(32)}").apply { assertTrue(mkdirs()) }
        File(chapter, "chapter.txt").writeText("private-fixture")
        return profile
    }

    private fun work(remove: suspend (String, Set<String>) -> Unit = { id, scopes ->
        ReadingProfileFiles.remove(context.filesDir, id, scopes) { Profiles.activeId.value }
        Profiles.removeSavedProfileFiles(id)
    }, purge: suspend (String, Set<String>) -> Unit = { id, scopes ->
        database.purgeInactiveProfile(id, scopes) { Profiles.activeId.value }; Unit
    }) = ProfileRemovalWork(
        scopes = { id -> database.profileStorageScopes(id) { Profiles.activeId.value } }, removeFiles = remove, purgeRecords = purge,
    )

    @Test fun failuresBeforeFilesBeforePurgeAndAfterPurgeRetainJournalAndRecoverExactOwnersAfterRestart() = runBlocking<Unit> {
        val shared = context.getSharedPreferences("miruro_auth", Context.MODE_PRIVATE)
        assertTrue(shared.edit().putString("shared-key-fixture", "retained").commit())
        for (point in 0..2) {
            val profile = target(); var failOnce = true; var sawRecordedOwner = false
            val removal = work(
                remove = { id, scopes ->
                    assertTrue(binding.scope in scopes); sawRecordedOwner = true
                    if (point == 0 && failOnce) { failOnce = false; throw IOException("Files unavailable") }
                    ReadingProfileFiles.remove(context.filesDir, id, scopes) { Profiles.activeId.value }
                    Profiles.removeSavedProfileFiles(id)
                },
                purge = { id, scopes ->
                    if (point == 1 && failOnce) { failOnce = false; throw IOException("Database unavailable") }
                    database.purgeInactiveProfile(id, scopes) { Profiles.activeId.value }
                    if (point == 2 && failOnce) { failOnce = false; throw IOException("Stopped before registry acknowledgment") }
                },
            )
            try { Profiles.delete(profile.id, removal); fail("Interrupted removal reported success") } catch (_: IOException) { }
            assertTrue(profile.id in Profiles.removingIds.value)
            assertTrue(Profiles.profiles.value.any { it.id == profile.id })
            try { Profiles.switchTo(Activity(), profile.id); fail("Partially removed profile could be activated") } catch (_: IllegalStateException) { }
            database.close(); database = MediaDatabase(context, name)
            reload()
            assertTrue(profile.id in Profiles.removingIds.value)
            Profiles.recoverPendingRemovals(removal)
            assertTrue(sawRecordedOwner); assertFalse(profile.id in Profiles.removingIds.value)
            assertFalse(Profiles.profiles.value.any { it.id == profile.id })
            assertFalse(File(context.filesDir, "profiles/${profile.id}").exists())
            assertFalse(File(context.filesDir, "reading-chapters/${readingScopeOwnerKey(AccountScope(profile.id, binding))}").exists())
            database.transaction(profile.id) { assertTrue(entities(LocalCollection.LIBRARY).isEmpty()); assertTrue(outbox(true).isEmpty()) }
            assertEquals("default", Profiles.activeId.value)
            assertEquals("retained", shared.getString("shared-key-fixture", null))
        }
    }

    @Test fun cancellationAfterAcceptanceCannotStrandSuccessBeforeFilesAndRecordsAreRemoved() = runBlocking<Unit> {
        val profile = target(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val removal = work(remove = { id, scopes ->
            entered.complete(Unit); release.await()
            ReadingProfileFiles.remove(context.filesDir, id, scopes) { Profiles.activeId.value }
            Profiles.removeSavedProfileFiles(id)
        })
        val operation = launch { Profiles.delete(profile.id, removal) }
        entered.await(); operation.cancel()
        assertTrue(profile.id in Profiles.removingIds.value); assertFalse(operation.isCompleted)
        release.complete(Unit); operation.join()
        assertFalse(profile.id in Profiles.removingIds.value)
        assertFalse(Profiles.profiles.value.any { it.id == profile.id })
        database.transaction(profile.id) { assertTrue(entities(LocalCollection.LIBRARY).isEmpty()) }
    }

    @Test fun activeAndPendingSwitchTargetsAreRefusedBeforeAnyCleanupBegins() = runBlocking<Unit> {
        var started = false
        val removal = ProfileRemovalWork({ started = true; setOf("guest", "local-profile") }, { _, _ -> started = true }, { _, _ -> started = true })
        assertFalse(Profiles.delete("default", removal)); assertFalse(started)
        val profile = target()
        val preferences = context.getSharedPreferences("anilili_profiles", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().putString("pending_switch", profile.id).commit())
        assertFalse(Profiles.delete(profile.id, removal)); assertFalse(started)
        assertTrue(Profiles.removingIds.value.isEmpty())
    }

    @Test fun failedJournalCommitDoesNotBeginDestructiveCleanupOrPublishRemoval() = runBlocking<Unit> {
        val profile = target()
        val preferences = context.getSharedPreferences("anilili_profiles", Context.MODE_PRIVATE)
        val before = preferences.all.toMap(); val shown = Profiles.profiles.value
        var removed = false
        refuseRegistryCommit(1)
        val removal = work(remove = { _, _ -> removed = true })
        try { Profiles.delete(profile.id, removal); fail("Failed preparation reported success") } catch (_: IOException) { }
        assertFalse(removed); assertEquals(before, preferences.all)
        assertEquals(shown, Profiles.profiles.value); assertTrue(Profiles.removingIds.value.isEmpty())
        assertTrue(File(context.filesDir, "profiles/${profile.id}/miruro_auth.xml").isFile)
    }

    @Test fun failedFinalRegistryCommitRetainsTheJournalAfterFilesAndRowsAreGoneThenRetryFinishes() = runBlocking<Unit> {
        val profile = target(); val removal = work()
        refuseRegistryCommit(2)
        try { Profiles.delete(profile.id, removal); fail("Failed registry acknowledgment reported success") } catch (_: IOException) { }
        assertTrue(profile.id in Profiles.removingIds.value)
        assertTrue(Profiles.profiles.value.any { it.id == profile.id })
        assertFalse(File(context.filesDir, "profiles/${profile.id}").exists())
        database.transaction(profile.id) { assertTrue(entities(LocalCollection.LIBRARY).isEmpty()) }
        reload(); Profiles.recoverPendingRemovals(removal)
        assertFalse(profile.id in Profiles.removingIds.value)
        assertFalse(Profiles.profiles.value.any { it.id == profile.id })
        assertEquals("default", Profiles.activeId.value)
    }
}
