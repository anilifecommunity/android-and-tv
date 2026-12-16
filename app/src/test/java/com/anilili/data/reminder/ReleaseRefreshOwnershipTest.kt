package com.anilili.data.reminder

import android.app.Application
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.library.*
import com.anilili.data.model.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReleaseRefreshOwnershipTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val active get() = ReflectionHelpers.getStaticField<MutableStateFlow<String?>>(Profiles::class.java, "_activeId")
    private val enabled get() = ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(SettingsStore::class.java, "_releaseNotifications")
    private lateinit var database: MediaDatabase
    private lateinit var runtime: LegacyLibraryRuntime
    private val client = OkHttpClient()
    private var previousEnabled = true
    private var successful = 0
    private val media get() = Media(42, title = MediaTitle(english = "Original saved title"),
        nextAiringEpisode = NextAiringEpisode(2, System.currentTimeMillis() / 1000 + 3600))
    private val alarms get() = context.getSharedPreferences("anilili_release_alerts", 0).getString("alarms", "[]")!!
    private val freshness get() = context.getSharedPreferences("automatic-release-sync-state", 0)

    @Before fun open() = runBlocking<Unit> {
        ReflectionHelpers.setField(Profiles, "prefs", null)
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit()); Profiles.init(context)
        previousEnabled = enabled.value; enabled.value = true
        AuthManager.init(context); MalAuthManager.init(context, client)
        context.getDatabasePath("release-refresh-owned.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "release-refresh-owned.db")
        runtime = LegacyLibraryRuntime(database, { Profiles.storageProfileId }, LibraryStore::acceptCommitted)
        LibraryStore.init(context, runtime)
        runtime.initialize(LegacyMediaSnapshot(mapOf("watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Original", null))))))
        assertTrue(context.getSharedPreferences("anilili_release_alerts", 0).edit().clear().commit())
        assertTrue(freshness.edit().clear().putLong("last-success-utc-ms", 123).commit())
        AutomaticReleaseManager.init(context)
    }

    @After fun close() {
        active.value = null; AutomaticReleaseManager.cancelAll(); enabled.value = previousEnabled
        LibraryStore.init(context); database.close(); context.deleteDatabase("release-refresh-owned.db")
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
        ReflectionHelpers.setField(Profiles, "prefs", null)
    }

    private fun mark() {
        successful++
        ReleaseSyncScheduler.markSuccessful(context, 456, "default")
    }

    private fun assertUnpublished() {
        assertEquals(0, successful)
        assertTrue(Json.parseToJsonElement(alarms).jsonArray.isEmpty())
        assertFalse(freshness.contains(ReleaseSyncScheduler.successKey("default")))
        assertFalse(freshness.contains(ReleaseSyncScheduler.successKey("another")))
        assertEquals(123L, freshness.getLong("last-success-utc-ms", 0))
    }

    @Test fun actualAlarmPublicationAndFreshnessBelongOnlyToTheOriginalProfile() = runBlocking<Unit> {
        reconcileOwnedReleaseAlerts(runtime.capture(), listOf(42), { listOf(media) }, ::mark)
        val stored = Json.parseToJsonElement(alarms).jsonArray.single().jsonObject
        assertEquals("default", stored.getValue("profileId").jsonPrimitive.content)
        assertEquals(42, stored.getValue("mediaId").jsonPrimitive.int)
        assertEquals(1, successful)
        assertEquals(456L, freshness.getLong(ReleaseSyncScheduler.successKey("default"), 0))
        assertFalse(freshness.contains(ReleaseSyncScheduler.successKey("another")))
        assertEquals(123L, freshness.getLong("last-success-utc-ms", 0))
    }

    private suspend fun staleDuringFetch(change: suspend () -> Unit) = coroutineScope {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val task = async { runCatching {
            reconcileOwnedReleaseAlerts(runtime.capture(), listOf(42), {
                entered.complete(Unit); release.await(); listOf(media)
            }, ::mark)
        } }
        withTimeout(5000) { entered.await() }
        change(); release.complete(Unit)
        assertTrue(withTimeout(5000) { task.await() }.isFailure)
        assertUnpublished()
    }

    @Test fun delayedMetadataCannotCreateAlarmsForAReplacementProfile() = runBlocking<Unit> {
        staleDuringFetch { active.value = "another" }
    }

    @Test fun delayedMetadataCannotRecreateAnUnsavedTitlesAlarm() = runBlocking<Unit> {
        staleDuringFetch { runtime.mutate { account -> changeLegacySaves(account, emptyList(), setOf(42), false) } }
    }

    @Test fun aRetiredNativeOwnerCannotPublishOrMarkTheNewGenerationFresh() = runBlocking<Unit> {
        staleDuringFetch { runtime.changeTracker(requeueDeviceLists = false) { } }
    }

    @Test fun disablingAlertsDuringTheReadPreventsItsFinalEffects() = runBlocking<Unit> {
        staleDuringFetch { enabled.value = false }
    }

    @Test fun failedMetadataDoesNotReplaceAlarmsOrBecomeAFreshSuccessfulRead() = runBlocking<Unit> {
        val result = runCatching { reconcileOwnedReleaseAlerts(runtime.capture(), listOf(42), { throw IOException("Fixture unavailable") }, ::mark) }
        assertTrue(result.exceptionOrNull() is IOException); assertUnpublished()
    }

    @Test fun cancellingTheReadDoesNotPublishOrConsumeTheCancellation() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val task = launch { reconcileOwnedReleaseAlerts(runtime.capture(), listOf(42), {
            entered.complete(Unit); awaitCancellation()
        }, ::mark) }
        withTimeout(5000) { entered.await() }
        task.cancelAndJoin(); assertTrue(task.isCancelled); assertUnpublished()
    }

    @Test fun finalAlarmEffectsReleaseNetworkAdmissionBeforeWaitingForTheProfilesRestoreGate() = runBlocking<Unit> {
        val secure = com.anilili.data.auth.SecureTokenStore(context)
        val previous = secure.load()
        try {
            runtime.changeTracker { secure.save("fixture-release-admission"); AuthManager.init(context) }
            val ticket = runtime.capture()
            assertNotNull(ticket.tracker)
            val fetched = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val profileHeld = CompletableDeferred<Unit>()
            val refresh = async {
                reconcileOwnedReleaseAlerts(ticket, listOf(42), {
                    fetched.complete(Unit); release.await(); listOf(media)
                }, ::mark)
            }
            withTimeout(5000) { fetched.await() }
            val restoreAdmission = async {
                Profiles.withActiveProfile(ticket.profile) {
                    profileHeld.complete(Unit)
                    LibraryStore.accountRequest(ticket) { }
                }
            }
            withTimeout(5000) { profileHeld.await() }
            release.complete(Unit)
            withTimeout(5000) { restoreAdmission.await(); refresh.await() }
            assertEquals(1, successful)
        } finally {
            if (previous == null) secure.clear() else secure.save(previous)
            AuthManager.init(context)
        }
    }
}
