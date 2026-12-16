package com.anilili.playback

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LibraryWriteTicket
import com.anilili.data.AppGraph
import com.anilili.data.profiles.Profiles
import com.anilili.data.auth.trackerSessionKey
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.watch.shouldSyncAniListProgress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The episode an external player was handed, kept until that player reports back. */
@Serializable
data class ExternalPlaybackSession(
    val anilistId: Int,
    val episodeNumber: Double,
    /** The length the in-app player had measured, for players that report a position alone. */
    val durationMsHint: Long = 0L,
    val totalEpisodes: Int? = null,
    val nextEpisode: Double? = null,
    val nextEpisodeTitle: String? = null,
    val privateSession: Boolean = false,
    /** Device-local origin only; absent on historical sessions, which must be reviewed. */
    val origin: ExternalPlaybackOrigin? = null,
)

@Serializable
data class ExternalPlaybackOrigin(val profileId: String, val cloudKey: String?, val trackerKey: String?, val physicalGeneration: Long? = null)

internal fun externalPlaybackOrigin(ticket: LibraryWriteTicket?): ExternalPlaybackOrigin = ExternalPlaybackOrigin(
    ticket?.profile ?: Profiles.storageProfileId,
    ticket?.account?.binding?.scope?.let(::trackerSessionKey),
    ticket?.tracker?.let { "${it.service.name}:${it.key}" },
    ticket?.physical?.generation,
)

/** A cold return retains the launch's clock authority; it never borrows a freshly captured epoch. */
internal fun externalPlaybackReturnTicket(origin: ExternalPlaybackOrigin?, current: LibraryWriteTicket?): LibraryWriteTicket? {
    if (origin == null || origin.physicalGeneration == null || origin.physicalGeneration < 0 || current?.account == null || current.physical == null) return null
    val now = externalPlaybackOrigin(current)
    if (origin.copy(physicalGeneration = now.physicalGeneration) != now) return null
    return LibraryWriteTicket(current.profile, current.generation, current.account, current.tracker,
        com.anilili.data.storage.PhysicalProgressOrigin(current.account, origin.physicalGeneration))
}

@Serializable
internal data class PendingExternalPlaybackResult(
    val session: ExternalPlaybackSession,
    val positionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean,
)

/** What the other player said when it closed, in the terms the watched threshold needs. */
internal data class ExternalPlaybackOutcome(
    val positionMs: Long,
    val durationMs: Long,
    val watched: Boolean,
)

/**
 * Where an external player left the episode, and whether that counts as watching it.
 *
 * MX Player and Just Player say `end_by=playback_completion` when the episode ran out, and may send
 * no position with it. Everything else is judged by the same threshold as the in-app player, so an
 * episode is no more or less "watched" for having been played somewhere else. Null when there is
 * nothing to judge — no position, or no length from either side.
 */
internal fun externalPlaybackOutcome(
    session: ExternalPlaybackSession,
    reportedPositionMs: Long?,
    reportedDurationMs: Long?,
    completed: Boolean,
    thresholdPercent: Int? = null,
): ExternalPlaybackOutcome? {
    val durationMs = reportedDurationMs?.takeIf { it > 0 } ?: session.durationMsHint.takeIf { it > 0 }
    if (completed) {
        val length = durationMs ?: return ExternalPlaybackOutcome(0L, 0L, watched = true)
        return ExternalPlaybackOutcome(length, length, watched = true)
    }
    val positionMs = reportedPositionMs?.takeIf { it > 0 } ?: return null
    durationMs ?: return null
    val watched = if (thresholdPercent == null) {
        shouldSyncAniListProgress(session.episodeNumber, positionMs, durationMs)
    } else {
        shouldSyncAniListProgress(session.episodeNumber, positionMs, durationMs, thresholdPercent)
    }
    return ExternalPlaybackOutcome(positionMs, durationMs, watched)
}

/**
 * Carries an episode finished in another player back into history and the list services.
 *
 * Handing an episode to VLC or MX used to be the end of the app's interest in it: the request asked
 * for a result and nothing ever read one, so an episode watched there — streamed or downloaded —
 * never moved Continue Watching and never reached AniList or MAL. The players that report back
 * ([externalPlayerResultPositionMs]) now feed the same path the in-app player uses, including the
 * queued, network-constrained list push.
 *
 * The launcher belongs to the activity, not to the screen that started the hand-off: the automatic
 * hand-off closes its route as soon as the other player opens, and a television often kills this
 * process while the other player runs. The session is in preferences for the same reason, so a
 * result delivered to a recreated activity still knows which episode it is about.
 */
internal object ExternalPlaybackReturns {
    private const val PREFS = "external_playback"
    private const val KEY_SESSION = "session"
    private const val KEY_RESULT = "result"
    private val json = Json { ignoreUnknownKeys = true }

