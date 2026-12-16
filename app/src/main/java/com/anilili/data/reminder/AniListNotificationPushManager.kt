package com.anilili.data.reminder

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.anilili.MainActivity
import com.anilili.R
import com.anilili.data.model.AppNotification
import com.anilili.data.profiles.Profiles
import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.storage.StaleAccountScopeException
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.nav.Routes
import java.util.Locale
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Bridges AniList's in-app notification feed to Android notifications. AniList exposes unread
 * state as a count instead of per-item flags, so delivered IDs are stored locally to avoid
 * re-pushing the same unread items during every periodic sync.
 */
object AniListNotificationPushManager {
    const val CHANNEL_ID = "anilist_account_notifications"
    private const val PREFS = "anilili_anilist_notifications"
    private const val KEY_DELIVERED_IDS = "delivered_ids"
    private const val MAX_DELIVERED_IDS = 400
    private const val MAX_PUSHES_PER_SYNC = 8

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
        createChannel(appContext)
    }

    internal suspend fun notifyUnread(context: Context, items: List<AppNotification>, profile: String, loginKey: String,
        deliveryEpoch: Long = captureDeliveryEpoch(context, profile), verify: suspend () -> Unit) {
        val app = if (::appContext.isInitialized) appContext else context.applicationContext.also {
            appContext = it
            createChannel(it)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val key = deliveredKey(profile, loginKey)
        suspend fun validate() {
            if (captureDeliveryEpoch(app, profile) != deliveryEpoch) throw StaleAccountScopeException()
            verify()
            if (captureDeliveryEpoch(app, profile) != deliveryEpoch) throw StaleAccountScopeException()
        }
        val delivered = Profiles.withActiveProfile(profile) { validate(); readDelivered(app, key) }
        val deliveredSet = delivered.toHashSet()
        val freshUnread = items.filter { it.unread && it.id !in deliveredSet }.distinctBy { it.id }
        if (freshUnread.isEmpty()) return

        val selected = freshUnread.take(MAX_PUSHES_PER_SYNC)
        var posted = false
        selected
            .asReversed()
            .forEach { item ->
                posted = notify(app, item, profile, ::validate) || posted
                Profiles.withActiveProfile(profile) {
                    validate()
                    writeDelivered(app, key, (listOf(item.id) + readDelivered(app, key)).distinct().take(MAX_DELIVERED_IDS))
                }
            }
        if (posted) Profiles.withActiveProfile(profile) { validate(); postGroupSummary(app, profile) }
    }

    internal fun captureDeliveryEpoch(context: Context, profile: String): Long =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong("delivery_epoch:${trackerSessionKey(profile)}", 0L)

    private fun advanceDeliveryEpoch(context: Context, profile: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "delivery_epoch:${trackerSessionKey(profile)}"
        val previous = prefs.getLong(key, 0L)
        check(previous < Long.MAX_VALUE)
        if (!prefs.edit().putLong(key, previous + 1).commit()) {
            prefs.edit().putLong(key, previous).commit()
            throw java.io.IOException("Notification dismissal could not be saved")
        }
    }

    private fun deliveredPrefix(profile: String) = "$KEY_DELIVERED_IDS:${trackerSessionKey(profile)}:"
    private fun deliveredKey(profile: String, loginKey: String) = deliveredPrefix(profile) + trackerSessionKey(loginKey)

    fun clearDelivered(context: Context, profile: String = Profiles.storageProfileId) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = deliveredPrefix(profile)
        val previous = prefs.all.filterKeys { it.startsWith(prefix) }
        if (!prefs.edit().apply { previous.keys.forEach { remove(it) } }.commit()) {
            prefs.edit().apply { previous.forEach { (key, value) -> putString(key, value as? String) } }.commit()
            throw java.io.IOException("Notification history could not be saved")
        }
    }

    /**
     * Removes this channel's notifications from the system tray. Called when the in-app
     * Notifications page opens (the user is looking at the same items) and on "mark all read",
     * so the shade never shows entries the app already considers handled.
     */
    suspend fun dismissAll(context: Context) {
        val profile = Profiles.storageProfileId
        withContext(Dispatchers.IO) {
            try { Profiles.withActiveProfile(profile) {
                advanceDeliveryEpoch(context, profile)
                EpisodeAlertLedger.dismiss(context, profile, CHANNEL_ID)
            } } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Account notification dismissal did not finish", error) }
        }
    }

    private suspend fun notify(context: Context, item: AppNotification, profile: String, verify: suspend () -> Unit): Boolean {
        // An airing item is the same episode the local alarm may already have announced, so it
        // posts under the shared per-episode key and stays silent if it lost the race.
        val episodeKey = item.mediaId?.takeIf { it > 0 && item.kind == AppNotification.Kind.AIRING }
            ?.let { mediaId -> item.episode?.takeIf { it > 0 }?.let { mediaId to it } }
        val poster = notificationPoster(context, item.image)
        return Profiles.withActiveProfile(profile) {
        verify()
        val route = item.mediaId?.takeIf { it > 0 }?.let(Routes::detail) ?: Routes.NOTIFICATIONS
        val open = PendingIntent.getActivity(
            context,
            item.id,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(Routes.EXTRA_ROUTE, route)
                putExtra(Routes.EXTRA_PROFILE, profile)
                data = android.net.Uri.parse("anilife-notification://${trackerSessionKey(profile)}/${item.id}")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = itemText(item)
        val actionLabel = if (item.mediaId != null) "View anime" else "Open notifications"
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(poster)
            // The anime leads and the event is the subtitle, so a shade full of these reads as a
            // list of shows rather than a list of identical "New episode" headlines.
            .setContentTitle(item.title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .addAction(R.drawable.ic_notification, actionLabel, open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setGroup(CHANNEL_ID)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        if (episodeKey != null) {
            EpisodeAlertLedger.postEpisode(context, profile, episodeKey.first, episodeKey.second, "anilist_feed", true, notification)
        } else {
            EpisodeAlertLedger.postAccount(context, profile, item.id, notification)
            true
        }
        }
    }

    /** Without a summary, Android never collapses the group — each push stays a separate row. */
    private fun postGroupSummary(context: Context, profile: String) {
        val open = PendingIntent.getActivity(
            context,
            SUMMARY_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(Routes.EXTRA_ROUTE, Routes.NOTIFICATIONS)
                putExtra(Routes.EXTRA_PROFILE, profile)
                data = android.net.Uri.parse("anilife-notification://${trackerSessionKey(profile)}/summary")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val summary = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentIntent(open)
            .setGroup(CHANNEL_ID)
            .setGroupSummary(true)
            .setOnlyAlertOnce(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .build()
        EpisodeAlertLedger.postSummary(context, profile, "account", SUMMARY_ID, summary)
    }

    private const val SUMMARY_ID = -1001

    /** The title already carries the anime, so the body only has to say what happened to it. */
    private fun itemText(item: AppNotification): String = when {
        item.kind == AppNotification.Kind.AIRING ->
            item.episode?.let { "Episode $it is out" } ?: "A new episode is out"
        item.detail != null -> item.detail
        item.badge != null -> item.badge.lowercase(Locale.US)
            .replaceFirstChar { it.titlecase(Locale.US) }
        else -> "Tap to open"
    }

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager(context).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Episodes & updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "New episodes and updates for the anime you track"
                },
            )
        }
    }

    private fun notificationManager(context: Context): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun readDelivered(context: Context, key: String): List<Int> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null)
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(Int.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun writeDelivered(context: Context, key: String, ids: List<Int>) {
        val raw = json.encodeToString(ListSerializer(Int.serializer()), ids)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString(key, null)
        if (!prefs.edit().putString(key, raw).commit()) {
            prefs.edit().apply { if (previous == null) remove(key) else putString(key, previous) }.commit()
            throw java.io.IOException("Notification history could not be saved")
        }
    }
}
