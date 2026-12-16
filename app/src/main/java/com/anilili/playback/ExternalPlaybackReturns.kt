package com.anilili.playback

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LibraryWriteTicket
import com.anilili.data.AppGraph
import com.anilili.data.profiles.Profiles
import com.anilili.data.auth.trackerSessionKey
import com.anilili.data.storage.*
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.watch.shouldSyncAniListProgress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.UUID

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
    val launchId: String? = null,
    val baseline: ExternalProgressBaseline? = null,
) {
    override fun toString() = "ExternalPlaybackSession"
}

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

/** A new explicit handoff may use the current tracker, while keeping its screen's physical owner. */
internal fun externalPlaybackLaunchTicket(origin: ExternalPlaybackOrigin?, current: LibraryWriteTicket?): LibraryWriteTicket? {
    if (origin == null || origin.physicalGeneration == null || origin.physicalGeneration < 0 || current?.account == null || current.physical == null) return null
    val now = externalPlaybackOrigin(current)
    if (origin.profileId != now.profileId || origin.cloudKey != now.cloudKey) return null
    return LibraryWriteTicket(current.profile, current.generation, current.account, current.tracker,
        PhysicalProgressOrigin(current.account, origin.physicalGeneration))
}

@Serializable
internal data class PendingExternalPlaybackResult(
    val session: ExternalPlaybackSession,
    val positionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean,
    val receiptId: String? = null,
) {
    override fun toString() = "PendingExternalPlaybackResult"
}

internal enum class ExternalLaunch { STARTED, BLOCKED }

internal fun externalCallbackMatches(launchId: String?, legacy: ExternalPlaybackSession?, current: ExternalPlaybackSession?): Boolean =
    current != null && if (launchId != null) current.launchId == launchId else legacy != null && legacy.launchId == null && current == legacy