    private var launcher: ActivityResultLauncher<Intent>? = null
    private lateinit var appContext: Context
    private var privateReturn: ExternalPlaybackSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val returns = Mutex()
    private var pendingResult: PendingExternalPlaybackResult? = null

    /** Registers the result callback; call from the activity's onCreate, before it starts. */
    fun register(activity: ComponentActivity) {
        appContext = activity.applicationContext
        launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            onResult(result.data)
        }
        resumePending()
    }

    /**
     * Starts [intent] for a result about [session]. False when no activity is registered to take
     * the result, and the caller launches it the ordinary way instead.
     *
     * [intent] must not carry `FLAG_ACTIVITY_NEW_TASK`: Android answers a for-result launch into a
     * new task with an immediate cancel, before the other player has even opened.
     */
    fun launch(intent: Intent, session: ExternalPlaybackSession): Boolean {
        val target = launcher ?: return false
        // An unresolved return is never overwritten by the next external-player handoff.
        if (pendingResult != null || prefs().contains(KEY_RESULT)) {
            android.widget.Toast.makeText(appContext, "An earlier external-player result is still pending. Open Anilife to finish saving it.", android.widget.Toast.LENGTH_LONG).show()
            return false
        }
        save(session.copy(origin = externalPlaybackOrigin(LibraryStore.captureWriteTicket())))
        return try {
            target.launch(intent)
            true
        } catch (error: Exception) {
            clear()
            throw error
        }
    }

    private fun onResult(data: Intent?) {
        val session = load() ?: return
        if (session.privateSession) { clear(); return }
        // Do not retain the Intent, URLs or arbitrary player extras. Before privacy/profile
        // initialization completes, only this in-memory numeric result is admitted.
        pendingResult = PendingExternalPlaybackResult(session, externalPlayerResultPositionMs(data),
            externalPlayerResultDurationMs(data), externalPlayerResultCompleted(data))
        resumePending()
    }

    /** Called again after a failed startup is retried; no result is consumed on startup failure. */
    fun resumePending() {
        if (!::appContext.isInitialized) return
        scope.launch {
            try {
                AppGraph.awaitApplicationReady(appContext)
                returns.withLock {
                    val pending = pendingResult ?: prefs().getString(KEY_RESULT, null)?.let {
                        json.decodeFromString(PendingExternalPlaybackResult.serializer(), it)
                    } ?: return@withLock
                    if (com.anilili.data.privacy.IncognitoMode.on) { clear(); return@withLock }
                    // Persist only after the actual privacy owner is loaded. A failed native write
                    // leaves the numeric receipt for retry; never acknowledge before readback.
                    withContext(Dispatchers.IO) {
                        check(prefs().edit().putString(KEY_RESULT, json.encodeToString(PendingExternalPlaybackResult.serializer(), pending)).commit())
                    }
                    Profiles.withActiveProfile(Profiles.storageProfileId) {
                        val session = pending.session
                        val ticket = externalPlaybackReturnTicket(session.origin, LibraryStore.captureWriteTicket()) ?: return@withActiveProfile
                        val outcome = externalPlaybackOutcome(session, pending.positionMs, pending.durationMs, pending.completed)
                        if (outcome != null) {
                            if (outcome.durationMs > 0) LibraryStore.updateProgress(session.anilistId, session.episodeNumber,
                                outcome.positionMs, outcome.durationMs, ticket)
                            if (outcome.watched) {
                                val total = session.totalEpisodes
                                val eligible = LibraryStore.markEpisodeWatched(session.anilistId, session.episodeNumber,
                                    session.nextEpisode, session.nextEpisodeTitle,
                                    seriesCompleted = total != null && session.episodeNumber.toInt() >= total,
                                    totalEpisodes = total, ticket = ticket)
                                val episode = session.episodeNumber.toInt()
                                if (eligible && episode >= 1 && session.episodeNumber % 1.0 == 0.0 && LibraryStore.canSyncProgress(session.anilistId)) {
                                    LibraryStore.enqueueProgressSync(session.anilistId, episode, total, automatic = true)
                                }
                            }
                        }
                        withContext(Dispatchers.IO) { clear() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("External playback return remains pending", error) }
        }
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun save(session: ExternalPlaybackSession) {
        if (session.privateSession || com.anilili.data.privacy.IncognitoMode.on) {
            clear()
            privateReturn = session.copy(privateSession = true)
            return
        }
        privateReturn = null
        check(prefs().edit().putString(KEY_SESSION, json.encodeToString(ExternalPlaybackSession.serializer(), session)).commit())
    }

    private fun load(): ExternalPlaybackSession? = privateReturn ?: prefs().getString(KEY_SESSION, null)?.let {
        runCatching { json.decodeFromString(ExternalPlaybackSession.serializer(), it) }.getOrNull()
    }

    private fun clear() {
        check(prefs().edit().remove(KEY_SESSION).remove(KEY_RESULT).commit())
        privateReturn = null
        pendingResult = null
    }
}
