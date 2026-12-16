package com.anilili.data.announce

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.util.ReflectionHelpers

@Implements(NotificationManager::class)
class AnnouncementNotificationManagerShadow : ShadowNotificationManager() {
    companion object { var rejectNext = false }
    @Implementation protected override fun notify(id: Int, notification: Notification) {
        if (rejectNext) { rejectNext = false; throw IllegalStateException("Fixture native posting failure") }
        super.notify(id, notification)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 25, 35], manifest = Config.NONE, application = Application::class,
    shadows = [AnnouncementNotificationManagerShadow::class])
class AnnouncementDeliveryOwnershipTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val prefs get() = context.getSharedPreferences("anilili_announcements", 0)
    private val active get() = ReflectionHelpers.getStaticField<MutableStateFlow<String?>>(Profiles::class.java, "_activeId")
    private val enabled get() = ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(SettingsStore::class.java, "_announcements")
    private var wasEnabled = true
    private val message = Announcement("fixture-broadcast", "Project status", "Synthetic signed-source result")

    @Before fun open() {
        ReflectionHelpers.setField(Profiles, "prefs", null)
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit()); Profiles.init(context)
        wasEnabled = enabled.value; enabled.value = true
        AnnouncementNotificationManagerShadow.rejectNext = false; manager.cancelAll()
        if (Build.VERSION.SDK_INT >= 33) shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(prefs.edit().clear().commit()); AnnouncementManager.init(context)
    }

    @After fun close() {
        enabled.value = wasEnabled; active.value = null
        AnnouncementNotificationManagerShadow.rejectNext = false; manager.cancelAll()
        ReflectionHelpers.setField(Profiles, "prefs", null)
    }

    private fun assertUnpublished() {
        assertEquals(0, shadowOf(manager).size())
        assertFalse(prefs.contains("seen_ids")); assertFalse(prefs.contains("live_announcement"))
        assertFalse(prefs.contains("last_check_ms"))
    }

    @Test fun successfulDeliveryKeepsTheExistingGlobalDedupLedger() = runBlocking<Unit> {
        assertTrue(AnnouncementManager.check(context, true) { message })
        assertEquals(1, shadowOf(manager).size())
        assertEquals(setOf(message.id), prefs.getStringSet("seen_ids", emptySet()))
        assertTrue(prefs.contains("live_announcement")); assertTrue(prefs.contains("last_check_ms"))
        manager.cancelAll(); active.value = "another"
        assertTrue(AnnouncementManager.check(context, true) { message })
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun disablingDuringTheFetchDoesNotPostOrClaimTheMessage() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val task = async { AnnouncementManager.check(context, true) { entered.complete(Unit); release.await(); message } }
        withTimeout(5000) { entered.await() }; enabled.value = false; release.complete(Unit)
        assertTrue(withTimeout(5000) { task.await() }); assertUnpublished()
        enabled.value = true
        assertTrue(AnnouncementManager.check(context, true) { message })
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun aFetchFromThePreviousProfileRemainsUnclaimed() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val task = async { AnnouncementManager.check(context, true) { entered.complete(Unit); release.await(); message } }
        withTimeout(5000) { entered.await() }; active.value = "another"; release.complete(Unit)
        assertFalse(withTimeout(5000) { task.await() }); assertUnpublished()
        assertTrue(AnnouncementManager.check(context, true) { message })
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun cancellationReleasesAdmissionWithoutAdvancingFreshness() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val task = launch { AnnouncementManager.check(context, true) { entered.complete(Unit); awaitCancellation() } }
        withTimeout(5000) { entered.await() }; task.cancelAndJoin()
        assertTrue(task.isCancelled); assertUnpublished()
        assertTrue(AnnouncementManager.check(context, true) { message })
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun anExceptionalFetchIsRetryableWithoutBeingStoredAsNoAnnouncement() = runBlocking<Unit> {
        assertFalse(AnnouncementManager.check(context, true) { throw IOException("Fixture unavailable") })
        assertUnpublished()
    }

    @Test fun noPublishedAnnouncementIsStillAnOrdinaryThrottledSuccess() = runBlocking<Unit> {
        assertTrue(AnnouncementManager.check(context, true) { null })
        assertEquals(0, shadowOf(manager).size()); assertFalse(prefs.contains("seen_ids"))
        assertTrue(prefs.contains("last_check_ms"))
    }

    @Test fun nativePostFailureDoesNotConsumeTheSeenOrFreshnessReceipt() = runBlocking<Unit> {
        AnnouncementNotificationManagerShadow.rejectNext = true
        assertFalse(AnnouncementManager.check(context, true) { message })
        assertUnpublished()
        assertTrue(AnnouncementManager.check(context, false) { message })
        assertEquals(1, shadowOf(manager).size())
        assertEquals(setOf(message.id), prefs.getStringSet("seen_ids", emptySet()))
    }
}