/** Exact pending receipt and current local position shown before an explicit local-only choice. */
internal class ExternalReturnReview(val ticket: LibraryWriteTicket, internal val fingerprint: String,
    internal val pending: PendingExternalPlaybackResult?, internal val session: ExternalPlaybackSession?,
    val current: LegacyExternalSnapshot?, val outcome: ExternalPlaybackOutcome?, val applied: Boolean,
    val otherProfile: Boolean, val removedProfile: Boolean, val unreadable: Boolean, val profileName: String) {
    val title: String get() = if (otherProfile) "Earlier external-player result" else current?.title ?: "Earlier external-player result"
    val canDiscard: Boolean get() = !otherProfile || removedProfile
    val canApply: Boolean get() = !applied && !otherProfile && !unreadable && pending != null && outcome != null &&
        (outcome.watched || current?.watched != true) && session?.privateSession != true && !com.anilili.data.privacy.IncognitoMode.on
    override fun toString() = "ExternalReturnReview"
}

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
    private var launcherOwner = WeakReference<ComponentActivity>(null)
    private var launcherObserver: DefaultLifecycleObserver? = null
    private lateinit var appContext: Context
    private var privateReturn: ExternalPlaybackSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val returns = Mutex()
    private val receiptLock = Any()
    private val _changes = MutableStateFlow(0L)
    internal val changes = _changes.asStateFlow()
    private var pendingResult: PendingExternalPlaybackResult? = null

    /** Registers the result callback; call from the activity's onCreate, before it starts. */
    fun register(activity: ComponentActivity) {
        appContext = activity.applicationContext
        val session = synchronized(receiptLock) { load() }
        bindLauncher(activity, session?.launchId, session)
        resumePending()
    }

    private fun bindLauncher(activity: ComponentActivity, launchId: String?, legacy: ExternalPlaybackSession?) {
        launcherObserver?.let { launcherOwner.get()?.lifecycle?.removeObserver(it) }
        launcher?.unregister()
        val callback = ActivityResultCallback<ActivityResult> {
            try { onResult(launchId, legacy, it.data) }
            catch (error: Exception) { DiagnosticsLog.event("external_return", "receipt_pending", mapOf("type" to error.javaClass.simpleName)) }
        }
        val registered = if (launchId == null) activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult(), callback)
            else activity.activityResultRegistry.register("anilife-external:$launchId", ActivityResultContracts.StartActivityForResult(), callback)
        launcher = registered; launcherOwner = WeakReference(activity)
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                registered.unregister(); owner.lifecycle.removeObserver(this)
                if (launcher === registered) { launcher = null; launcherObserver = null; launcherOwner.clear() }
            }
        }
        launcherObserver = observer; activity.lifecycle.addObserver(observer)
    }

    /**
     * Starts [intent] for a result about [session]. Tracked handoffs need their registered owner;
     * an unavailable activity leaves the request blocked until the player is reopened.
     *
     * [intent] must not carry `FLAG_ACTIVITY_NEW_TASK`: Android answers a for-result launch into a
     * new task with an immediate cancel, before the other player has even opened.
     */
    suspend fun launch(intent: Intent, session: ExternalPlaybackSession): ExternalLaunch {
        val activity = launcherOwner.get() ?: return ExternalLaunch.BLOCKED
        // An unresolved return is never overwritten by the next external-player handoff.
        if (synchronized(receiptLock) { pendingResult != null || privateReturn != null || prefs().contains(KEY_RESULT) || prefs().contains(KEY_SESSION) }) {
            android.widget.Toast.makeText(appContext, "Review the earlier handoff in Accounts & sync → External-player results first.", android.widget.Toast.LENGTH_LONG).show()
            return ExternalLaunch.BLOCKED
        }
        val origin = session.origin ?: return ExternalLaunch.BLOCKED
        return Profiles.withActiveProfile(origin.profileId) {
            try {
                withContext(Dispatchers.Main.immediate) { PlaybackService.pauseForProfileSwitch() }
                LibraryStore.quiescePlaybackForProfileSwitch()
                AppGraph.quiesceSourceProgressForProfileSwitch()
                val ticket = externalPlaybackLaunchTicket(origin, LibraryStore.captureWriteTicket())
                    ?: throw StaleAccountScopeException()
                LibraryStore.requireExternalLaunch(ticket, session.anilistId)
                val id = UUID.randomUUID().toString()
                val baseline = LibraryStore.externalLaunchBaseline(ticket, session.anilistId, session.episodeNumber)
                withContext(Dispatchers.IO) { synchronized(receiptLock) {
                    check(pendingResult == null && privateReturn == null && !prefs().contains(KEY_RESULT) && !prefs().contains(KEY_SESSION))
                    save(session.copy(origin = externalPlaybackOrigin(ticket), launchId = id, baseline = baseline))
                } }
                var dispatched = false
                try {
                    LibraryStore.requireExternalLaunch(ticket, session.anilistId)
                    check(baseline == LibraryStore.externalLaunchBaseline(ticket, session.anilistId, session.episodeNumber))
                    withContext(Dispatchers.Main.immediate) {
                        check(launcherOwner.get() === activity && !activity.isDestroyed)
                        bindLauncher(activity, id, null)
                        requireNotNull(launcher).launch(intent)
                        dispatched = true
                    }
                    ExternalLaunch.STARTED
                } catch (error: Exception) {
                    if (!dispatched) withContext(NonCancellable + Dispatchers.IO) { synchronized(receiptLock) { if (load()?.launchId == id) clear() } }
                    throw error
                }
            } finally { withContext(NonCancellable) { LibraryStore.resumePlaybackAfterFailedProfileSwitch() } }
        }
    }

    private fun onResult(launchId: String?, legacy: ExternalPlaybackSession?, data: Intent?) {
        synchronized(receiptLock) {
        val session = load() ?: return
        if (!externalCallbackMatches(launchId, legacy, session)) return
        if (pendingResult != null || prefs().contains(KEY_RESULT)) return
        if (session.privateSession) { clear(); return }
        // Do not retain the Intent, URLs or arbitrary player extras. Before privacy/profile
        // initialization completes, only this in-memory numeric result is admitted.
        val numeric = try { Triple(externalPlayerResultPositionMs(data), externalPlayerResultDurationMs(data), externalPlayerResultCompleted(data)) }
            catch (error: Exception) {
                DiagnosticsLog.event("external_return", "unreadable_payload", mapOf("type" to error.javaClass.simpleName))
                Triple(null, null, false)
            }
        pendingResult = PendingExternalPlaybackResult(session, numeric.first, numeric.second, numeric.third, session.launchId ?: UUID.randomUUID().toString())
        _changes.value += 1
        }
        resumePending()
    }

    /** Called again after a failed startup is retried; no result is consumed on startup failure. */
    fun resumePending() {
        if (!::appContext.isInitialized) return
        scope.launch {
            try {
                AppGraph.awaitApplicationReady(appContext)
                returns.withLock {
                    val selected = synchronized(receiptLock) { pending()?.let { it to fingerprint() } } ?: return@withLock
                    if (com.anilili.data.privacy.IncognitoMode.on) {
                        withContext(Dispatchers.IO) { synchronized(receiptLock) { if (selected.second == fingerprint()) clear() } }
                        return@withLock
                    }
                    // Persist only after the actual privacy owner is loaded. A failed native write
                    // leaves the numeric receipt for retry; never acknowledge before readback.
                    val owned = withContext(Dispatchers.IO) { synchronized(receiptLock) {
                        if (selected.second != fingerprint()) return@synchronized null
                        stable(selected.first).let { it to fingerprint() }
                    } } ?: return@withLock
                    val pending = owned.first; val receipt = owned.second
                    Profiles.withActiveProfile(Profiles.storageProfileId) {
                        val session = pending.session
                        val ticket = externalPlaybackReturnTicket(session.origin, LibraryStore.captureWriteTicket()) ?: return@withActiveProfile
                        val outcome = externalPlaybackOutcome(session, pending.positionMs, pending.durationMs, pending.completed)
                            ?: return@withActiveProfile
                        val result = LibraryStore.applyExternalReturn(pending.write(outcome), ticket)
                        if (result !in setOf(ExternalReturnApply.APPLIED, ExternalReturnApply.ALREADY_APPLIED)) return@withActiveProfile
                        val cleared = withContext(Dispatchers.IO) { synchronized(receiptLock) {
                            if (receipt != fingerprint()) false else { clear(); true }
                        } }
                        if (cleared) forget(pending, ticket)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("External playback return remains pending", error) }
        }
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal suspend fun review(): ExternalReturnReview? {
        check(::appContext.isInitialized)
        val ticket = requireNotNull(LibraryStore.captureWriteTicket())
        LibraryStore.requireOriginalAccount(ticket)
        return returns.withLock {
            val captured = withContext(Dispatchers.IO) { synchronized(receiptLock) {
                val stored = prefs().all
                if (pendingResult == null && privateReturn == null && stored[KEY_SESSION] == null && stored[KEY_RESULT] == null) return@synchronized null
                var unreadable = false
                val read = try { pending() } catch (_: Exception) { unreadable = true; null }
                val pending = if (read != null) {
                    if (read.receiptId != null && runCatching { UUID.fromString(read.receiptId).toString() == read.receiptId }.getOrDefault(false).not()) {
                        unreadable = true; read
                    } else if (!com.anilili.data.privacy.IncognitoMode.on || stored[KEY_RESULT] is String) stable(read) else read
                } else null
                val session = pending?.session ?: load()
                if (session == null) unreadable = true
                ReviewRead(fingerprint(), pending, session, unreadable)
            } } ?: return@withLock null
            val session = captured.session
            val original = session?.origin?.profileId
            val other = original != null && original != ticket.profile
            val removed = other && Profiles.profiles.value.none { it.id == original } && original !in Profiles.removingIds.value
            var unreadable = captured.unreadable
            val outcome = if (session != null && captured.pending != null && !other && !unreadable) {
                externalPlaybackOutcome(session, captured.pending.positionMs, captured.pending.durationMs, captured.pending.completed)
            } else null
            val write = if (outcome != null) try { captured.pending!!.write(outcome) }
                catch (_: IllegalArgumentException) { unreadable = true; null } else null
            val inspected = if (write != null) LibraryStore.inspectExternalReturn(write.animeId, write.episode, write.receiptId, ticket) else null
            LibraryStore.requireOriginalAccount(ticket)
            ExternalReturnReview(ticket, captured.fingerprint, captured.pending, session, inspected?.first, outcome,
                inspected?.second == true, other, removed, unreadable, Profiles.profiles.value.firstOrNull { it.id == ticket.profile }?.name ?: "Guest")
        }
    }

    private class ReviewRead(val fingerprint: String, val pending: PendingExternalPlaybackResult?,
        val session: ExternalPlaybackSession?, val unreadable: Boolean)

    internal suspend fun discard(review: ExternalReturnReview): Boolean = returns.withLock {
        check(review.canDiscard) { "Switch to the original profile before discarding this result" }
        Profiles.withActiveProfile(review.ticket.profile) {
            LibraryStore.requireOriginalAccount(review.ticket)
            val cleared = withContext(Dispatchers.IO) { synchronized(receiptLock) {
                if (review.fingerprint != fingerprint()) false else { clear(); true }
            } }
            if (cleared && review.pending?.receiptId != null) forget(review.pending, review.ticket)
            cleared
        }
    }

    internal suspend fun approve(review: ExternalReturnReview): Boolean = returns.withLock {
        check(review.canApply) { "Review the result and current position again" }
        Profiles.withActiveProfile(review.ticket.profile) {
            LibraryStore.requireOriginalAccount(review.ticket)
            if (synchronized(receiptLock) { review.fingerprint != fingerprint() }) return@withActiveProfile false
            try {
                withContext(Dispatchers.Main.immediate) { PlaybackService.pauseForProfileSwitch() }
                LibraryStore.quiescePlaybackForProfileSwitch()
                AppGraph.quiesceSourceProgressForProfileSwitch()
                LibraryStore.withRestoreDeliveryFence(review.ticket) { ticket ->
                    val pending = requireNotNull(review.pending)
                    val applied = LibraryStore.applyExternalReturn(pending.write(requireNotNull(review.outcome)), ticket, reviewed = true,
                        expected = requireNotNull(review.current))
                    if (applied !in setOf(ExternalReturnApply.APPLIED, ExternalReturnApply.ALREADY_APPLIED)) return@withRestoreDeliveryFence false
                    val cleared = withContext(Dispatchers.IO) { synchronized(receiptLock) {
                        if (review.fingerprint != fingerprint()) false else { clear(); true }
                    } }
                    if (cleared) forget(pending, ticket)
                    cleared
                }
            } finally { withContext(NonCancellable) { LibraryStore.resumePlaybackAfterFailedProfileSwitch() } }
        }
    }

    /** Called inside the existing inactive-profile removal journal; never wait for the returns mutex here. */
    internal fun removeProfile(context: Context, profile: String) = synchronized(receiptLock) {
        val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val values = store.all
        val session = (values[KEY_SESSION] as? String)?.let { runCatching { json.decodeFromString(ExternalPlaybackSession.serializer(), it) }.getOrNull() }
        val pending = (values[KEY_RESULT] as? String)?.let { runCatching { json.decodeFromString(PendingExternalPlaybackResult.serializer(), it) }.getOrNull() }
        val removeSession = session?.origin?.profileId == profile
        val removeResult = pending?.session?.origin?.profileId == profile
        if (removeSession || removeResult) editReceipt(store) {
            if (removeSession) remove(KEY_SESSION)
            if (removeResult) remove(KEY_RESULT)
        }
        if (privateReturn?.origin?.profileId == profile) privateReturn = null
        if (pendingResult?.session?.origin?.profileId == profile) pendingResult = null
        _changes.value += 1
    }

    /** Short critical sections only; no await of lifecycle/provider/native work while holding this lock. */
    private fun fingerprint(): String = trackerSessionKey(listOf(
        pendingResult?.let { json.encodeToString(PendingExternalPlaybackResult.serializer(), it) } ?: prefStamp(KEY_RESULT),
        privateReturn?.let { json.encodeToString(ExternalPlaybackSession.serializer(), it) } ?: prefStamp(KEY_SESSION),
        _changes.value.toString()).joinToString("") { "${it.length}:$it" })

    private fun prefStamp(key: String): String = prefs().all[key]?.let { value ->
        value.javaClass.simpleName + ":" + if (value is Set<*>) value.map { it.toString() }.sorted().joinToString("\u0000") else value.toString()
    }.orEmpty()

    private fun pending(): PendingExternalPlaybackResult? = pendingResult ?: prefs().getString(KEY_RESULT, null)?.let {
        json.decodeFromString(PendingExternalPlaybackResult.serializer(), it)
    }

    private fun stable(pending: PendingExternalPlaybackResult): PendingExternalPlaybackResult {
        val owned = if (pending.receiptId == null) pending.copy(receiptId = UUID.randomUUID().toString()) else pending
        UUID.fromString(requireNotNull(owned.receiptId))
        val raw = json.encodeToString(PendingExternalPlaybackResult.serializer(), owned)
        val changed = prefs().all[KEY_RESULT] != raw
        if (changed) editReceipt(prefs()) { putString(KEY_RESULT, raw) }
        pendingResult = owned
        if (changed) _changes.value += 1
        return owned
    }

    private fun PendingExternalPlaybackResult.write(outcome: ExternalPlaybackOutcome) = LegacyExternalReturn(
        requireNotNull(receiptId), session.anilistId, session.episodeNumber, outcome.positionMs, outcome.durationMs,
        outcome.watched, session.totalEpisodes, session.nextEpisode, session.nextEpisodeTitle, session.baseline)

    private suspend fun forget(pending: PendingExternalPlaybackResult, ticket: LibraryWriteTicket) {
        try { LibraryStore.forgetExternalReturn(requireNotNull(pending.receiptId), ticket) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { DiagnosticsLog.throwable("Handled external receipt cleanup remains unfinished", error) }
    }

    private fun writeStrings(session: String?, result: String?) {
        editReceipt(prefs()) {
            if (session == null) remove(KEY_SESSION) else putString(KEY_SESSION, session)
            if (result == null) remove(KEY_RESULT) else putString(KEY_RESULT, result)
        }
    }

    private fun editReceipt(store: android.content.SharedPreferences, change: android.content.SharedPreferences.Editor.() -> Unit) {
        val before = store.all.filterKeys { it in setOf(KEY_SESSION, KEY_RESULT) }
        if (!store.edit().apply(change).commit()) {
            store.edit().apply {
                remove(KEY_SESSION); remove(KEY_RESULT)
                before.forEach { (key, value) -> when (value) {
                    is String -> putString(key, value); is Int -> putInt(key, value); is Long -> putLong(key, value)
                    is Boolean -> putBoolean(key, value); is Float -> putFloat(key, value)
                    is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
                    else -> Unit
                } }
            }.commit()
            throw java.io.IOException("External-player receipt could not be saved")
        }
    }

    private fun save(session: ExternalPlaybackSession) {
        if (session.privateSession || com.anilili.data.privacy.IncognitoMode.on) {
            clear()
            privateReturn = session.copy(privateSession = true)
            return
        }
        privateReturn = null
        writeStrings(json.encodeToString(ExternalPlaybackSession.serializer(), session), null)
        _changes.value += 1
    }

    private fun load(): ExternalPlaybackSession? = privateReturn ?: (prefs().all[KEY_SESSION] as? String)?.let {
        runCatching { json.decodeFromString(ExternalPlaybackSession.serializer(), it) }.getOrNull()
    }

    private fun clear() {
        writeStrings(null, null)
        privateReturn = null
        pendingResult = null
        _changes.value += 1
    }
}
