package com.anilili.data.library

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStoreFile
import com.anilili.data.settings.*
import com.anilili.data.storage.*
import com.anilili.data.backup.*
import com.anilili.data.profiles.*
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okio.buffer
import okio.sink
import okio.source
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
class LegacyLibraryStartupTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("miruro_library", Context.MODE_PRIVATE)
    private val legacy get() = context.getSharedPreferences("anilili_settings", Context.MODE_PRIVATE)
    private val name = "startup.db"
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private lateinit var coordinator: LegacyLibraryStartup
    private val published = CopyOnWriteArrayList<LegacyLibraryState>()
    private lateinit var observerScope: CoroutineScope
    private val history = HistoryEntry(42, "Original", null, 3.0, provider = "chosen", category = "sub", updatedAt = 10,
        positionMs = 30, durationMs = 100, resumePoints = mapOf("2.50" to EpisodeResume(40, 100)))
    private suspend fun stopSettings() {
        val workers = ReflectionHelpers.getStaticField<CoroutineScope>(SettingsStore::class.java, "scope")
        withTimeout(5000) { workers.coroutineContext[Job]!!.children.toList().forEach { it.cancelAndJoin() } }
        ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(SettingsStore::class.java, "loaded").value = false
    }
    @Before fun open() = runBlocking<Unit> {
        stopSettings()
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
        observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        runtime = LegacyLibraryRuntime(database, { "startup" }, { published += it })
        coordinator = LegacyLibraryStartup(runtime, observerScope, { prefs.all }, { legacy.all })
        assertTrue(prefs.edit().putString("history", storageJson.encodeToString(listOf(history)))
            .putString("custom_lists", storageJson.encodeToString(listOf(CustomList("Faves", emptyList(), 5)))).commit())
        assertTrue(legacy.edit().putBoolean("autoplay", true).putBoolean("auto_sync_anilist", false)
            .putBoolean("prefer_dub", true).putString("unconsumed", "retained").commit())
        val raw = mutablePreferencesOf(
            booleanPreferencesKey("autoplay") to false,
            stringPreferencesKey("app_layout_mode") to "cinema",
            stringPreferencesKey("library_view_names") to "original-layout-labels",
            stringPreferencesKey("hidden_library_custom_list_keys") to "faves",
            stringPreferencesKey("default_quality") to "1080",
            stringPreferencesKey("content_mode") to "manga",
        )
        val file = context.preferencesDataStoreFile("anilili_settings"); file.parentFile!!.mkdirs()
        file.sink().buffer().use { PreferencesSerializer.writeTo(raw, it) }
    }
    @After fun close() = runBlocking<Unit> {
        stopSettings(); observerScope.coroutineContext[Job]!!.cancelAndJoin()
        database.close(); context.deleteDatabase(name)
    }

    @Test fun captureWinsAgainstQueuedEditsAndNativePublicationWaitsForSettingsNormalization() = runBlocking<Unit> {
        val prepared = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = coordinator.settingsHooks
        val hooks = SettingsStartupHooks(
            beforeMigrations = { read -> owner.beforeMigrations(read); prepared.complete(Unit); release.await() },
            ready = owner.ready, failed = owner.failed,
        )
        val original = prefs.all.toMap()
        SettingsStore.init(context, hooks)
        withTimeout(5000) { prepared.await() }
        assertTrue(runtime.readiness.value is LegacyLibraryReadiness.Loading)
        assertTrue(coordinator.state.value is LibraryStartupState.Loading); assertTrue(published.isEmpty())
        SettingsStore.setAutoplay(true)
        assertEquals(JsonPrimitive(false), SettingsStore.backupSettings()["autoplay"])
        val write = async(start = CoroutineStart.UNDISPATCHED) {
            runtime.mutate { account -> changeLegacySaves(account, listOf(WatchlistEntry(7, "After readiness", null)), emptySet(), false) }
        }
        assertFalse(write.isCompleted)
        release.complete(Unit)
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready }; write.await() }
        assertEquals(AppLayoutMode.LEGACY, SettingsStore.appLayoutMode.value)
        assertEquals(ContentSelection(), SettingsStore.contentSelection.value); assertEquals(ContentAvailability(), SettingsStore.contentAvailability.value)
        assertFalse(SettingsStore.autoSyncAniList.value); assertEquals(DefaultQuality.P1080, SettingsStore.defaultQuality.value)
        withTimeout(5000) { while (SettingsStore.backupSettings()["autoplay"] != JsonPrimitive(true)) yield() }
        assertEquals(original, prefs.all); assertEquals("retained", legacy.getString("unconsumed", null))
        database.transaction("startup") {
            assertEquals(JsonPrimitive(false), entity(LocalCollection.PORTABLE_SETTING, "autoPlayNext")!!.value["value"])
            assertEquals(JsonPrimitive("1080p"), entity(LocalCollection.PORTABLE_SETTING, "defaultQuality")!!.value["value"])
            assertEquals(JsonPrimitive("original-layout-labels"), entity(LocalCollection.LOCAL_SETTING, "libraryViewNames")!!.value["value"])
            assertEquals(1, entity(LocalCollection.LOCAL_SETTING, "hiddenLibraryListIds")!!.value.getValue("value").jsonArray.size)
            assertEquals(listOf(history), legacyLibraryState().history)
        }
        assertEquals(listOf(history), published.first().history)
    }

    @Test fun failedRawImportKeepsOriginalInputsAndQueuedWritesUntilRetryOnTheSameSettingsActor() = runBlocking<Unit> {
        assertTrue(prefs.edit().putString("history", "not-json").commit())
        val original = prefs.all.toMap(); val legacyOriginal = legacy.all.toMap()
        SettingsStore.init(context, coordinator.settingsHooks)
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Failed } }
        assertTrue(runtime.readiness.value is LegacyLibraryReadiness.Failed); assertTrue(published.isEmpty())
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { SettingsStore.awaitLoaded() }
        assertFalse(waiting.isCompleted)
        assertEquals(original, prefs.all); assertEquals(legacyOriginal, legacy.all)
        assertEquals(JsonPrimitive("cinema"), SettingsStore.backupSettings()["app_layout_mode"])
        val actor = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        assertTrue(prefs.edit().putString("history", storageJson.encodeToString(listOf(history))).commit())
        coordinator.retry()
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready }; waiting.await() }
        assertSame(actor, ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store"))
        assertEquals(listOf(history), published.last().history)
    }

    @Test fun migrationFailureCannotTurnAPreparedLibraryIntoReadyDefaults() = runBlocking<Unit> {
        assertTrue(legacy.edit().putString("auto_sync_anilist", "not-a-boolean").commit())
        SettingsStore.init(context, coordinator.settingsHooks)
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Failed } }
        assertTrue(runtime.readiness.value is LegacyLibraryReadiness.Failed); assertTrue(published.isEmpty())
        assertEquals("not-a-boolean", legacy.getString("auto_sync_anilist", null))
        assertTrue(legacy.edit().putBoolean("auto_sync_anilist", false).commit())
        coordinator.retry()
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready } }
        assertEquals(listOf(history), published.single().history); assertFalse(SettingsStore.autoSyncAniList.value)
    }

    @Test fun androidOnlyAndPrivateChoicesDoNotBecomePortableCredentialsOrInventedDefaults() {
        val raw = mutablePreferencesOf(stringPreferencesKey("default_quality") to "highest",
            booleanPreferencesKey("auto_sync_anilist") to false, stringPreferencesKey("extension_source_secrets") to "private-fixture")
        val snapshot = SettingsStore.captureLegacySnapshot(raw, emptyMap<String, String>(), emptyMap<String, String>())
        assertTrue(snapshot.portableSettings.isEmpty())
        assertEquals("highest", raw[stringPreferencesKey("default_quality")])
        try { SettingsStore.captureLegacySnapshot(raw, emptyMap<String, String>(), mapOf("autoplay" to "false")); fail("Malformed legacy flag accepted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun separateRecoveryPreflightAndSettingsSerializationNeverWaitForTheFailedCurrentActor() = runBlocking<Unit> {
        assertTrue(prefs.edit().putString("history", "damaged original input").commit())
        val originalLibrary = prefs.all.toMap()
        SettingsStore.init(context, coordinator.settingsHooks)
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Failed } }
        val actor = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        SettingsStore.setDefaultQuality(DefaultQuality.P720) // This ordinary write remains behind failed capture.
        val source = BackupDocument(settings = buildJsonObject {
            put("default_quality", "1080"); put("unknown_private_field", "private-setting-not-for-staging")
        }, history = listOf(history),
            credentials = SealedCredentials(ciphertext = "sealed-login-must-not-be-staged"))
        val recovered = BackupManager.recoveryDocument(source, "recovered-profile")
        assertNull(recovered.credentials); assertEquals(2, recovered.version)
        val encoded = AppBackup.encode(recovered)
        assertFalse(encoded.contains("sealed-login-must-not-be-staged"))
        assertFalse(encoded.contains("private-setting-not-for-staging"))
        val pending = PendingProfileRecovery(LocalProfile("recovered-profile", "Recovered viewer"), recoveryBackupHash(encoded.toByteArray()))
        val files = ProfileRecoveryFiles(java.io.File(context.filesDir, "profiles"))
        withTimeout(5000) {
            files.writeInput(pending, recovered)
            SettingsStore.writeInactiveBackupSettings(files.settingsFile(pending.profile.id), recovered.settings)
            SettingsStore.writeInactiveBackupSettings(files.settingsFile(pending.profile.id), recovered.settings)
        }
        assertEquals(recovered, files.readInput(pending))
        val saved = files.settingsFile(pending.profile.id).source().buffer().use { PreferencesSerializer.readFrom(it) }
        assertEquals("1080", saved[stringPreferencesKey("default_quality")])
        assertEquals("legacy", saved[stringPreferencesKey("app_layout_mode")])
        assertEquals(originalLibrary, prefs.all)
        assertTrue(published.isEmpty()); assertTrue(coordinator.state.value is LibraryStartupState.Failed)
        assertSame(actor, ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store"))
        assertEquals(JsonPrimitive("1080"), SettingsStore.backupSettings()["default_quality"])
        assertTrue(runCatching {
            SettingsStore.writeInactiveBackupSettings(files.settingsFile(pending.profile.id), buildJsonObject { put("default_quality", "720") })
        }.isFailure)
        assertEquals(recovered, files.readInput(pending))
    }

    @Test fun applicationBootstrapRetriesCriticalIOAndKeepsOneSettingsActorAfterLaterNativeFailure() = runBlocking<Unit> {
        var refuseBootstrap = true; var bootstraps = 0; var factories = 0
        val application = ApplicationStartup(observerScope, bootstrap = {
            bootstraps++
            if (refuseBootstrap) throw IOException("Critical IO unavailable")
            coordinator
        }, initializeSettings = { hooks -> factories++; SettingsStore.init(context, hooks) })
        application.start()
        withTimeout(5000) { application.state.first { it is LibraryStartupState.Failed } }
        assertTrue(published.isEmpty()); assertEquals(0, factories)
        refuseBootstrap = false
        application.retry(); application.start()
        withTimeout(5000) { application.awaitReady() }
        assertEquals(2, bootstraps); assertEquals(1, factories)
        assertEquals(AppLayoutMode.LEGACY, SettingsStore.appLayoutMode.value)
        val actor = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        assertTrue(prefs.edit().putString("history", "original input must not replay").commit())
        runtime.failInitialization(IOException("Native observer unavailable"))
        withTimeout(5000) { application.state.first { it is LibraryStartupState.Failed } }
        application.retry()
        withTimeout(5000) { application.awaitReady() }
        assertEquals(2, bootstraps); assertEquals(1, factories)
        assertSame(actor, ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store"))
        assertEquals(listOf(history), published.last().history)
    }

    @Test fun settingsFactorySetupFailureDoesNotRepeatBootstrapOrLetALoadingObserverEraseFailure() = runBlocking<Unit> {
        var factories = 0; var bootstraps = 0
        val application = ApplicationStartup(observerScope, bootstrap = { bootstraps++; coordinator }, initializeSettings = { hooks ->
            if (++factories == 1) throw IOException("Refused before creating settings actor")
            SettingsStore.init(context, hooks)
        })
        application.start()
        withTimeout(5000) { application.state.first { it is LibraryStartupState.Failed } }
        assertTrue(runCatching { withTimeout(5000) { application.awaitReady() } }.exceptionOrNull() is IOException)
        application.retry()
        withTimeout(5000) { application.awaitReady() }
        assertEquals(1, bootstraps); assertEquals(2, factories)
        assertEquals(listOf(history), published.last().history)
    }

    @Test fun globalReadyWaitsForAppliedSettingsAndLateFailureCancelsThatWait() = runBlocking<Unit> {
        val admitReady = CompletableDeferred<Unit>()
        val application = ApplicationStartup(observerScope, bootstrap = { coordinator }, initializeSettings = { hooks -> SettingsStore.init(context, hooks) },
            awaitAppliedSettings = { SettingsStore.awaitLoaded(); admitReady.await() })
        application.start()
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready } }
        assertTrue(application.state.value is LibraryStartupState.Loading)
        runtime.failInitialization(IOException("Native failure before global admission"))
        withTimeout(5000) { application.state.first { it is LibraryStartupState.Failed } }
        assertTrue(runCatching { application.awaitReady() }.exceptionOrNull() is IOException)
        admitReady.complete(Unit)
        application.retry()
        withTimeout(5000) { application.awaitReady() }
        assertEquals(listOf(history), published.last().history)
    }

    @Test fun leanbackSignalBeforeActorInitializationPersistsOnlyAfterRawCapture() = runBlocking<Unit> {
        val observed = ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(SettingsStore::class.java, "_leanbackLauncherSeen")
        val previous = observed.value
        val previousPending = ReflectionHelpers.getStaticField<Boolean>(SettingsStore::class.java, "pendingLeanbackLaunch")
        val previousTv = com.anilili.data.AppGraph.isTv
        try {
            observed.value = false
            ReflectionHelpers.setStaticField(SettingsStore::class.java, "pendingLeanbackLaunch", false)
            val restart = ProfileRestartActivity.launchIntent(context, leanbackSeen = true)
            assertTrue(android.content.Intent.CATEGORY_LEANBACK_LAUNCHER in restart.categories)
            SettingsStore.recordLeanbackLaunch()
            assertTrue(observed.value); assertTrue(published.isEmpty())
            SettingsStore.init(context, coordinator.settingsHooks)
            withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready }; SettingsStore.awaitLoaded() }
            assertFalse("leanback_launcher_seen" in SettingsStore.backupSettings())
            val actor = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
            assertEquals(true, actor.data.first()[booleanPreferencesKey("leanback_launcher_seen")])
            assertTrue(observed.value)
            assertEquals(listOf(history), published.last().history)
        } finally {
            observed.value = previous
            ReflectionHelpers.setStaticField(SettingsStore::class.java, "pendingLeanbackLaunch", previousPending)
            com.anilili.data.AppGraph.refreshIsTv(previousTv)
        }
    }

    @Test fun laterNativeReadinessFailureOffersRetryWithoutReplayingLegacyMediaOrCreatingAnotherSettingsActor() = runBlocking<Unit> {
        SettingsStore.init(context, coordinator.settingsHooks)
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready } }
        val actor = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        assertTrue(prefs.edit().putString("history", "obsolete recovery input is now unreadable").commit())
        runtime.failInitialization(IOException("Native observer failed"))
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Failed } }
        coordinator.retry()
        withTimeout(5000) { coordinator.state.first { it is LibraryStartupState.Ready } }
        assertSame(actor, ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store"))
        assertEquals(listOf(history), published.last().history)
        assertTrue(runtime.readiness.value is LegacyLibraryReadiness.Ready)
    }
}
