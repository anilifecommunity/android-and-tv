package com.anilili.data.backup

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.library.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.DefaultQuality
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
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
class BackupRuntimeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private val client = OkHttpClient()
    private var failReadback = false
    private val profile get() = Profiles.storageProfileId
    private suspend fun stopSettings() {
        val scope = ReflectionHelpers.getStaticField<CoroutineScope>(SettingsStore::class.java, "scope")
        withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.cancelAndJoin() } }
        ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(SettingsStore::class.java, "loaded").value = false
    }
    @Before fun open() = runBlocking<Unit> {
        stopSettings()
        ReflectionHelpers.setField(Profiles, "prefs", null)
        Profiles.init(context); Profiles.createFirst("Viewer", null, 0)
        AuthManager.init(context); MalAuthManager.init(context, client)
        com.anilili.data.privacy.IncognitoMode.init(context)
        assertTrue(com.anilili.data.privacy.IncognitoMode.set(false))
        context.getDatabasePath("backup-runtime.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "backup-runtime.db")
        runtime = LegacyLibraryRuntime(database, { profile }, LibraryStore::acceptCommitted, {
            if (failReadback) throw IOException("Simulated media readback failure")
            legacyLibraryState()
        })
        LibraryStore.init(context, runtime)
        runtime.initialize(LegacyMediaSnapshot(emptyMap()))
        SearchHistoryStore.init(context); SearchHistoryStore.clear()
        SettingsStore.init(context)
        withTimeout(5000) { SettingsStore.awaitLoaded() }
    }
    @After fun close() = runBlocking<Unit> {
        stopSettings(); LibraryStore.init(context)
        database.close(); context.deleteDatabase("backup-runtime.db")
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
        // These singleton owners can outlive a Robolectric Application sandbox. Do not leave
        // our explicitly-created first profile installed for the next adoption/upgrade fixture.
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit())
        ReflectionHelpers.setField(Profiles, "prefs", null)
        Profiles.init(context)
        ReflectionHelpers.setField(Profiles, "prefs", null)
    }
    private fun document() = BackupDocument(version = 1,
        settings = buildJsonObject { put("default_quality", "1080"); put("autoplay", false) },
        watchlist = listOf(WatchlistEntry(42, "Saved", null, addedAt = 5)),
        history = listOf(HistoryEntry(42, "Playing", null, 2.5, provider = "auto", category = "sub", positionMs = 25,
            durationMs = 100, updatedAt = 10, watchedEpisodes = setOf(1.0), unwatchedEpisodes = setOf(2.0))),
        customLists = listOf(CustomList("Favourites", listOf(WatchlistEntry(42, "Saved", null)), 1)),
        searchHistory = listOf("saved query"))

    @Test fun bothSealedProvidersRestoreIndependentlyWithoutBorrowingAnOldLoginOrUploadingGuestProgress() = runBlocking<Unit> {
        val aniStore = com.anilili.data.auth.SecureTokenStore(context)
        val malStore = com.anilili.data.auth.SecureTokenStore(context, com.anilili.data.auth.SecureTokenStore.KEY_MAL_TOKENS)
        val originalAni = aniStore.load(); val originalMal = malStore.load()
        try {
            for (accepted in listOf(false, true)) {
                var exchanges = 0
                val mock = OkHttpClient.Builder().addInterceptor { chain ->
                    exchanges++
                    val form = chain.request().body as okhttp3.FormBody
                    val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
                    assertEquals("https://localhost/", fields["redirect_uri"])
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (accepted) 200 else 400)
                        .message("Fixture provider response").body((if (accepted)
                            """{"access_token":"fixture-restored-mal","refresh_token":"fixture-restored-refresh","expires_in":3600}"""
                            else """{"error":"invalid_grant"}""").toResponseBody()).build()
                }.build()
                try {
                    runtime.changeTracker(requeueDeviceLists = false) {
                        aniStore.save("fixture-prior-provider"); malStore.clear()
                        AuthManager.init(context); MalAuthManager.init(context, mock)
                    }
                    val source = document().copy(settings = buildJsonObject {
                        put("auto_sync_anilist", false); put("sync_saved_to_anilist", false)
                        put("anilist_completion_enabled", true); put("mal_completion_enabled", true)
                    })
                    val sealed = source.copy(credentials = BackupCrypto.seal("K7M4-9QXR", storageJson.encodeToString(
                        BackupCredentials.serializer(), BackupCredentials(aniListToken = "fixture-restored-anilist",
                            malCode = "fixture-one-use-code", malVerifier = "v".repeat(64))), source.credentialAssociatedData()))
                    val summary = withTimeout(15_000) { BackupManager.restore(sealed, "K7M4-9QXR") }
                    assertEquals("Provider exchange must run once", 1, exchanges)
                    assertEquals(summary.warnings.joinToString(), if (accepted) 2 else 1, summary.logins)
                    assertEquals("fixture-restored-anilist", AuthManager.current())
                    assertEquals(accepted, com.anilili.data.auth.AccountService.captureSession(com.anilili.data.auth.AccountService.MAL) != null)
                    assertTrue(SettingsStore.aniListCompletion.value); assertTrue(SettingsStore.malCompletion.value)
                    database.transaction(profile) {
                        assertTrue(animeLocalRoleRows("progress-event").isEmpty())
                        assertTrue(legacyLibraryState().pendingSavedSync.isEmpty())
                    }
                } finally { mock.connectionPool.evictAll(); mock.dispatcher.executorService.shutdownNow() }
            }
        } finally {
            runtime.changeTracker(requeueDeviceLists = false) {
                if (originalAni == null) aniStore.clear() else aniStore.save(originalAni)
                if (originalMal == null) malStore.clear() else malStore.save(originalMal)
                AuthManager.init(context); MalAuthManager.init(context, client)
            }
        }
    }

    @Test fun refusedBackupLoginKeepsLocalRestoreButNeverQueuesItToThePreviousAccount() = runBlocking<Unit> {
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        val previous = secure.load()
        var rejectedRequests = 0
        val refusing = OkHttpClient.Builder().addInterceptor { chain ->
            rejectedRequests++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Fixture code expired")
                .body("{\"error\":\"invalid_grant\"}".toResponseBody()).build()
        }.build()
        try {
            runtime.changeTracker { secure.save("fixture-previous-account"); AuthManager.init(context) }
            val original = requireNotNull(com.anilili.data.auth.AccountService.captureSession())
            MalAuthManager.init(context, refusing)
            val source = document().copy(settings = buildJsonObject { put("sync_saved_to_anilist", true) })
            val sealed = source.copy(credentials = BackupCrypto.seal("K7M4-9QXR", storageJson.encodeToString(
                BackupCredentials.serializer(), BackupCredentials(malCode = "fixture-spent-code", malVerifier = "v".repeat(64))), source.credentialAssociatedData()))
            val summary = withTimeout(15_000) { BackupManager.restore(sealed, "K7M4-9QXR") }
            assertEquals(1, rejectedRequests); assertEquals(0, summary.logins)
            assertEquals(original, com.anilili.data.auth.AccountService.captureSession())
            assertTrue(summary.warnings.any { it.contains("previous tracker account") })
            assertEquals(listOf(42), LibraryStore.watchlist.value.map { it.anilistId })
            database.transaction(profile) {
                assertTrue(legacyLibraryState().pendingSavedSync.isEmpty())
                assertTrue(legacyLibraryState().customListOps.isEmpty)
            }
        } finally {
            if (previous == null) secure.clear() else secure.save(previous)
            AuthManager.init(context); MalAuthManager.init(context, client)
            refusing.connectionPool.evictAll(); refusing.dispatcher.executorService.shutdown()
        }
    }

    @Test fun v1RestoresThroughOneNativeOwnerAndTheNextFileIsTypedV2() = runBlocking<Unit> {
        val originalPreferences = context.getSharedPreferences("miruro_library", 0).all.toMap()
        val summary = withTimeout(10_000) { BackupManager.restore(document()) }
        assertTrue(summary.warnings.toString(), summary.warnings.isEmpty())
        assertTrue(summary.libraryChanges > 0)
        assertEquals(DefaultQuality.P1080, SettingsStore.defaultQuality.value)
        assertFalse(SettingsStore.autoplay.value)
        assertEquals(listOf(42), LibraryStore.watchlist.value.map { it.anilistId })
        assertEquals(25L, LibraryStore.history.value.single().positionMs)
        assertEquals(setOf(2.0), LibraryStore.history.value.single().unwatchedEpisodes)
        assertEquals("Favourites", CustomListStore.lists.value.single().name)
        assertEquals(listOf("saved query"), SearchHistoryStore.history.value)
        assertEquals(originalPreferences, context.getSharedPreferences("miruro_library", 0).all)
        val next = BackupManager.create()
        assertEquals(2, next.version); assertNotNull(next.media)
        assertTrue(next.watchlist.isEmpty()); assertTrue(next.history.isEmpty()); assertTrue(next.customLists.isEmpty())
        assertFalse("settings_write_barrier" in next.settings)
        assertEquals(next, AppBackup.decode(AppBackup.encode(next)))
    }

    @Test fun currentSettingsAndLibraryFiltersRoundTripWithoutExportingTheirStaleMigrationCopies() = runBlocking<Unit> {
        database.transaction(profile) {
            put(LocalEntity(LocalCollection.PORTABLE_SETTING, buildJsonObject { put("key", "defaultQuality"); put("value", "1080p") }))
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", "libraryViewNames"); put("value", "old names") }))
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", "hiddenLibraryListIds"); put("value", JsonArray(emptyList())) }))
        }
        val chosen = buildJsonObject {
            put("default_quality", "720")
            put("library_view_names", """{"watching":"My shows"}""")
            put("hidden_library_custom_list_keys", "watchlist,favourites")
        }
        SettingsStore.restoreSettings(chosen)
        val backup = BackupManager.create()
        chosen.forEach { (key, value) -> assertEquals(value, backup.settings[key]) }
        val media = requireNotNull(backup.media)
        assertTrue(media.rows.none { it.collection == LocalCollection.PORTABLE_SETTING.name })
        assertTrue(media.rows.none { it.collection == LocalCollection.LOCAL_SETTING.name &&
            it.value["key"]?.jsonPrimitive?.content in setOf("libraryViewNames", "hiddenLibraryListIds") })
        // Exporting does not mutate the original native projection or its recovery evidence.
        database.transaction(profile) { assertEquals(JsonPrimitive("1080p"), entity(LocalCollection.PORTABLE_SETTING, "defaultQuality")!!.value["value"]) }
        SettingsStore.restoreSettings(buildJsonObject { put("default_quality", "1080"); put("library_view_names", "different"); put("hidden_library_custom_list_keys", "") })
        val summary = BackupManager.restore(AppBackup.decode(AppBackup.encode(backup)))
        assertTrue(summary.warnings.toString(), summary.warnings.isEmpty())
        assertEquals(DefaultQuality.P720, SettingsStore.defaultQuality.value)
        chosen.forEach { (key, value) -> assertEquals(value, SettingsStore.backupSettings()[key]) }
    }

    @Test fun trackerCachesCannotTravelAsAnotherProfilesLocalTitleStatusOrScore() = runBlocking<Unit> {
        BackupManager.restore(document())
        database.transaction(profile) { replaceLegacyRemoteCache(accountScope(), listOf(RemoteListStatus(42, "CURRENT")), listOf(RemoteListScore(42, 9.0))) }
        val backup = BackupManager.create()
        val media = requireNotNull(backup.media)
        val anime = media.rows.single { it.collection == LocalCollection.LIBRARY.name }
        assertFalse("status" in anime.value); assertFalse("score" in anime.value)
        assertTrue(media.rows.none { it.value["role"]?.jsonPrimitive?.content in setOf("remote-status", "remote-score") })
        // Older v2 files also cannot smuggle a cached account status into a title merge.
        val historical = media.copy(rows = media.rows.map { if (it === anime) it.copy(value = JsonObject(it.value +
            mapOf("status" to JsonPrimitive("COMPLETED"), "score" to JsonPrimitive(10.0)))) else it })
        val prepared = historical.prepare()
        val restoredAnime = prepared.rows.single { it.collection == LocalCollection.LIBRARY }
        assertFalse("status" in restoredAnime.value); assertFalse("score" in restoredAnime.value)
        database.transaction(profile) { assertEquals(JsonPrimitive("CURRENT"), entity(LocalCollection.LIBRARY, "ANIME:al-42")!!.value["status"]) }
    }

    @Test fun completePreflightAndWrongPassphraseLeaveEveryOwnerUntouched() = runBlocking<Unit> {
        val source = document()
        val settingsBefore = SettingsStore.backupSettings()
        val revision = database.changes.value
        val invalid = source.copy(watched = listOf(WatchedEntry(0, "Invalid title", null)))
        assertTrue(runCatching { BackupManager.restore(invalid) }.isFailure)
        val wrongSetting = source.copy(settings = buildJsonObject { put("autoplay", "false") })
        assertTrue(runCatching { BackupManager.restore(wrongSetting) }.isFailure)
        val sealed = source.copy(credentials = BackupCrypto.seal("K7M4-9QXR",
            """{"aniListToken":"test-token"}""", source.credentialAssociatedData()))
        assertTrue(runCatching { BackupManager.restore(sealed, "wrong-passphrase") }.isFailure)
        assertEquals(revision, database.changes.value)
        assertEquals(settingsBefore, SettingsStore.backupSettings())
        assertTrue(LibraryStore.history.value.isEmpty()); assertTrue(SearchHistoryStore.history.value.isEmpty())
        assertNull(AuthManager.current())
    }

    @Test fun failedMediaReadbackRollsBackBeforeSettingsSearchOrCredentialsAreApplied() = runBlocking<Unit> {
        val prepared = BackupManager.preview(document())
        val before = SettingsStore.backupSettings()
        val revision = database.changes.value
        failReadback = true
        assertTrue(runCatching { BackupManager.restore(prepared, null) }.isFailure)
        failReadback = false
        assertEquals(revision, database.changes.value)
        assertEquals(before, SettingsStore.backupSettings())
        assertTrue(SearchHistoryStore.history.value.isEmpty()); assertTrue(LibraryStore.watchlist.value.isEmpty())
        database.transaction(profile) { assertTrue(entities(LocalCollection.LIBRARY).isEmpty()); assertTrue(outbox().isEmpty()) }
    }

    @Test fun settingsFailureAfterMediaCommitIsReportedAsPartialAndDoesNotApplyLogins() = runBlocking<Unit> {
        val source = document()
        val sealed = source.copy(credentials = BackupCrypto.seal("K7M4-9QXR",
            """{"aniListToken":"test-token"}""", source.credentialAssociatedData()))
        val prepared = BackupManager.preview(sealed)
        val original = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", object : DataStore<Preferences> by original {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw IOException("Settings unavailable")
        })
        try {
            val summary = BackupManager.restore(prepared, "K7M4-9QXR")
            assertTrue(summary.libraryChanges > 0); assertEquals(0, summary.settings); assertEquals(0, summary.logins)
            assertTrue(summary.warnings.any { it.contains("settings could not") })
            assertTrue(summary.warnings.any { it.contains("logins were not applied") })
            assertEquals(listOf(42), LibraryStore.watchlist.value.map { it.anilistId }); assertNull(AuthManager.current())
        } finally { ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", original) }
    }
}
