package com.anilili.data.reminder

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.anilili.MainActivity
import com.anilili.R
import com.anilili.data.AppGraph
import com.anilili.data.auth.AuthManager
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LibraryWriteTicket
import com.anilili.data.profiles.Profiles
import com.anilili.data.model.Media
import com.anilili.data.settings.SettingsStore
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.nav.Routes
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
private data class ReleaseAlarm(
    val id: String,
    val mediaId: Int,
    val episode: Int,
    val title: String,
    val airingAt: Long,
    /** Default so alarms persisted before artwork existed still decode. */
    val cover: String? = null,
    val profileId: String? = null,
)

/** Schedules one local notification at the release time of each tracked anime's next episode. */
object AutomaticReleaseManager {
    const val CHANNEL_ID = "automatic_episode_releases"
    private const val PREFS = "anilili_release_alerts"
    private const val KEY_ALARMS = "alarms"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var appContext: Context

    // Read/written from main (init, cancelAll, receivers) and WorkManager threads (sync).
    private val lock = Any()
    private var alarms: List<ReleaseAlarm> = emptyList()

    fun init(context: Context) {
        appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager().createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "New episode releases", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Alerts when a new episode airs for anime saved here or on AniList"
                },
            )
        }
        val oldestUseful = System.currentTimeMillis() / 1000L - 24 * 60 * 60
        synchronized(lock) {
            alarms = read().filter { it.airingAt >= oldestUseful }
            alarms.forEach { alarm ->
                if (alarm.profileId == com.anilili.data.profiles.Profiles.storageProfileId) schedule(alarm) else cancel(alarm)
            }
            persist(alarms)
        }
    }

    fun sync(media: Collection<Media>) {
        if (!SettingsStore.releaseNotifications.value) {
            cancelAll()
            return
        }
        val now = System.currentTimeMillis() / 1000L
        val desired = media.mapNotNull { item ->
            val next = item.nextAiringEpisode ?: return@mapNotNull null
            val episode = next.episode ?: return@mapNotNull null
            val airingAt = next.airingAt ?: return@mapNotNull null
            if (airingAt <= now) return@mapNotNull null
            ReleaseAlarm(
                id = "${item.id}:$episode:$airingAt",
                mediaId = item.id,
                episode = episode,
                title = item.title.preferred,
                airingAt = airingAt,
                cover = item.coverImage.best,
                profileId = com.anilili.data.profiles.Profiles.storageProfileId,
            )
        }.distinctBy { it.id }

        val desiredIds = desired.mapTo(hashSetOf()) { it.id }
        synchronized(lock) {
            val profile = com.anilili.data.profiles.Profiles.storageProfileId
            alarms.filter { it.profileId == profile && it.id !in desiredIds }.forEach(::cancel)
            desired.forEach(::schedule)
            alarms = alarms.filterNot { it.profileId == profile } + desired
            persist(alarms)
        }
    }

    fun cancelAll() {
        if (!::appContext.isInitialized) return
        synchronized(lock) {
            val profile = com.anilili.data.profiles.Profiles.storageProfileId
            alarms.filter { it.profileId == profile }.forEach(::cancel)
            alarms = alarms.filterNot { it.profileId == profile }
            persist(alarms)
        }
    }

    fun markDelivered(id: String?) {
        if (id == null || !::appContext.isInitialized) return
        synchronized(lock) {
            alarms = alarms.filterNot { it.id == id && it.profileId == com.anilili.data.profiles.Profiles.storageProfileId }
            persist(alarms)
        }
    }

    private fun schedule(alarm: ReleaseAlarm) {
        val triggerAt = (alarm.airingAt * 1000L).coerceAtLeast(System.currentTimeMillis() + 1_000L)
        val pending = pendingIntent(alarm, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        val manager = alarmManager()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        } else {
            manager.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }
    }

    private fun cancel(alarm: ReleaseAlarm) {
        pendingIntent(alarm, PendingIntent.FLAG_NO_CREATE)?.let { pending ->
            alarmManager().cancel(pending)
            pending.cancel()
        }
    }

    private fun pendingIntent(alarm: ReleaseAlarm, mode: Int): PendingIntent? = PendingIntent.getBroadcast(
        appContext,
        alarm.id.hashCode(),
        Intent(appContext, AutomaticReleaseReceiver::class.java)
            .apply { alarm.profileId?.let { data = android.net.Uri.Builder().scheme("anilife-release").authority("local").appendPath(it).appendPath(alarm.id).build() } }
            .putExtra("releaseId", alarm.id)
            .putExtra("mediaId", alarm.mediaId)
            .putExtra("episode", alarm.episode)
            .putExtra("title", alarm.title)
            .putExtra("cover", alarm.cover)
            .putExtra("profile", alarm.profileId),
        mode or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun alarmManager(): AlarmManager =
        appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun notificationManager(): NotificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun persist(value: List<ReleaseAlarm>) {
        val raw = json.encodeToString(ListSerializer(ReleaseAlarm.serializer()), value)
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ALARMS, raw).apply()
    }

    private fun read(): List<ReleaseAlarm> {
        val raw = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ALARMS, null)
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(ReleaseAlarm.serializer()), raw)
        }.getOrDefault(emptyList())
    }
}

class AutomaticReleaseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ScheduledAlertWorker.enqueue(context, "release", intent)
    }

    companion object {
        internal suspend fun deliver(context: Context, intent: Intent) {
            val profile = requireNotNull(intent.getStringExtra("profile"))
            check(profile == com.anilili.data.profiles.Profiles.storageProfileId)
            AutomaticReleaseManager.init(context)
            AutomaticReleaseManager.markDelivered(intent.getStringExtra("releaseId"))
            ReleaseSyncScheduler.runNow(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            val app = context.applicationContext
            val mediaId = intent.getIntExtra("mediaId", 0)
            val episode = intent.getIntExtra("episode", 0)
            val title = intent.getStringExtra("title") ?: "A saved anime"
            val cover = intent.getStringExtra("cover")
            // A cold start re-arms this alarm a second before it is marked delivered, and a logged-in
            // user's AniList poll may already have announced the episode: either way, stay silent.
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
            val text = "Episode $episode is out"
            val notification = NotificationCompat.Builder(app, AutomaticReleaseManager.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(poster)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .addAction(R.drawable.ic_notification, "View anime", open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setGroup(AutomaticReleaseManager.CHANNEL_ID)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            if (!EpisodeAlertLedger.postEpisode(app, profile, mediaId, episode, "local_alarm", true, notification)) return
            // Group summary so multiple release alerts collapse into one expandable entry.
            EpisodeAlertLedger.postSummary(app, profile, "release", -1002,
                NotificationCompat.Builder(app, AutomaticReleaseManager.CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(app.getString(R.string.app_name))
                    .setContentIntent(open)
                    .setGroup(AutomaticReleaseManager.CHANNEL_ID)
                    .setGroupSummary(true)
                    .setOnlyAlertOnce(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_EVENT)
                    .build(),
            )
        }
    }
}

object ReleaseSyncScheduler {
    private const val PERIODIC_NAME = "automatic-release-sync"
    private const val IMMEDIATE_NAME = "automatic-release-sync-now"
    private const val SYNC_STATE_PREFERENCES = "automatic-release-sync-state"
    private const val LAST_SUCCESS_UTC_MS = "last-success-utc-ms"
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<ReleaseSyncWorker>(3, TimeUnit.HOURS)
            .addTag("release-sync")
            .setConstraints(network)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun runNow(context: Context) {
        enqueueNow(context, ExistingWorkPolicy.REPLACE, "explicit")
    }

    /** Launch-only refresh: explicit user/auth/list actions continue to use [runNow]. */
    fun runAfterStartupIfStale(context: Context, nowUtcMs: Long = System.currentTimeMillis()) {
        if (!SettingsStore.releaseNotifications.value) return
        val app = context.applicationContext
        val lastSuccess = app.getSharedPreferences(SYNC_STATE_PREFERENCES, Context.MODE_PRIVATE)
            .getLong(successKey(Profiles.storageProfileId), 0L)
        if (!shouldRunStartupReleaseSync(nowUtcMs, lastSuccess)) {
            DiagnosticsLog.event(
                "release_sync",
                "startup.skipped_fresh",
                mapOf("ageMs" to (nowUtcMs - lastSuccess).coerceAtLeast(0)),
            )
            return
        }
        enqueueNow(app, ExistingWorkPolicy.KEEP, "startup_stale")
    }

    internal fun markSuccessful(context: Context, nowUtcMs: Long = System.currentTimeMillis(), profile: String = Profiles.storageProfileId) {
        context.applicationContext.getSharedPreferences(SYNC_STATE_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putLong(successKey(profile), nowUtcMs)
            .apply()
    }

    internal fun successKey(profile: String) = LAST_SUCCESS_UTC_MS + ":" + com.anilili.data.auth.trackerSessionKey(profile)

    private fun enqueueNow(context: Context, policy: ExistingWorkPolicy, reason: String) {
        val request = OneTimeWorkRequestBuilder<ReleaseSyncWorker>()
            .addTag("release-sync")
            .setConstraints(network)
            .build()
        DiagnosticsLog.event("release_sync", "work.enqueued", mapOf("reason" to reason, "policy" to policy.name))
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_NAME,
            policy,
            request,
        )
    }
}

internal fun shouldRunStartupReleaseSync(nowUtcMs: Long, lastSuccessUtcMs: Long): Boolean =
    lastSuccessUtcMs <= 0L || nowUtcMs < lastSuccessUtcMs || nowUtcMs - lastSuccessUtcMs >= 60 * 60 * 1_000L

internal fun releaseSyncMediaIds(ids: Iterable<Int>): List<Int> =
    ids.filter { it > 0 }.distinct().sorted()

/** A slow metadata/account read cannot schedule alarms for a replacement profile or saved list. */
internal suspend fun reconcileOwnedReleaseAlerts(ticket: LibraryWriteTicket, requestedIds: List<Int>,
    fetch: suspend () -> Collection<Media>, onSuccess: () -> Unit) {
    val aniList = AuthManager.session()
    suspend fun verify() {
        LibraryStore.requireOriginalAccount(ticket)
        check(SettingsStore.releaseNotifications.value)
        check(AuthManager.session() == aniList)
        check(releaseSyncMediaIds(LibraryStore.watchlist.value.map { it.anilistId }) == requestedIds)
    }
    val media = LibraryStore.accountRequest(ticket) {
        verify()
        fetch()
    }
    // Restore/switch owns the profile gate before provider admission. Never wait for that
    // gate while retaining a network request's provider mutex.
    Profiles.withActiveProfile(ticket.profile) {
        LibraryStore.accountRequest(ticket) {
            verify()
            AutomaticReleaseManager.sync(media)
            onSuccess()
        }
    }
}

class ReleaseSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppGraph.readyForBackgroundWork(applicationContext)) return Result.retry()
        val ticket = LibraryStore.captureWriteTicket() ?: return Result.retry()
        return try {
            if (!SettingsStore.releaseNotifications.value) {
                Profiles.withActiveProfile(ticket.profile) {
                    LibraryStore.requireOriginalAccount(ticket)
                    if (!SettingsStore.releaseNotifications.value) AutomaticReleaseManager.cancelAll()
                }
                return Result.success()
            }
            val repo = AppGraph.repository
            val requestedIds = releaseSyncMediaIds(LibraryStore.watchlist.value.map { it.anilistId })
            // Do not swallow a failed batch and mark the sync successful: WorkManager should retry
            // after a network/rate-limit outage, while previously fetched batches remain cached.
            var savedItems = 0
            reconcileOwnedReleaseAlerts(ticket, requestedIds, fetch = {
                val localSaved = repo.mediaByIds(requestedIds).also { savedItems = it.size }
                if (AuthManager.isLoggedIn) {
                    // The notification feed itself is polled by AiringPollWorker on a much tighter
                    // cadence; this worker only decides which shows still need a local alarm.
                    val aniListTracked = anilistTrackedMedia(repo)
                    val aniListIds = aniListTracked.mapTo(hashSetOf()) { it.id }
                    // AniList notifications are now the canonical push source for logged-in users.
                    // Keep local alarms only for device-only saves that AniList cannot notify about.
                    localSaved.filterNot { it.id in aniListIds }
                } else {
                    localSaved.distinctBy { it.id }
                }
            }, onSuccess = { ReleaseSyncScheduler.markSuccessful(applicationContext, profile = ticket.profile) })
            DiagnosticsLog.event(
                "release_sync",
                "work.succeeded",
                mapOf(
                    "requestedItems" to requestedIds.size,
                    "savedItems" to savedItems,
                    "missingItems" to (requestedIds.size - savedItems).coerceAtLeast(0),
                ),
            )
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }

    private suspend fun anilistTrackedMedia(repo: com.anilili.data.MiruroRepository): List<Media> {
        val viewerId = AuthManager.viewerId() ?: repo.viewer()?.id ?: error("Could not load the original AniList account")
        // AniList's airing pushes cover shows the user is actively watching/rewatching. Planning,
        // paused, and favourite-only titles still need the app's local release alarm.
        val activeStatuses = setOf("CURRENT", "REPEATING")
        val listMedia = requireNotNull(repo.userAnimeList(viewerId)) { "Could not load the original AniList library" }
            .lists
            .flatMap { it.entries }
            .distinctBy { it.id }
            .filter { it.status in activeStatuses }
            .mapNotNull { it.media }
        return listMedia.distinctBy { it.id }
    }
}
