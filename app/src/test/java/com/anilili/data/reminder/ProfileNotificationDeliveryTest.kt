package com.anilili.data.reminder

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import androidx.core.app.NotificationCompat
import com.anilili.data.model.AppNotification
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.StaleAccountScopeException
import com.anilili.ui.nav.Routes
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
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
class ProfileNotificationManagerShadow : ShadowNotificationManager() {
    companion object { var rejectNext = false }
    @Implementation protected override fun notify(tag: String?, id: Int, notification: Notification) {
        if (rejectNext) { rejectNext = false; throw IllegalStateException("Fixture native posting failure") }
        super.notify(tag, id, notification)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 25, 35], manifest = Config.NONE, application = Application::class, shadows = [ProfileNotificationManagerShadow::class])
class ProfileNotificationDeliveryTest {
    private val context get() = RuntimeEnvironment.getApplication<Application>()
    private val manager get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val profile get() = Profiles.storageProfileId
    @Before fun open() {
        ReflectionHelpers.setField(Profiles, "prefs", null)
        assertTrue(context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit()); Profiles.init(context)
        assertEquals("default", profile)
        ProfileNotificationManagerShadow.rejectNext = false; manager.cancelAll()
        if (Build.VERSION.SDK_INT >= 33) shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 26) for (channel in listOf(AniListNotificationPushManager.CHANNEL_ID, AutomaticReleaseManager.CHANNEL_ID, ReminderManager.CHANNEL_ID, "foreground"))
            manager.createNotificationChannel(NotificationChannel(channel, channel, NotificationManager.IMPORTANCE_DEFAULT))
        EpisodeAlertLedger.deleteProfile(context, profile); EpisodeAlertLedger.deleteProfile(context, "another")
        assertTrue(context.getSharedPreferences("anilili_anilist_notifications", 0).edit().clear().commit())
        AniListNotificationPushManager.init(context)
    }
    @After fun close() {
        ProfileNotificationManagerShadow.rejectNext = false
        EpisodeAlertLedger.deleteProfile(context, profile); EpisodeAlertLedger.deleteProfile(context, "another")
        manager.cancelAll(); ReflectionHelpers.setField(Profiles, "prefs", null)
    }
    private fun notification(group: String, text: String) = NotificationCompat.Builder(context, group)
        .setSmallIcon(android.R.drawable.ic_dialog_info).setGroup(group).setContentText(text).setOnlyAlertOnce(true).build()
    private fun item(id: Int) = AppNotification(id, AppNotification.Kind.SOCIAL, 1L, "Fixture $id", null, null, null, null, null, null, true)

    @Test fun accountDismissalOnEverySupportedApiLeavesForegroundServicesAndLocalReleaseAlertsAlone() = runBlocking<Unit> {
        val foreground = notification("foreground", "Playback").apply { flags = flags or Notification.FLAG_FOREGROUND_SERVICE }
        manager.notify(701, foreground)
        EpisodeAlertLedger.postAccount(context, profile, 701, notification(AniListNotificationPushManager.CHANNEL_ID, "Account"))
        EpisodeAlertLedger.postEpisode(context, profile, 42, 2, "fixture", true, notification(AutomaticReleaseManager.CHANNEL_ID, "Out"))
        AniListNotificationPushManager.dismissAll(context)
        assertNotNull(shadowOf(manager).getNotification(701))
        assertNull(shadowOf(manager).getNotification(EpisodeAlertLedger.tag(profile, "account"), 701))
        assertNotNull(shadowOf(manager).getNotification(EpisodeAlertLedger.tag(profile, "episode:42:2"), EpisodeAlertLedger.notificationId(42, 2)))
        EpisodeAlertLedger.dismiss(context, "another")
        assertEquals(2, shadowOf(manager).size())
        EpisodeAlertLedger.dismiss(context, profile)
        assertEquals(1, shadowOf(manager).size()); assertNotNull(shadowOf(manager).getNotification(701))
    }

    @Test fun equalIntegerIdsDoNotCollideAndLateUpcomingCannotReplaceAnAnnouncedEpisode() {
        assertEquals(EpisodeAlertLedger.notificationId(1, 32), EpisodeAlertLedger.notificationId(2, 1))
        assertTrue(EpisodeAlertLedger.postEpisode(context, profile, 1, 32, "fixture", true, notification(AutomaticReleaseManager.CHANNEL_ID, "Out")))
        assertTrue(EpisodeAlertLedger.postEpisode(context, profile, 2, 1, "fixture", true, notification(AutomaticReleaseManager.CHANNEL_ID, "Other")))
        assertFalse(EpisodeAlertLedger.postEpisode(context, profile, 1, 32, "reminder", false, notification(ReminderManager.CHANNEL_ID, "Soon")))
        assertEquals(2, shadowOf(manager).size())
        val posted = requireNotNull(shadowOf(manager).getNotification(EpisodeAlertLedger.tag(profile, "episode:1:32"), EpisodeAlertLedger.notificationId(1, 32)))
        assertEquals("Out", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(posted.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun originalGlobalClaimsStayUnassignedAndTheSameEpisodeCanBelongToTwoProfiles() {
        val legacy = context.getSharedPreferences("anilili_episode_alerts", 0)
        val old = "42:2=${System.currentTimeMillis() / 1000}"
        assertTrue(legacy.edit().putString("announced", old).commit())
        assertTrue(EpisodeAlertLedger.claim(context, profile, 42, 2, "fixture"))
        assertTrue(EpisodeAlertLedger.claim(context, "another", 42, 2, "fixture"))
        assertFalse(EpisodeAlertLedger.claim(context, profile, 42, 2, "fixture"))
        EpisodeAlertLedger.deleteProfile(context, "another")
        assertFalse(EpisodeAlertLedger.claim(context, profile, 42, 2, "fixture"))
        assertTrue(EpisodeAlertLedger.claim(context, "another", 42, 2, "fixture"))
        assertEquals(old, legacy.getString("announced", null))
    }

    @Test fun aFailedOwnershipCommitCannotPostOrConsumeTheEpisodeAndNativeFailureCanRetry() {
        var failCommit = true
        val wrapped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val actual = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by actual {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = actual.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putString(key: String, value: String?): SharedPreferences.Editor { editor.putString(key, value); return this }
                            override fun commit(): Boolean {
                                if (failCommit) { failCommit = false; editor.apply(); return false }
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }
        val alert = notification(AutomaticReleaseManager.CHANNEL_ID, "Out")
        try { EpisodeAlertLedger.postEpisode(wrapped, profile, 42, 2, "fixture", true, alert); fail("Undurable receipt posted") } catch (_: IOException) {}
        assertEquals(0, shadowOf(manager).size())
        ProfileNotificationManagerShadow.rejectNext = true
        try { EpisodeAlertLedger.postEpisode(context, profile, 42, 2, "fixture", true, alert); fail("Native failure acknowledged") } catch (_: IllegalStateException) {}
        assertEquals(0, shadowOf(manager).size())
        assertTrue(EpisodeAlertLedger.postEpisode(context, profile, 42, 2, "fixture", true, alert))
        assertFalse(EpisodeAlertLedger.postEpisode(context, profile, 42, 2, "fixture", true, alert))
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun boundedFeedDeliveryLeavesTheNextSliceUnsettledAndItsIntentRetainsTheProfile() = runBlocking<Unit> {
        val items = (1..12).map(::item)
        assertTrue(context.getSharedPreferences("anilili_anilist_notifications", 0).edit().putString("delivered_ids", "[1,2,3,4,5,6,7,8,9,10,11,12]").commit())
        AniListNotificationPushManager.notifyUnread(context, items, profile, "a".repeat(64)) { }
        val tag = EpisodeAlertLedger.tag(profile, "account")
        assertNotNull(shadowOf(manager).getNotification(tag, 8)); assertNull(shadowOf(manager).getNotification(tag, 9))
        AniListNotificationPushManager.notifyUnread(context, items, profile, "a".repeat(64)) { }
        val ninth = requireNotNull(shadowOf(manager).getNotification(tag, 9))
        assertNotNull(shadowOf(manager).getNotification(tag, 12))
        val intent = shadowOf(requireNotNull(ninth.contentIntent)).savedIntent
        assertEquals(profile, intent.getStringExtra(Routes.EXTRA_PROFILE))
        assertNull(Routes.routeForProfile(intent.getStringExtra(Routes.EXTRA_ROUTE), intent.getStringExtra(Routes.EXTRA_PROFILE), "another"))
        val count = shadowOf(manager).size()
        AniListNotificationPushManager.notifyUnread(context, items, profile, "a".repeat(64)) { }
        assertEquals(count, shadowOf(manager).size())
    }

    @Test fun changedAuthorityAtTheFinalPostBoundaryDoesNotSettleTheFetchedFeed() = runBlocking<Unit> {
        var checks = 0
        try {
            AniListNotificationPushManager.notifyUnread(context, listOf(item(71)), profile, "a".repeat(64)) {
                if (++checks == 2) throw StaleAccountScopeException()
            }
            fail("Changed authority posted")
        } catch (_: StaleAccountScopeException) {}
        assertEquals(0, shadowOf(manager).size())
        AniListNotificationPushManager.notifyUnread(context, listOf(item(71)), profile, "a".repeat(64)) { }
        assertNotNull(shadowOf(manager).getNotification(EpisodeAlertLedger.tag(profile, "account"), 71))
    }

    @Test fun aFeedFetchedBeforeExplicitDismissalCannotRecreateTheShadeAfterThatDismissal() = runBlocking<Unit> {
        val old = AniListNotificationPushManager.captureDeliveryEpoch(context, profile)
        AniListNotificationPushManager.dismissAll(context)
        assertTrue(AniListNotificationPushManager.captureDeliveryEpoch(context, profile) > old)
        try {
            AniListNotificationPushManager.notifyUnread(context, listOf(item(72)), profile, "a".repeat(64), old) { }
            fail("Dismissed in-flight feed posted")
        } catch (_: StaleAccountScopeException) {}
        assertEquals(0, shadowOf(manager).size())
        AniListNotificationPushManager.notifyUnread(context, listOf(item(72)), profile, "a".repeat(64)) { }
        assertNotNull(shadowOf(manager).getNotification(EpisodeAlertLedger.tag(profile, "account"), 72))
    }
}
