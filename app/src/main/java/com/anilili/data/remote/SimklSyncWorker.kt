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
import com.anilili.data.auth.SimklAuthManager
import com.anilili.data.auth.withSimklSession
import com.anilili.data.library.LibraryStore
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.rethrowIfCancellation
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the Simkl tracker is told, and the one place that decides whether it is told anything.
 *
 * Simkl runs beside the list service rather than instead of it: it hears about a watched episode,
 * a save or a status move whether the viewer is on AniList, MyAnimeList or neither. Every call is a
 * no-op while Simkl is not connected, and for catalogue-native titles (hanime, One Pace), whose
 * negative app-owned ids name nothing on Simkl.
 */
object SimklTracker {
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun tracks(anilistId: Int): Boolean =
        ::appContext.isInitialized && SimklAuthManager.isLoggedIn && !isCatalogueNativeMediaId(anilistId)

    internal suspend fun prepareStatus(anilistId: Int, value: String) = LibraryStore.prepareSimklIntent(anilistId, "status", value)
    internal suspend fun prepareRemoval(anilistId: Int) = LibraryStore.prepareSimklIntent(anilistId, "remove", "")
    internal suspend fun confirmStatus(anilistId: Int, value: String, prepared: com.anilili.data.library.PreparedTrackerIntent?) {
        if (LibraryStore.usesNativeProgress) LibraryStore.activateSimklIntent(prepared) else status(anilistId, value)
    }
    internal suspend fun confirmRemoval(anilistId: Int, prepared: com.anilili.data.library.PreparedTrackerIntent?) {
        if (LibraryStore.usesNativeProgress) LibraryStore.activateSimklIntent(prepared) else removed(anilistId)
    }

    /** Episodes 1 through [progress] watched. */
    fun progress(anilistId: Int, progress: Int) {
        if (progress > 0 && tracks(anilistId)) SimklSyncWorker.enqueue(appContext, anilistId, SimklSyncWorker.OP_PROGRESS, progress.toString())
    }

    /** A status chosen in the app, in AniList's vocabulary — COMPLETED marks every episode. */
    fun status(anilistId: Int, aniListStatus: String) {
        if (tracks(anilistId)) SimklSyncWorker.enqueue(appContext, anilistId, SimklSyncWorker.OP_STATUS, aniListStatus)
    }

    /** Saved to, or taken off, My List. */
    fun saved(anilistId: Int, saved: Boolean) {
        if (tracks(anilistId)) SimklSyncWorker.enqueue(appContext, anilistId, SimklSyncWorker.OP_SAVED, saved.toString())
    }

    /** The title was removed from the viewer's list outright. */
    fun removed(anilistId: Int) {
        if (tracks(anilistId)) SimklSyncWorker.enqueue(appContext, anilistId, SimklSyncWorker.OP_REMOVE, "")
    }
}

/**
 * Persisted delivery to Simkl, built the way [ListProgressSyncWorker] is and for the same reasons:
 * the player's scope dies the moment the viewer leaves it, which is about when an episode counts as
 * watched, and nothing would ever resend a lost update. WorkManager keeps each one across
 * navigation, process death and lost connectivity.
 *
 * Each title has one serial chain, so a save, a status move and an episode reach Simkl in the order
 * they happened. Different titles may run side by side; [SimklClient] spaces their writes.
 *
 * An old or blocked scheduling signal is acknowledged only after its safe operation and original
 * ownership have a durable review receipt. It is never assigned to the login that happens to run it.
 */
class SimklSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!AppGraph.readyForBackgroundWork(applicationContext)) return Result.retry()
        return try { runOwnedWork() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            DiagnosticsLog.throwable("Simkl work could not settle; retaining its scheduling signal", error)
            Result.retry()
        }
    }

    private suspend fun runOwnedWork(): Result {
        val intentId = inputData.getString(KEY_INTENT_ID)
        if (intentId != null) return runNativeIntent(intentId)
        val eventId = inputData.getString(KEY_EVENT_ID)
        if (eventId != null) return runNativeEvent(eventId)
        // Includes discard tombstones: a process death before WorkManager's ACK cannot resurrect it.
        if (AppGraph.mediaDatabase.trackerWorkReceipt(id.toString()) != null) return Result.success()
        val anilistId = inputData.getInt(KEY_ANILIST_ID, 0)
        val op = inputData.getString(KEY_OP).orEmpty()
        val value = inputData.getString(KEY_VALUE).orEmpty()
        val origin = runCatching {
            SimklWorkOrigin(requireNotNull(inputData.getString(KEY_PROFILE)),
                requireNotNull(inputData.getString(KEY_SCOPE)), requireNotNull(inputData.getString(KEY_LOGIN)))
        }.getOrNull()
        val valid = validOperation(anilistId, op, value)
        val receipt = TrackerWorkReceipt(id.toString(), origin?.profile, origin?.scopeKey, origin?.loginKey, buildJsonObject {
            put("service", "SIMKL"); put("animeId", anilistId)
            // Invalid arbitrary strings are not diagnostic or recovery payloads.
            put("op", op.takeIf { it in setOf(OP_PROGRESS, OP_STATUS, OP_SAVED, OP_REMOVE) } ?: "unknown")
            put("value", if (valid) value else ""); put("valid", valid)
        })
        suspend fun retain(reason: TrackerWorkReason): Result {
            AppGraph.mediaDatabase.retainTrackerWork(receipt, reason)
            log("review", anilistId, if (valid) op else "invalid", "", reason.name)
            return Result.success()
        }
        if (!valid) return retain(TrackerWorkReason.INVALID_INPUT)
        if (origin == null) return retain(TrackerWorkReason.UNKNOWN_ORIGIN)
        if (op == OP_PROGRESS && value.toInt() > SimklPayloads.MAX_HISTORY_EPISODES)
            return retain(TrackerWorkReason.REJECTED)
        val session = SimklAuthManager.session() ?: return retain(TrackerWorkReason.SIGNED_OUT)
        if (origin != SimklWorkOrigin.capture()) return retain(TrackerWorkReason.ORIGIN_CHANGED)
        val ticket = LibraryStore.captureWriteTicket() ?: return Result.retry()
        return try {
            val outcome = withSimklSession(session, origin::requireCurrent, verifyRequest = {
                LibraryStore.verifyPhysicalOwner(ticket)
            }) { deliver(anilistId, op, value) }
            if (outcome.startsWith("not_found")) retain(TrackerWorkReason.UNMAPPED)
            else { log(outcome, anilistId, op, ""); Result.success() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: StaleAccountScopeException) {
            retain(TrackerWorkReason.ORIGIN_CHANGED)
        } catch (error: SimklSignedOutException) {
            retain(TrackerWorkReason.SIGNED_OUT)
        } catch (error: Exception) {
            val retryable = (error as? SimklHttpException)?.retryable ?: true
            DiagnosticsLog.throwable(
                "Simkl $op attempt ${runAttemptCount + 1}/$MAX_ATTEMPTS failed id=$anilistId",
                error,
            )
            if (retryable && runAttemptCount + 1 < MAX_ATTEMPTS) {
                Result.retry()
            } else {
                // Keep APPEND chains moving only after the operation is durably accounted for.
                retain(if (retryable) TrackerWorkReason.RETRY_LIMIT else TrackerWorkReason.REJECTED)
            }
        }
    }

    private suspend fun runNativeEvent(eventId: String): Result {
        SettingsStore.awaitLoaded()
        if (!SettingsStore.autoSyncAniList.value) return Result.success()
        val origin = readOrigin() ?: return Result.success() // The native event stays with its owner.
        if (origin != SimklWorkOrigin.capture()) return Result.success()
        val session = SimklAuthManager.session() ?: return Result.success()
        val ticket = LibraryStore.captureWriteTicket() ?: return Result.retry()
        val delivery = LibraryStore.queuedSimklProgress(eventId, origin.loginKey, ticket) ?: return Result.success()
        if (delivery.state != LegacyDeliveryState.PENDING) return Result.success()
        if (delivery.event.progress > SimklPayloads.MAX_HISTORY_EPISODES) {
            // Preserve an unsupported mapping/count instead of ACKing a silently clamped request.
            LibraryStore.settleSimklProgress(delivery, ticket, LegacyDeliveryState.UNMAPPED)
            LibraryStore.resumePendingProgress(ticket)
            return Result.success()
        }
        return try {
            val outcome = withSimklSession(session, origin::requireCurrent, verifyRequest = {
                if (LibraryStore.queuedSimklProgress(eventId, origin.loginKey, ticket) != delivery)
                    throw StaleAccountScopeException()
            }) {
                deliver(delivery.event.animeId, OP_PROGRESS, delivery.event.progress.toString())
            }
            if (outcome.startsWith("not_found")) LibraryStore.settleSimklProgress(delivery, ticket, LegacyDeliveryState.UNMAPPED)
            else LibraryStore.settleSimklProgress(delivery, ticket)
            LibraryStore.resumePendingProgress(ticket)
            Result.success()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: StaleAccountScopeException) { Result.success() }
        catch (error: Exception) {
            val state = if (error is SimklSignedOutException || error is SimklHttpException && error.status == 401)
                LegacyDeliveryState.RECONNECT else LegacyDeliveryState.PENDING
            LibraryStore.settleSimklProgress(delivery, ticket, state)
            if (delivery.attempts == 0) LibraryStore.resumePendingProgress(ticket)
            DiagnosticsLog.throwable("Simkl native completion remains pending", error)
            // OS attempts never consume this target. A primary-list failure is unrelated.
            if (state == LegacyDeliveryState.RECONNECT) Result.success() else Result.retry()
        }
    }

    private fun readOrigin(): SimklWorkOrigin? = runCatching {
        SimklWorkOrigin(requireNotNull(inputData.getString(KEY_PROFILE)),
            requireNotNull(inputData.getString(KEY_SCOPE)), requireNotNull(inputData.getString(KEY_LOGIN)))
    }.getOrNull()

    private suspend fun runNativeIntent(id: String): Result {
        SettingsStore.awaitLoaded()
        val origin = readOrigin() ?: return Result.success()
        if (origin != SimklWorkOrigin.capture()) return Result.success()
        val session = SimklAuthManager.session() ?: return Result.success()
        val ticket = LibraryStore.captureWriteTicket() ?: return Result.retry()
        val intent = LibraryStore.queuedSimklIntent(id, origin.loginKey, ticket) ?: return Result.success()
        if (intent.state != LegacyIntentState.PENDING || intent.operation == OP_SAVED && !SettingsStore.syncSavedToAniList.value)
            return Result.success()
        return try {
            val outcome = withSimklSession(session, origin::requireCurrent, verifyRequest = {
                if (LibraryStore.queuedSimklIntent(id, origin.loginKey, ticket) != intent) throw StaleAccountScopeException()
            }) { deliver(intent.animeId, intent.operation, intent.value) }
            LibraryStore.settleSimklIntent(intent, ticket, if (outcome.startsWith("not_found")) LegacyIntentState.UNMAPPED else null)
            LibraryStore.resumePendingSimklIntents(ticket)
            Result.success()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: StaleAccountScopeException) { Result.success() }
        catch (error: Exception) {
            val state = when {
                error is SimklSignedOutException || error is SimklHttpException && error.status == 401 -> LegacyIntentState.RECONNECT
                error is SimklHttpException && !error.retryable -> LegacyIntentState.REJECTED
                else -> LegacyIntentState.PENDING
            }
            LibraryStore.settleSimklIntent(intent, ticket, state)
            DiagnosticsLog.throwable("Simkl explicit choice remains pending", error)
            if (state == LegacyIntentState.PENDING) Result.retry() else Result.success()
        }
    }

    /** Sends one update and names what happened, for the diagnostics line. */
    private suspend fun deliver(anilistId: Int, op: String, value: String): String {
        val malId = runCatching { AppGraph.repository.malIdFor(anilistId) }
            .onFailure { it.rethrowIfCancellation() }
            .getOrNull()
        val ids = SimklPayloads.ids(anilistId, malId)
        val matched = when (op) {
            OP_PROGRESS -> SimklClient.addToHistory(SimklPayloads.history(ids, value.toInt()))
            OP_STATUS -> if (value == "COMPLETED") {
                SimklClient.addToHistory(SimklPayloads.completed(ids))
            } else {
                val to = simklListStatus(value) ?: return "skipped"
                SimklClient.addToList(SimklPayloads.addToList(ids, to))
            }
            OP_REMOVE -> SimklClient.removeFromHistory(SimklPayloads.remove(ids))
            OP_SAVED -> {
                val state = SimklClient.watchState(SimklPayloads.watchedQuery(ids))
                if (!state.found) {
                    false
                } else {
                    when (simklSavedAction(value.toBoolean(), state.list, state.watchedBefore)) {
                        SimklSavedAction.ADD_PLANNED -> SimklClient.addToList(SimklPayloads.addToList(ids, "plantowatch"))
                        SimklSavedAction.REMOVE -> SimklClient.removeFromHistory(SimklPayloads.remove(ids))
                        SimklSavedAction.NONE -> return "kept list=${state.list ?: "none"}"
                    }
                }
            }
            else -> return "unknown"
        }
        return if (matched) "sent" else "not_found mal=${malId ?: "none"}"
    }

    private fun log(outcome: String, anilistId: Int, op: String, value: String, reason: String? = null) {
        DiagnosticsLog.event(
            category = "simkl",
            name = "simkl.sync",
            attributes = buildMap {
                put("op", op)
                put("id", anilistId)
                if (value.isNotEmpty()) put("value", value)
                put("outcome", outcome)
                reason?.let { put("reason", it) }
            },
        )
    }

    companion object {
        internal const val OP_PROGRESS = "progress"
        internal const val OP_STATUS = "status"
        internal const val OP_SAVED = "saved"
        internal const val OP_REMOVE = "remove"

        private const val KEY_ANILIST_ID = "anilist_id"
        private const val KEY_OP = "op"
        private const val KEY_VALUE = "value"
        private const val KEY_PROFILE = "profile"
        private const val KEY_SCOPE = "scope_key"
        private const val KEY_LOGIN = "login_key"
        private const val KEY_EVENT_ID = "completion_event"
        private const val KEY_INTENT_ID = "tracker_intent"
        private const val MAX_ATTEMPTS = 6
        private const val TAG = "simkl-sync"

        internal fun enqueue(context: Context, anilistId: Int, op: String, value: String) {
            require(validOperation(anilistId, op, value))
            val origin = SimklWorkOrigin.capture() ?: return
            enqueueOwned(context, origin, anilistId, op, value)
        }

        internal fun enqueueEvent(context: Context, origin: SimklWorkOrigin, delivery: LegacyProgressDelivery, replace: Boolean = false) {
            require(delivery.target.service == LegacyProgressService.SIMKL && delivery.target.identity == origin.loginKey)
            enqueueOwned(context, origin, delivery.event.animeId, OP_PROGRESS, delivery.event.progress.toString(), delivery.event.id, replace = replace)
        }

        internal fun enqueueIntent(context: Context, origin: SimklWorkOrigin, intent: LegacyTrackerIntent, replace: Boolean = false) {
            require(intent.target.service == LegacyProgressService.SIMKL && intent.target.identity == origin.loginKey)
            enqueueOwned(context, origin, intent.animeId, intent.operation, intent.value, intentId = intent.id, replace = replace)
        }

        private fun enqueueOwned(context: Context, origin: SimklWorkOrigin, anilistId: Int, op: String, value: String,
            eventId: String? = null, intentId: String? = null, replace: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<SimklSyncWorker>()
                .setInputData(workDataOf(KEY_ANILIST_ID to anilistId, KEY_OP to op, KEY_VALUE to value,
                    KEY_PROFILE to origin.profile, KEY_SCOPE to origin.scopeKey, KEY_LOGIN to origin.loginKey,
                    KEY_EVENT_ID to eventId, KEY_INTENT_ID to intentId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .addTag(profileTag(origin.profile))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                when {
                    eventId != null -> "simkl-native:${origin.profile}:${origin.scopeKey}:${origin.loginKey}:$eventId"
                    intentId != null -> "simkl-choice:${origin.profile}:${origin.scopeKey}:${origin.loginKey}:$intentId"
                    else -> "simkl:${origin.profile}:${origin.scopeKey}:${origin.loginKey}:$anilistId"
                },
                if (eventId == null && intentId == null) ExistingWorkPolicy.APPEND_OR_REPLACE
                else if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request,
            )
            DiagnosticsLog.event(
                category = "simkl",
                name = "simkl.queued",
                attributes = mapOf("op" to op, "id" to anilistId, "value" to value),
            )
        }

        internal fun validOperation(anilistId: Int, op: String, value: String): Boolean = anilistId > 0 && when (op) {
            OP_PROGRESS -> value.toIntOrNull()?.let { it > 0 } == true
            OP_STATUS -> value in setOf("CURRENT", "REPEATING", "PLANNING", "PAUSED", "DROPPED", "COMPLETED")
            OP_SAVED -> value == "true" || value == "false"
            OP_REMOVE -> value.isEmpty()
            else -> false
        }

        private fun profileTag(profile: String) = "$TAG-profile:$profile"

        /** Explicit profile deletion only. Switching and disconnecting do not discard queued work. */
        internal fun cancelProfile(context: Context, profile: String) {
            validateLocalId(profile)
            WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(profileTag(profile)).result.get()
        }
    }
}
