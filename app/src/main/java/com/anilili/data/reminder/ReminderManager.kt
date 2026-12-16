package com.anilili.data.reminder

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.anilili.MainActivity
import com.anilili.R
import com.anilili.data.model.AiringSchedule
import com.anilili.ui.nav.Routes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
private data class ScheduledReminder(
    val id: String,
    val mediaId: Int,
    val episode: Int,
    val title: String,
    val airingAt: Long,
    /** Default so reminders persisted before artwork existed still decode. */
    val cover: String? = null,
    val profileId: String? = null,
)

@SuppressLint("StaticFieldLeak") // Always assigned applicationContext; never an Activity or receiver context.
object ReminderManager {
    private const val PREFS = "anilili_reminders"
    private const val KEY_RECORDS = "scheduled_records"
    const val CHANNEL_ID = "airing_reminders"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var context: Context
    private var records: List<ScheduledReminder> = emptyList()
    private val _scheduled = MutableStateFlow<Set<String>>(emptySet())
    val scheduled = _scheduled.asStateFlow()

    @Synchronized fun init(appContext: Context) {
        context = appContext.applicationContext
        createChannel()
        val now = System.currentTimeMillis() / 1000L
        records = decodeRecords().filter { it.airingAt > now }
        records.forEach { record ->
            if (record.profileId == com.anilili.data.profiles.Profiles.storageProfileId) scheduleAlarm(record)
            else cancelAlarm(record)
        }
        persist(records)
    }

    fun id(item: AiringSchedule): String = "${item.media?.id}:${item.episode}:${item.airingAt}"
    fun isScheduled(item: AiringSchedule): Boolean = id(item) in _scheduled.value

    @Synchronized fun toggle(item: AiringSchedule) {
        if (isScheduled(item)) cancel(item) else schedule(item)
    }

    private fun schedule(item: AiringSchedule) {
        val media = item.media ?: return
        val record = ScheduledReminder(
            id = id(item),
            mediaId = media.id,
            episode = item.episode,
            title = media.title.preferred,
            airingAt = item.airingAt,
            cover = media.coverImage.best,
            profileId = com.anilili.data.profiles.Profiles.storageProfileId,
        )
        scheduleAlarm(record)
        update(listOf(record) + records.filterNot { it.id == record.id && it.profileId == record.profileId })
    }

    private fun cancel(item: AiringSchedule) {
        val record = records.firstOrNull { it.id == id(item) && it.profileId == com.anilili.data.profiles.Profiles.storageProfileId } ?: return
        cancelAlarm(record)
        update(records.filterNot { it.id == record.id && it.profileId == record.profileId })
    }

    private fun cancelAlarm(record: ScheduledReminder) {
        alarmPendingIntent(record, PendingIntent.FLAG_NO_CREATE)?.let { pending ->
            alarmManager().cancel(pending)
            pending.cancel()
        }
    }

    private fun scheduleAlarm(record: ScheduledReminder) {
        val pending = alarmPendingIntent(record, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        val desired = record.airingAt * 1000L - 10 * 60 * 1000L
        val triggerAt = desired.coerceAtLeast(System.currentTimeMillis() + 1_000L)
        val manager = alarmManager()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        } else {
            manager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }
    }

    private fun alarmPendingIntent(record: ScheduledReminder, mode: Int): PendingIntent? {
        val intent = Intent(context, AiringReminderReceiver::class.java)
            .apply { record.profileId?.let { data = android.net.Uri.Builder().scheme("anilife-reminder").authority("local").appendPath(it).appendPath(record.id).build() } }
            .putExtra("title", record.title)
            .putExtra("episode", record.episode)
            .putExtra("mediaId", record.mediaId)
            .putExtra("reminderId", record.id)
            .putExtra("cover", record.cover)
            .putExtra("profile", record.profileId)
        return PendingIntent.getBroadcast(
            context,
            requestCode(record.mediaId, record.episode),
            intent,
            mode or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager().createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "New episode reminders", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Alerts shortly before a saved anime episode airs"
                },
            )
        }
    }

    private fun alarmManager(): AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun notificationManager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun update(value: List<ScheduledReminder>) {
        records = value
        persist(value)
    }

    private fun persist(value: List<ScheduledReminder>) {
        _scheduled.value = value.filter { it.profileId == com.anilili.data.profiles.Profiles.storageProfileId }.mapTo(linkedSetOf()) { it.id }
        val encoded = json.encodeToString(ListSerializer(ScheduledReminder.serializer()), value)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECORDS, encoded).apply()
    }

    private fun decodeRecords(): List<ScheduledReminder> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RECORDS, null)
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(ScheduledReminder.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    @Synchronized fun markDelivered(reminderId: String?) {
        if (reminderId != null) update(records.filterNot { it.id == reminderId && it.profileId == com.anilili.data.profiles.Profiles.storageProfileId })
    }

    private fun requestCode(mediaId: Int, episode: Int): Int = 31 * mediaId + episode
}

class AiringReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ScheduledAlertWorker.enqueue(context, "reminder", intent)
    }

    companion object {
        internal suspend fun deliver(context: Context, intent: Intent) {
            val profile = requireNotNull(intent.getStringExtra("profile"))
            check(profile == com.anilili.data.profiles.Profiles.storageProfileId)
            ReminderManager.init(context)
            ReminderManager.markDelivered(intent.getStringExtra("reminderId"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val app = context.applicationContext
            val title = intent.getStringExtra("title") ?: "A saved anime"
            val episode = intent.getIntExtra("episode", 0)
            val mediaId = intent.getIntExtra("mediaId", 0)
            val cover = intent.getStringExtra("cover")
            val open = PendingIntent.getActivity(
                app,
                mediaId,
                Intent(app, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(Routes.EXTRA_ROUTE, Routes.detail(mediaId))
                    putExtra(Routes.EXTRA_PROFILE, profile)
                    data = android.net.Uri.parse("anilife-notification://${com.anilili.data.auth.trackerSessionKey(profile)}/episode/$mediaId/$episode")
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val poster = runCatching { notificationPoster(app, cover) }.getOrNull()
            val notification = NotificationCompat.Builder(app, ReminderManager.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(poster)
                .setContentTitle(title)
                .setContentText("Episode $episode airs soon")
                .setContentIntent(open)
                .addAction(R.drawable.ic_notification, "Open details", open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setGroup(ReminderManager.CHANNEL_ID)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            // Same key as the release alert, so "is out" replaces "airs soon" instead of sitting
            // beside it as a second row for one episode.
            EpisodeAlertLedger.postEpisode(app, profile, mediaId, episode, "reminder", false, notification)
        }
    }
}

/** Recreates alarms cleared by reboot or app replacement. */
class ReminderRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // MiruroApp recreates the existing alarms only after persisted startup readiness.
        ReleaseSyncScheduler.runNow(context)
    }
}
