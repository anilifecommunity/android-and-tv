package com.anilili.data.remote

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.anilili.data.AppGraph
import com.anilili.data.auth.AccountService
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LibraryWriteTicket
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import com.anilili.errors.AnililiError
import com.anilili.errors.anililiFailure
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.rethrowIfCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.TimeUnit

/**
 * Persisted progress delivery for whichever list service is signed in.
 *
 * Playback only has to enqueue the target episode. WorkManager retains it across navigation,
 * process death, and temporary loss of connectivity. Updates for one title form a serial chain;
 * both services refuse a progress regression, which makes out-of-order or repeated playback
 * harmless.
 *
 * MAL was delivered this way from the start. AniList was not: it posted straight from
 * viewModelScope, so leaving the player at the 80% mark cancelled the mutation mid-flight, and a
 * timeout or a 429 — a quota this app is already known to run close to — dropped the episode with
 * nothing but a diagnostics line. Nothing retried it, and nothing ever would: the account's count
 * only moves on the *next* episode, so a single lost push left that episode unrecorded on every
 * other device. AniList is the more popular login here and had the weaker path.
 *
 * Each request retains its originating profile and login. With native storage, WorkManager is
 * only a wakeup: completion and independent target delivery are already durable in that profile.
 */
class ListProgressSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!AppGraph.readyForBackgroundWork(applicationContext)) return Result.retry()
        SettingsStore.awaitLoaded()
        val libraryTicket = LibraryStore.captureWriteTicket()
        val anilistId = inputData.getInt(KEY_ANILIST_ID, 0)
        val progress = inputData.getInt(KEY_PROGRESS, 0)
        val storedTotal = inputData.getInt(KEY_TOTAL_EPISODES, UNKNOWN_TOTAL)
        val totalEpisodes = storedTotal.takeIf { it > 0 }
        val eventId = inputData.getString(KEY_EVENT_ID)
        if (eventId == null) {
            // Historical OS jobs are not native completion events. A profile/login hint without
            // the original native scope cannot authorize delivery into today's library/account.
            return try {
                val valid = anilistId > 0 && progress > 0
                AppGraph.mediaDatabase.retainTrackerWork(TrackerWorkReceipt(id.toString(), null, null, null, buildJsonObject {
                    put("service", inputData.getString(KEY_SERVICE)?.takeIf { it == "ANILIST" || it == "MAL" } ?: "LIST_UNKNOWN")
                    put("animeId", anilistId); put("op", "progress"); put("value", progress.toString())
                    put("totalEpisodes", totalEpisodes); put("valid", valid)
                }), if (valid) TrackerWorkReason.UNKNOWN_ORIGIN else TrackerWorkReason.INVALID_INPUT)
                Result.success()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                DiagnosticsLog.throwable("Legacy progress work could not be retained for review", error)
                Result.retry()
            }
        }
        if (anilistId <= 0 || progress <= 0) {
            DiagnosticsLog.event("List progress work rejected invalid id=$anilistId progress=$progress")
            // The original native event is untouched; don't cancel later links in this OS chain.
            return Result.success()
        }
        val requestedService = inputData.getString(KEY_SERVICE)?.let { name -> AccountService.entries.firstOrNull { it.name == name } }
        val tracker = requestedService?.let { AccountService.captureSession(it) }
        val profile = libraryTicket?.profile ?: (Profiles.activeId.value ?: "default")
        if (!matchesOrigin(inputData.getString(KEY_PROFILE), inputData.getString(KEY_SERVICE), inputData.getString(KEY_IDENTITY),
                profile, tracker?.service?.name, tracker?.key)) {
            // Native events remain on disk for their owner. Legacy jobs were durably harvested above.
            DiagnosticsLog.event("List progress work retained for original-account review id=$anilistId")
            return Result.success()
        }
        val service = requireNotNull(tracker).service
        if (!SettingsStore.completionEnabled(service)) return Result.success()
        if (eventId != null && !LibraryStore.usesNativeProgress) return Result.retry()
        // A different tracker can change the library generation without changing this login.
        // KEEP can swallow the replacement wakeup while this event is still running.
        fun staleResult(): Result {
            val current = AccountService.captureSession(service)
            val currentProfile = LibraryStore.captureWriteTicket()?.profile ?: return Result.success()
            return if (SettingsStore.completionEnabled(service) &&
                matchesOrigin(profile, service.name, tracker.key, currentProfile, current?.service?.name, current?.key))
                Result.retry() else Result.success()
        }
        var delivery: LegacyProgressDelivery? = null

        return try {
            LibraryStore.accountRequest(libraryTicket, targetSession = tracker, deliveryGuard = {
                if (!SettingsStore.completionEnabled(service)) throw StaleAccountScopeException()
            }) {
                if (eventId != null) {
                    delivery = LibraryStore.queuedProgress(eventId, requireNotNull(libraryTicket), tracker) ?: return@accountRequest
                    if (delivery?.state != LegacyDeliveryState.PENDING) return@accountRequest
                }
                val id = delivery?.event?.animeId ?: anilistId
                val target = delivery?.event?.progress ?: progress
                val total = delivery?.event?.totalEpisodes ?: totalEpisodes
                when (service) {
                    AccountService.MAL -> syncMal(id, target, total, libraryTicket, delivery)
                    AccountService.ANILIST -> syncAniList(id, target, resolvedTotal(id, total), libraryTicket, delivery)
                }
            }
            if (eventId != null) LibraryStore.resumePendingProgress(libraryTicket)
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: StaleAccountScopeException) {
            staleResult()
        } catch (error: Exception) {
            DiagnosticsLog.throwable(
                "${service.label} progress sync attempt ${runAttemptCount + 1}/${attemptLimit(error)} failed " +
                    "id=$anilistId episode=$progress",
                error,
            )
            if (eventId != null) {
                val retained = delivery
                val needsLogin = error.anililiFailure()?.error in setOf(AnililiError.ACCOUNT_SESSION_EXPIRED, AnililiError.ACCOUNT_SIGN_IN_REQUIRED)
                if (retained != null && libraryTicket != null) {
                    try { LibraryStore.accountRequest(libraryTicket, targetSession = tracker) {
                        LibraryStore.retainProgress(retained, libraryTicket,
                            if (needsLogin) LegacyDeliveryState.RECONNECT else LegacyDeliveryState.PENDING)
                    } } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: StaleAccountScopeException) { return staleResult() }
                    catch (storage: Exception) { DiagnosticsLog.throwable("Progress retry state could not be stored", storage) }
                }
                // Exhausting an OS work attempt never consumes a native completion event.
                return if (needsLogin) Result.success() else Result.retry()
            }
            if (AccountService.active != null && runAttemptCount + 1 < attemptLimit(error)) {
                Result.retry()
            } else {
                // Treat the exhausted item as consumed so a later episode appended to the unique
                // chain is still allowed to run. Its larger progress can repair the remote state.
                DiagnosticsLog.event(
                    "${service.label} progress sync exhausted id=$anilistId episode=$progress",
                )
                Result.success()
            }
        }
    }

    /**
     * The series length, looked up when the caller had none to give.
     *
     * It is what decides whether this episode finishes the series, and a title queued from the
     * offline player has no episode list behind it — without this, watching a finale from downloads
     * left the account on CURRENT forever. The lookup is served from the metadata cache in the
     * normal case; a failure is not worth losing the episode over, so it falls back to unknown and
     * the progress still goes out.
     */
    private suspend fun resolvedTotal(anilistId: Int, totalEpisodes: Int?): Int? {
        if (totalEpisodes != null) return totalEpisodes
        return runCatching { AppGraph.repository.animeInfo(anilistId)?.episodes }
            .onFailure { it.rethrowIfCancellation() }
            .getOrNull()
            ?.takeIf { it > 0 }
    }

    private suspend fun syncMal(anilistId: Int, progress: Int, totalEpisodes: Int?, ticket: LibraryWriteTicket?, delivery: LegacyProgressDelivery? = null) {
        when (val sync = AppGraph.repository.saveMalProgress(anilistId, progress, totalEpisodes)) {
            is MalProgressSyncResult.Updated -> {
                LibraryStore.confirmRemoteProgress(anilistId, sync.status, sync.confirmedProgress, ticket, delivery)
                DiagnosticsLog.event(
                    "MAL progress sync confirmed id=$anilistId malId=${sync.malId} " +
                        "target=$progress previous=${sync.previousProgress ?: "none"} " +
                        "confirmed=${sync.confirmedProgress} status=${sync.confirmedStatus ?: "unchanged"}",
                )
            }
            is MalProgressSyncResult.Skipped -> {
                if (delivery != null) when (sync.reason) {
                    MalProgressSyncSkipReason.MISSING_MAL_ID -> LibraryStore.retainProgress(delivery, requireNotNull(ticket), LegacyDeliveryState.UNMAPPED)
                    MalProgressSyncSkipReason.ALREADY_AT_OR_AHEAD, MalProgressSyncSkipReason.REMOTE_COMPLETED ->
                        LibraryStore.confirmRemoteProgress(anilistId, null, progress, ticket, delivery)
                    else -> error("MyAnimeList did not confirm episode progress")
                }
                DiagnosticsLog.event(
                    "MAL progress sync skipped id=$anilistId malId=${sync.malId ?: "none"} " +
                        "target=$progress remote=${sync.remoteProgress ?: "none"} " +
                        "reason=${sync.reason.name.lowercase()}",
                )
            }
        }
    }

    private suspend fun syncAniList(anilistId: Int, progress: Int, totalEpisodes: Int?, ticket: LibraryWriteTicket?, delivery: LegacyProgressDelivery? = null) {
        val update = AppGraph.repository.saveAniListProgress(anilistId, progress, totalEpisodes)
        if (delivery != null || update?.status != null) LibraryStore.confirmRemoteProgress(anilistId, update?.status, update?.progress ?: progress, ticket, delivery)
        // A status only comes back when this push changed it, so COMPLETED means it finished the
        // series just now — and the row has to go with it, or nothing ever takes it off.
        DiagnosticsLog.event(
            "AniList progress sync ${if (update == null) "skipped" else "confirmed"} " +
                "id=$anilistId episode=$progress",
        )
    }

    companion object {
        private const val KEY_ANILIST_ID = "anilist_id"
        private const val KEY_PROGRESS = "progress"
        private const val KEY_TOTAL_EPISODES = "total_episodes"
        private const val KEY_PROFILE = "origin_profile"
        private const val KEY_SERVICE = "origin_service"
        private const val KEY_IDENTITY = "origin_login"
        private const val KEY_EVENT_ID = "completion_event"
        private const val UNKNOWN_TOTAL = -1
        private const val MAX_ATTEMPTS = 6

        /**
         * How many runs a push gets before it is given up, by what made this one fail.
         *
         * The network constraint only says a network is up, not that AniList or MAL can be
         * reached through it, and the people most likely to watch from downloads are the ones
         * whose connection is the reason they downloaded. Six attempts with a 30-second
         * exponential backoff is about fifteen minutes: a hotel Wi-Fi behind a login page, or a
         * connection that drops every few minutes, used all six and lost the episode — and the
         * last episode of a session has no later push to repair it. A failure that never reached
         * the service, or one it refused for pace, says nothing about the push itself, so those
         * keep trying for about two days (backoff is capped at five hours). Anything the service
         * actually answered keeps the old limit, because a push that fails on its merits blocks
         * the title's later episodes queued behind it.
         */
        internal fun attemptLimit(error: Throwable): Int =
            if (isTransientDeliveryFailure(error)) MAX_TRANSIENT_ATTEMPTS else MAX_ATTEMPTS

        internal fun isTransientDeliveryFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(8).any { cause ->
                cause is java.net.SocketException ||
                    cause is java.net.UnknownHostException ||
                    cause is java.io.InterruptedIOException ||
                    cause is java.io.EOFException ||
                    cause is javax.net.ssl.SSLException ||
                    (cause as? com.anilili.errors.AnililiException)?.error ==
                    com.anilili.errors.AnililiError.ACCOUNT_RATE_LIMITED
            }

        private const val MAX_TRANSIENT_ATTEMPTS = 20

        internal fun matchesOrigin(profile: String?, service: String?, identity: String?, currentProfile: String,
            currentService: String?, currentIdentity: String?): Boolean =
            profile != null && profile == currentProfile && service in setOf("ANILIST", "MAL") && service == currentService &&
                identity != null && TRACKER_KEY_PATTERN.matches(identity) && identity == currentIdentity

        fun enqueue(context: Context, anilistId: Int, progress: Int, totalEpisodes: Int?) {
            val tracker = AccountService.captureSession() ?: return
            enqueueScoped(context, Profiles.activeId.value ?: "default", tracker.service, tracker.key, anilistId, progress, totalEpisodes, null)
        }

        internal fun enqueueEvent(context: Context, profile: String, delivery: LegacyProgressDelivery, replace: Boolean = false) {
            enqueueScoped(context, profile, requireNotNull(delivery.target.service.listService), delivery.target.identity, delivery.event.animeId,
                delivery.event.progress, delivery.event.totalEpisodes, delivery.event.id, replace)
        }

        private fun enqueueScoped(context: Context, profile: String, service: AccountService, identity: String,
            anilistId: Int, progress: Int, totalEpisodes: Int?, eventId: String?, replace: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<ListProgressSyncWorker>()
                .setInputData(
                    workDataOf(
                        KEY_ANILIST_ID to anilistId,
                        KEY_PROGRESS to progress,
                        KEY_TOTAL_EPISODES to (totalEpisodes ?: UNKNOWN_TOTAL),
                        KEY_PROFILE to profile,
                        KEY_SERVICE to service.name,
                        KEY_IDENTITY to identity,
                        KEY_EVENT_ID to eventId,
                    ),
                )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .addTag("$PROFILE_TAG$profile")
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "list-progress:$profile:${service.name}:$identity:${eventId ?: anilistId}",
                if (eventId == null) ExistingWorkPolicy.APPEND_OR_REPLACE else if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request,
            )
            DiagnosticsLog.event(
                "List progress queued id=$anilistId episode=$progress total=${totalEpisodes ?: "unknown"}",
            )
        }

        /** Drops every queued push; used when the person signed in is about to change. */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(TAG).result.get()
            DiagnosticsLog.event("List progress work cancelled for a profile switch")
        }

        internal fun cancelProfile(context: Context, profile: String) {
            validateLocalId(profile)
            WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag("$PROFILE_TAG$profile").result.get()
        }

        private const val TAG = "list-progress"
        private const val PROFILE_TAG = "list-progress-profile:"
    }
}
