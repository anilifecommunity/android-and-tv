package com.anilili.data.reminder

import android.content.Context
import android.content.Intent
import androidx.work.*
import com.anilili.data.AppGraph
import com.anilili.data.profiles.Profiles

internal enum class ScheduledAlertOutcome { DELIVERED, RETRY_STARTUP, REVIEW_ORIGIN }

internal suspend fun deliverOwnedScheduledAlert(profile: String?, ready: suspend () -> Boolean,
    activeProfile: () -> String, deliver: suspend () -> Unit): ScheduledAlertOutcome {
    if (!ready()) return ScheduledAlertOutcome.RETRY_STARTUP
    if (profile == null || profile != activeProfile()) return ScheduledAlertOutcome.REVIEW_ORIGIN
    deliver()
    return ScheduledAlertOutcome.DELIVERED
}

/** Alarm receivers only enqueue. Cold profile IO and artwork never occupy the broadcast deadline. */
class ScheduledAlertWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val kind = inputData.getString("kind")
        if (kind !in setOf("reminder", "release") || inputData.getInt("mediaId", 0) <= 0 || inputData.getInt("episode", 0) <= 0) return Result.failure()
        val intent = Intent().putExtra("mediaId", inputData.getInt("mediaId", 0))
            .putExtra("episode", inputData.getInt("episode", 0))
            .putExtra("title", inputData.getString("title"))
            .putExtra("cover", inputData.getString("cover"))
            .putExtra("reminderId", inputData.getString("id"))
            .putExtra("releaseId", inputData.getString("id"))
            .putExtra("profile", inputData.getString("profile"))
        val profile = inputData.getString("profile")
        return try {
        val outcome = deliverOwnedScheduledAlert(profile,
            ready = { AppGraph.readyForBackgroundWork(applicationContext) }, activeProfile = { Profiles.storageProfileId }) {
            Profiles.withActiveProfile(requireNotNull(profile)) {
                if (kind == "reminder") AiringReminderReceiver.deliver(applicationContext, intent)
                else AutomaticReleaseReceiver.deliver(applicationContext, intent)
            }
        }
        when (outcome) {
            ScheduledAlertOutcome.RETRY_STARTUP -> Result.retry()
            // Historical alarms cannot adopt the active profile. Keep a readable receipt within
            // WorkManager's existing retention; expired notifications are not playback progress.
            ScheduledAlertOutcome.REVIEW_ORIGIN -> Result.failure(inputData)
            ScheduledAlertOutcome.DELIVERED -> Result.success()
        }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) {
            com.anilili.diagnostics.DiagnosticsLog.throwable("Scheduled notification remains pending", error)
            if (profile != Profiles.storageProfileId) Result.failure(inputData) else Result.retry()
        }
    }

    companion object {
        internal const val TAG = "scheduled-alert-delivery"
        internal fun enqueue(context: Context, kind: String, intent: Intent) {
            val id = intent.getStringExtra(if (kind == "release") "releaseId" else "reminderId") ?: return
            val profile = intent.getStringExtra("profile")
            val data = workDataOf("kind" to kind, "id" to id.take(256), "profile" to profile,
                "mediaId" to intent.getIntExtra("mediaId", 0), "episode" to intent.getIntExtra("episode", 0),
                "title" to intent.getStringExtra("title")?.take(256), "cover" to intent.getStringExtra("cover")?.take(2048))
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork("alert:$profile:$kind:$id",
                ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<ScheduledAlertWorker>().setInputData(data).addTag(TAG).build())
        }
    }
}
