package com.anilili.data.profiles

import android.app.Application
import android.content.SharedPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.anilili.data.backup.*
import com.anilili.data.library.HistoryEntry
import com.anilili.data.model.*
import com.anilili.data.reading.ReadingProgressStore
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import java.io.File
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ProfileRecoveryLifecycleTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var files: ProfileRecoveryFiles
    private lateinit var original: LocalProfile
    private var failSettings = false
    private var failReadback = false
    private var failDiscard = false
    private val sourceHistory = HistoryEntry(42, "Recovered anime", null, 2.5, provider = "auto", category = "sub",
        positionMs = 25, durationMs = 100, updatedAt = 10, unwatchedEpisodes = setOf(1.0))
    private val novel = MediaRef(MediaKind.NOVEL, "al-88", listOf(MediaAlias("anilist:manga", JsonPrimitive(88), true, IdentityProvenance("fixture"))), "NOVEL")
    private val revision = "text-sha256-" + "a".repeat(64)
    private fun reload() { ReflectionHelpers.setField(Profiles, "prefs", null); Profiles.init(context) }
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath("recovery.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "recovery.db")
        files = ProfileRecoveryFiles(File(context.filesDir, "profiles"))
        reload(); original = Profiles.createFirst("Original viewer", null, 0)
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().commit())
        database.importLegacyProfile(original.id, LegacyMediaSnapshot(mapOf("history" to storageJson.encodeToString(listOf(sourceHistory.copy(anilistId = 7))))))
        context.preferencesDataStoreFile("anilili_settings").apply { parentFile!!.mkdirs(); writeText("unreadable original settings") }
    }
    @After fun close() {
        database.close(); context.deleteDatabase("recovery.db")
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit())
        reload(); ReflectionHelpers.setField(Profiles, "prefs", null)
    }
    private fun document(): BackupDocument {
        val base = BackupManager.recoveryDocument(BackupDocument(history = listOf(sourceHistory),
            settings = buildJsonObject { put("default_quality", "1080") }, searchHistory = listOf("a < b & c")), "source-profile")
        val rows = listOf(BackupMediaRow("LIBRARY", buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(novel)); put("title", "Retained novel")
        }), BackupMediaRow("PROGRESS", buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(novel)); put("unitId", "chapter-one"); put("readingFraction", .65)
            put("textOffset", 123); put("sectionId", revision); put("updatedAt", 20L)
        }), BackupMediaRow("READING_POSITION", buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(novel)); put("unitId", "chapter-one"); put("position", 650)
            put("total", 1000); put("markedRead", false); put("updatedAt", 20L)
        }))
        val media = checkNotNull(base.media)
        return base.copy(media = media.copy(rows = media.rows + rows),
            credentials = SealedCredentials(ciphertext = "sealed-login-not-for-recovery"))
    }
    private fun work() = ProfileRecoveryWork(files,
        writeSettings = { file, settings -> if (failSettings) throw IOException("Settings unavailable"); SettingsStore.writeInactiveBackupSettings(file, settings) },
        restoreMedia = { id, media -> database.restoreRecoveryProfile(id, media, activeProfile = { Profiles.storageProfileId }, verify = {
            legacyLibraryState(); if (failReadback) throw IOException("Readback interrupted")
        }) },
        discard = { id ->
            val scopes = database.profileStorageScopes(id) { Profiles.activeId.value }
            Profiles.removeSavedProfileFiles(id)
            if (failDiscard) throw IOException("Discard interrupted before native cleanup")
            database.purgeInactiveProfile(id, scopes) { Profiles.activeId.value }
        })
    private fun refuseRegistryCommit(number: Int) {
        val original = context.getSharedPreferences("anilili_profiles", 0)
        var commits = 0
        ReflectionHelpers.setField(Profiles, "prefs", object : SharedPreferences by original {
            override fun edit(): SharedPreferences.Editor {
                val editor = original.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
                    override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { editor.putBoolean(key, value); return this }
                    override fun remove(key: String?): SharedPreferences.Editor { editor.remove(key); return this }
                    override fun commit(): Boolean { if (++commits == number) { editor.apply(); return false }; return editor.commit() }
                }
            }
        })
    }

    @Test fun interruptedPreparationKeepsOneHiddenIdAndResumesWithoutTouchingTheOriginalProfile() = runBlocking<Unit> {
        val originalState = database.transaction(original.id) { legacyLibraryState() }
        failSettings = true
        assertTrue(runCatching { Profiles.prepareRecovery(document(), "Recovered viewer", work()) }.isFailure)
        val pending = checkNotNull(Profiles.pendingRecovery.value)
        assertFalse(pending.ready); assertEquals(listOf(original), Profiles.profiles.value)
        assertEquals(original.id, Profiles.activeId.value)
        assertFalse(File(context.filesDir, "profiles/${pending.profile.id}/$RECOVERY_BACKUP_FILE").readText().contains("sealed-login-not-for-recovery"))
        reload(); assertEquals(pending, Profiles.pendingRecovery.value)
        failSettings = false
        val ready = Profiles.resumeRecovery(work())
        assertTrue(ready.ready); assertEquals(pending.profile.id, ready.profile.id)
        assertEquals(original.id, Profiles.activeId.value)
        assertEquals(2, Profiles.profiles.value.size)
        assertEquals(originalState, database.transaction(original.id) { legacyLibraryState() })
        assertEquals("unreadable original settings", context.preferencesDataStoreFile("anilili_settings").readText())
        database.transaction(ready.profile.id) {
            assertEquals(sourceHistory, legacyLibraryState().history.single())
            assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty()); assertTrue(outbox().isEmpty())
        }
        assertEquals(650 to 123, ReadingProgressStore(database).novelResume(ready.profile.id, novel, "chapter-one", revision))
        assertTrue(File(context.filesDir, "profiles/${ready.profile.id}/anilili_search_history.xml").readText().contains("&amp;"))
    }

    @Test fun failedNativeReadbackNeverPublishesPartialProfileAndRetryUsesTheSameTarget() = runBlocking<Unit> {
        failReadback = true
        assertTrue(runCatching { Profiles.prepareRecovery(document(), "Recovered", work()) }.isFailure)
        val pending = checkNotNull(Profiles.pendingRecovery.value)
        assertEquals(listOf(original), Profiles.profiles.value)
        database.transaction(pending.profile.id) { assertTrue(entities(LocalCollection.LIBRARY).isEmpty()); assertTrue(outbox().isEmpty()) }
        failReadback = false
        assertEquals(pending.profile.id, Profiles.resumeRecovery(work()).profile.id)
        assertEquals(2, Profiles.profiles.value.size)
    }

    @Test fun failedPrepareCommitCreatesNoTargetAndFailedReadyCommitKeepsItHiddenUntilRetry() = runBlocking<Unit> {
        refuseRegistryCommit(1)
        assertTrue(runCatching { Profiles.prepareRecovery(document(), "Recovered", work()) }.isFailure)
        assertNull(Profiles.pendingRecovery.value); assertEquals(listOf(original), Profiles.profiles.value)
        assertFalse(File(context.filesDir, "profiles").exists())
        reload(); refuseRegistryCommit(2)
        assertTrue(runCatching { Profiles.prepareRecovery(document(), "Recovered", work()) }.isFailure)
        val pending = checkNotNull(Profiles.pendingRecovery.value)
        assertFalse(pending.ready); assertEquals(listOf(original), Profiles.profiles.value)
        reload()
        assertEquals(pending, Profiles.pendingRecovery.value)
        assertTrue(Profiles.resumeRecovery(work()).ready)
        assertEquals(listOf(original, pending.profile), Profiles.profiles.value)
    }

    @Test fun discardPurgesOnlyTheJournalTargetAndRecoveryCannotWriteIntoAnActiveOrBoundProfile() = runBlocking<Unit> {
        val ready = Profiles.prepareRecovery(document(), "Recovered", work())
        val before = database.transaction(original.id) { legacyLibraryState() }
        Profiles.discardRecovery(work())
        assertNull(Profiles.pendingRecovery.value); assertEquals(listOf(original), Profiles.profiles.value)
        assertFalse(File(context.filesDir, "profiles/${ready.profile.id}").exists())
        database.transaction(ready.profile.id) { assertTrue(collectionCounts().values.all { it == 0 }) }
        assertEquals(before, database.transaction(original.id) { legacyLibraryState() })
        val media = checkNotNull(BackupManager.recoveryDocument(document(), "unused").media).prepare()
        assertTrue(runCatching { database.restoreRecoveryProfile(original.id, media, activeProfile = { original.id }) }.isFailure)
        database.transaction("bound") { activateBinding(CloudBinding("account", "remote")) }
        assertTrue(runCatching { database.restoreRecoveryProfile("bound", media, activeProfile = { original.id }) }.isFailure)
        assertEquals(before, database.transaction(original.id) { legacyLibraryState() })
    }

    @Test fun interruptedDiscardHidesTheTargetAndRetainsItsOwnershipForRetryAfterRestart() = runBlocking<Unit> {
        val ready = Profiles.prepareRecovery(document(), "Recovered", work())
        failDiscard = true
        assertTrue(runCatching { Profiles.discardRecovery(work()) }.isFailure)
        assertEquals(ProfileRecoveryPhase.DISCARDING, Profiles.pendingRecovery.value!!.phase)
        assertEquals(listOf(original), Profiles.profiles.value)
        assertTrue(runCatching { Profiles.resumeRecovery(work()) }.isFailure)
        reload()
        assertEquals(ready.profile.id, Profiles.pendingRecovery.value!!.profile.id)
        failDiscard = false
        Profiles.discardRecovery(work())
        assertNull(Profiles.pendingRecovery.value)
        database.transaction(ready.profile.id) { assertTrue(collectionCounts().values.all { it == 0 }) }
        assertEquals(listOf(original), Profiles.profiles.value)
    }

    @Test fun recoveryRestartPreservesOriginalFilesSkipsUnreadableDeviceCarryAndWaitsForANewProcess() = runBlocking<Unit> {
        val ready = Profiles.prepareRecovery(document(), "Recovered", work())
        assertTrue(runCatching { Profiles.prepareRecoveryRestart({ false }, work()) }.isFailure)
        assertEquals(ready.profile.id, Profiles.prepareRecoveryRestart({ true }, work()))
        Profiles.init(context) // Repeated init in the still-running process must not switch live owners.
        assertEquals(original.id, Profiles.activeId.value)
        reload() // Simulates the next process's registry/file preparation, not a device/process test.
        assertEquals(ready.profile.id, Profiles.activeId.value)
        assertNull(Profiles.pendingRecovery.value); assertNull(Profiles.outgoingSettingsFile)
        assertEquals("unreadable original settings", File(context.filesDir, "profiles/${original.id}/anilili_settings.preferences_pb").readText())
        assertNotEquals("unreadable original settings", context.preferencesDataStoreFile("anilili_settings").readText())
        database.transaction(original.id) { assertEquals(7, legacyLibraryState().history.single().anilistId) }
        database.transaction(ready.profile.id) { assertEquals(42, legacyLibraryState().history.single().anilistId) }
    }

    @Test fun failedActivationCommitRetriesTheImmutableSwitchWithoutOverwritingTheOriginalSnapshot() = runBlocking<Unit> {
        val ready = Profiles.prepareRecovery(document(), "Recovered", work())
        Profiles.prepareRecoveryRestart({ true }, work())
        refuseRegistryCommit(2) // Save-original marker succeeds; final active-profile commit fails.
        ReflectionHelpers.setField(Profiles, "initializationComplete", false)
        assertTrue(runCatching { ReflectionHelpers.callInstanceMethod<Unit>(Profiles, "applyPendingSwitch") }.isFailure)
        val registry = context.getSharedPreferences("anilili_profiles", 0)
        assertEquals(original.id, registry.getString("active", null))
        assertEquals(ready.profile.id, registry.getString("pending_switch", null))
        assertEquals("${original.id}:${ready.profile.id}", registry.getString("switch_saved", null))
        assertEquals(original.id, Profiles.activeId.value)
        assertEquals("unreadable original settings", File(context.filesDir, "profiles/${original.id}/anilili_settings.preferences_pb").readText())
        Profiles.init(context) // A failed initialization may retry; the normal initialized path cannot.
        assertEquals(ready.profile.id, Profiles.activeId.value)
        assertNull(Profiles.pendingRecovery.value); assertNull(Profiles.outgoingSettingsFile)
        assertEquals("unreadable original settings", File(context.filesDir, "profiles/${original.id}/anilili_settings.preferences_pb").readText())
    }

    @Test fun unprofiledLegacyRecoveryAdoptsDefaultIdentityBeforeAddingOrRestartingTheRestoredProfile() = runBlocking<Unit> {
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit())
        reload(); assertNull(Profiles.activeId.value); assertTrue(Profiles.profiles.value.isEmpty())
        val ready = Profiles.prepareRecovery(document(), "Recovered", work())
        assertEquals("default", Profiles.activeId.value)
        assertEquals(listOf("default", ready.profile.id), Profiles.profiles.value.map { it.id })
        database.transaction("default") { assertEquals(7, legacyLibraryState().history.single().anilistId) }
        Profiles.prepareRecoveryRestart({ true }, work()); reload()
        assertEquals(ready.profile.id, Profiles.activeId.value)
        assertEquals("unreadable original settings", File(context.filesDir, "profiles/default/anilili_settings.preferences_pb").readText())
        database.transaction("default") { assertEquals(7, legacyLibraryState().history.single().anilistId) }
    }

    @Test fun failedLegacyAdoptionCommitPublishesNeitherProfileNorRecoveryOwnership() = runBlocking<Unit> {
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit()); reload()
        refuseRegistryCommit(1)
        assertTrue(runCatching { Profiles.prepareRecovery(document(), "Recovered", work()) }.isFailure)
        assertTrue(Profiles.profiles.value.isEmpty()); assertNull(Profiles.activeId.value); assertNull(Profiles.pendingRecovery.value)
        assertFalse(File(context.filesDir, "profiles").exists())
        reload(); assertTrue(Profiles.profiles.value.isEmpty()); assertNull(Profiles.activeId.value)
        database.transaction("default") { assertEquals(7, legacyLibraryState().history.single().anilistId) }
    }

    @Test fun brokenOrAmbiguousRegistryNeverBecomesAnEmptyGuestOrAllowsRecoveryToOverwriteIt() = runBlocking<Unit> {
        val registry = context.getSharedPreferences("anilili_profiles", 0)
        val examples = listOf(
            "damaged registry" to "default",
            storageJson.encodeToString(listOf(original, original)) to "default",
            storageJson.encodeToString(listOf(original.copy(id = "../outside"))) to "../outside",
            storageJson.encodeToString(listOf(original)) to "missing-profile",
            storageJson.encodeToString(listOf(original)) to null,
        )
        for ((raw, active) in examples) {
            assertTrue(registry.edit().putString("profiles", raw).putString("active", active).commit())
            assertTrue(runCatching { reload() }.isFailure)
            assertTrue(runCatching { Profiles.prepareRecovery(document(), "Recovered", work()) }.isFailure)
            assertEquals(raw, registry.getString("profiles", null))
            assertEquals(active, registry.getString("active", null))
        }
        assertFalse(File(context.filesDir, "profiles").exists())
        assertEquals("unreadable original settings", context.preferencesDataStoreFile("anilili_settings").readText())
        database.transaction("default") { assertEquals(7, legacyLibraryState().history.single().anilistId) }
    }
}
