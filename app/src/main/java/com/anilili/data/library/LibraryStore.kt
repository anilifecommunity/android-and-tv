package com.anilili.data.library

import android.content.Context
import android.content.SharedPreferences
import com.anilili.data.reminder.ReleaseSyncScheduler
import com.anilili.data.AppGraph
import com.anilili.data.auth.AccountService
import com.anilili.data.auth.AuthManager
import com.anilili.data.model.MediaListEntry
import com.anilili.data.recs.TasteStore
import com.anilili.data.remote.ListProgressSyncWorker
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import com.anilili.data.backup.*
import com.anilili.diagnostics.DiagnosticsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * On-device library: watch history (continue-watching + resume position) and watchlist.
 * Persisted as JSON in SharedPreferences; exposed as StateFlows so the UI reacts. No login.
 */
object LibraryStore {
    private const val KEY_HISTORY = "history"
    private const val KEY_WATCHLIST = "watchlist"
    private const val KEY_REMOTE_STATUSES = "remote_statuses"
    private const val KEY_REMOTE_SCORES = "remote_scores"
    private const val KEY_DISMISSED_REMOTE_HISTORY = "dismissed_remote_history"
    private const val KEY_PENDING_SAVED_SYNC = "pending_saved_sync"
    internal const val MAX_HISTORY = 100
    private const val REMOTE_REFRESH_INTERVAL_MS = 30_000L

    /**
     * How many stalled saves one retry pass pushes. The MAL path spends three requests per title,
     * and AniList is paced against a shared per-minute quota, so a long offline stretch is worked
     * off over a few launches rather than as one burst at startup.
     */
    private const val MAX_SAVED_SYNC_RETRIES_PER_RUN = 40

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context
    @Volatile private var nativeRuntime: LegacyLibraryRuntime? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val playbackWriters = linkedSetOf<LibraryPlaybackWriter>()
    private var playbackSwitchPending = false
    internal fun playbackWriter(failed: (Exception) -> Unit): LibraryPlaybackWriter =
        LibraryPlaybackWriter(playbackScope, captureWriteTicket(),
            { com.anilili.data.privacy.IncognitoMode.on }, failed,
            settled = { playbackWriters.remove(it) }).also {
            if (playbackSwitchPending) it.pauseAdmission()
            playbackWriters.add(it)
        }

    internal suspend fun quiescePlaybackForProfileSwitch() = withContext(Dispatchers.Main.immediate) {
        playbackSwitchPending = true
        val seen = mutableSetOf<LibraryPlaybackWriter>()
        try {
            while (true) {
                val batch = playbackWriters.filter { it !in seen }
                if (batch.isEmpty()) break
                for (writer in batch) { writer.quiesce(); seen.add(writer) }
            }
        } catch (error: Throwable) {
            withContext(kotlinx.coroutines.NonCancellable) { resumePlaybackAfterFailedProfileSwitch() }
            throw error
        }
    }

    internal suspend fun resumePlaybackAfterFailedProfileSwitch() = withContext(Dispatchers.Main.immediate) {
        playbackSwitchPending = false
        playbackWriters.forEach { it.resume() }
        resumePendingProgress()
    }
    private val aniListSyncMutex = Mutex()
    private val accountRequestMutexes = AccountService.entries.associateWith { Mutex() }
    private var remoteRefreshJob: Job? = null
    @Volatile private var lastRemoteRefreshAt = 0L

    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history = _history.asStateFlow()

    private val _watchlist = MutableStateFlow<List<WatchlistEntry>>(emptyList())
    val watchlist = _watchlist.asStateFlow()

    // The profile may have loaded just before a worker confirmed a new episode count.
    // Signal committed primary deliveries only, including progress without a status change.
    private val _primaryProgressRevision = MutableStateFlow(0L)
    internal val primaryProgressRevision = _primaryProgressRevision.asStateFlow()

    private val _remoteStatuses = MutableStateFlow<Map<Int, String>>(emptyMap())
    val remoteStatuses = _remoteStatuses.asStateFlow()

    /** The viewer's own score out of ten for each scored title on the account, from the same reads. */
    private val _remoteScores = MutableStateFlow<Map<Int, Double>>(emptyMap())
    val remoteScores = _remoteScores.asStateFlow()
    private var dismissedRemoteHistory = emptyMap<Int, DismissedRemoteRow>()

    /**
     * Saves whose push to the account failed, in the order they failed.
     *
     * A save made with no signal, or during an AniList outage, used to be logged and forgotten:
     * nothing pushed it afterwards, because the only full push runs at login. The device kept the
     * title and no other device ever heard about it. Retrying is deliberately driven off what is
     * saved *now* rather than off the failed operation, so a save-then-unsave collapses to one
     * correct push instead of replaying both.
     */
    private var pendingSavedSync = emptySet<Int>()

    /**
     * Episode counts from the last account refresh, for the titles it calls CURRENT or REPEATING.
     * A dismissal is stamped with the count at the time, so this is what it is stamped from.
     */
    private var remoteProgress = emptyMap<Int, Int>()

    fun init(context: Context) = init(context, null)

    internal fun init(context: Context, runtime: LegacyLibraryRuntime?) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("miruro_library", Context.MODE_PRIVATE)
        nativeRuntime = runtime
        runtime?.onTrackerChanged = {
            lastRemoteRefreshAt = 0L; remoteProgress = emptyMap()
            CustomListStore.acceptAccountTags(emptyList())
            TasteStore.clearAccount()
        }
        if (runtime != null) {
            _history.value = emptyList(); _watchlist.value = emptyList()
            _remoteStatuses.value = emptyMap(); _remoteScores.value = emptyMap()
            dismissedRemoteHistory = emptyMap(); pendingSavedSync = emptySet(); remoteProgress = emptyMap()
            CustomListStore.init(prefs, runtime); LocalWatchedStore.init(prefs, runtime)
            WatchActivityStore.init(prefs, runtime); TasteStore.init(prefs, persistAccountRatings = false)
            return
        }
        val rawHistory = prefs.getString(KEY_HISTORY, null)
        val storedHistory = seedLegacyWatchedEpisodes(
            decodeList(rawHistory, HistoryEntry.serializer()),
            rawHistory,
        )
        // A list persisted by an older build can already contain a repeat; drop it on the way in.
        val orderedHistory = mergedHistory(storedHistory, emptyList(), MAX_HISTORY)
        _history.value = orderedHistory
        if (orderedHistory != storedHistory) {
            persist(KEY_HISTORY, orderedHistory, HistoryEntry.serializer())
        }
        _watchlist.value = decodeList(prefs.getString(KEY_WATCHLIST, null), WatchlistEntry.serializer())
        _remoteStatuses.value = decodeList(
            prefs.getString(KEY_REMOTE_STATUSES, null),
            RemoteListStatus.serializer(),
        ).associate { it.anilistId to it.status }
        _remoteScores.value = decodeList(
            prefs.getString(KEY_REMOTE_SCORES, null),
            RemoteListScore.serializer(),
        ).associate { it.anilistId to it.score }
        dismissedRemoteHistory = loadDismissedRemoteHistory()
        pendingSavedSync = decodeList(
            prefs.getString(KEY_PENDING_SAVED_SYNC, null),
            Int.serializer(),
        ).toSet()
        CustomListStore.init(prefs)
        LocalWatchedStore.init(prefs)
        WatchActivityStore.init(prefs)
        TasteStore.init(prefs)
    }

    internal fun captureWriteTicket(): LibraryWriteTicket? = nativeRuntime?.capture()

    private fun scheduleWatchNext(entries: List<HistoryEntry> = emptyList(), removed: Collection<Int> = emptyList(),
        clearMissing: Boolean = false, ticket: LibraryWriteTicket? = captureWriteTicket()) {
        val runtime = nativeRuntime
        val profile = ticket?.profile ?: com.anilili.data.profiles.Profiles.storageProfileId
        scope.launch {
            try {
                WatchNextManager.reconcile(appContext, profile, entries, removed, clearMissing) {
                    if (runtime != null) runtime.awaitReady(requireNotNull(ticket))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("TV launcher reconciliation did not finish", error) }
        }
    }

    internal suspend fun requireOriginalAccount(ticket: LibraryWriteTicket) {
        checkNotNull(nativeRuntime).inspect(ticket) { requireAccountScope(requireNotNull(ticket.account)) }
    }

    internal suspend fun reviewLocalWatchedUpload(): LocalWatchedUploadReview? {
        val runtime = requireNotNull(nativeRuntime)
        val ticket = runtime.capture()
        val tracker = requireNotNull(ticket.tracker) { "Connect a list service first" }
        val entries = runtime.inspect(ticket) { legacyLibraryState().watched.filter { it.anilistId > 0 } }
        if (entries.isEmpty()) return null
        val service = LegacyTrackerTarget(tracker.service, tracker.key).service
        val destination = accountRequest(ticket) { com.anilili.data.auth.TrackerAccountVerifier.verify(service) }
        runtime.awaitReady(ticket)
        return LocalWatchedUploadReview(ticket, entries.take(40), (entries.size - 40).coerceAtLeast(0), destination)
    }

    internal suspend fun approveLocalWatchedUpload(review: LocalWatchedUploadReview) {
        review.destination.requireCurrent()
        val tracker = requireNotNull(review.ticket.tracker)
        check(review.destination.target == LegacyTrackerTarget(tracker.service, tracker.key))
        requireNotNull(nativeRuntime).mutate(review.ticket) { account ->
            review.destination.requireCurrent()
            approveLocalWatchedUpload(account, review.destination.target, review.entries)
            recordVerifiedTrackerAccount(account, review.destination.target, review.destination.accountHash)
        }
        LocalWatchedStore.retryApprovedUploads()
    }

    internal suspend fun requireExternalLaunch(ticket: LibraryWriteTicket, animeId: Int) {
        checkNotNull(nativeRuntime).inspect(ticket) { requirePhysicalProgress(ticket.physical, com.anilili.data.model.legacyAndroidAnimeRef(animeId).target) }
    }

    internal suspend fun externalLaunchBaseline(ticket: LibraryWriteTicket, animeId: Int, episode: Double): ExternalProgressBaseline =
        checkNotNull(nativeRuntime).inspect(ticket) {
            requirePhysicalProgress(ticket.physical, com.anilili.data.model.legacyAndroidAnimeRef(animeId).target)
            externalReturnSnapshot(animeId, episode).baseline()
        }

    internal suspend fun inspectExternalReturn(id: Int, episode: Double, receiptId: String, ticket: LibraryWriteTicket): Pair<LegacyExternalSnapshot, Boolean> =
        checkNotNull(nativeRuntime).inspect(ticket) { externalReturnSnapshot(id, episode) to externalReturnApplied(receiptId) }

    internal suspend fun applyExternalReturn(result: LegacyExternalReturn, ticket: LibraryWriteTicket,
        reviewed: Boolean = false, expected: LegacyExternalSnapshot? = null): ExternalReturnApply {
        val runtime = checkNotNull(nativeRuntime)
        val targets = if (reviewed) emptyList() else progressTargets(ticket)
        val service = ticket.tracker?.service
        val applied = runtime.mutate(ticket, onCommitted = { runtime.publishPhysicalProgress(it.second) }) { account ->
            applyLegacyExternalReturn(account, result, ticket.physical, reviewed, expected, markLocally = reviewed || service == null,
                dismissal = if (service == null) null else DismissedRemoteRow(result.animeId, remoteProgress[result.animeId]),
                queueSavedSync = !reviewed && service != null && SettingsStore.syncSavedToAniList.value,
                targets = targets, threshold = SettingsStore.watchedThresholdPercent.value, preferDub = SettingsStore.preferDub.value) to physicalProgressOrigin()
        }.first
        if (applied == ExternalReturnApply.APPLIED) {
            if (!reviewed) resumePendingProgress(ticket)
            val row = historyFor(result.animeId)
            scheduleWatchNext(entries = listOfNotNull(row), removed = if (row == null) listOf(result.animeId) else emptyList(), ticket = ticket)
        }
        return applied
    }

    internal suspend fun forgetExternalReturn(receiptId: String, ticket: LibraryWriteTicket) {
        checkNotNull(nativeRuntime).mutate(ticket) { account -> forgetExternalReturn(account, receiptId) }
    }

    internal suspend fun exportBackup(ticket: LibraryWriteTicket): MediaBackup =
        checkNotNull(nativeRuntime).inspect(ticket) { exportMediaBackup(accountScope()) }

    internal suspend fun previewBackup(media: PreparedMediaBackup, policy: BackupTitlePolicy, ticket: LibraryWriteTicket): PreparedMediaRestore =
        checkNotNull(nativeRuntime).inspect(ticket) { prepareMediaRestore(accountScope(), media, policy) }

    internal suspend fun restoreBackup(plan: PreparedMediaRestore, ticket: LibraryWriteTicket): Int {
        val runtime = checkNotNull(nativeRuntime)
        return runtime.mutate(ticket, onCommitted = { runtime.publishPhysicalProgress(it.second) }) {
            applyMediaRestore(plan) to physicalProgressOrigin()
        }.first
    }

    /** Stable lock order: AniList, MAL, Simkl POST admission, then short native transactions. */
    internal suspend fun <T> withRestoreDeliveryFence(ticket: LibraryWriteTicket, action: suspend (LibraryWriteTicket) -> T): T {
        val runtime = checkNotNull(nativeRuntime)
        runtime.awaitReady(ticket)
        return accountRequestMutexes.getValue(AccountService.ANILIST).withLock {
            accountRequestMutexes.getValue(AccountService.MAL).withLock {
                com.anilili.data.remote.SimklClient.withDeliveryFence {
                    runtime.awaitReady(ticket)
                    runtime.changeTracker { }
                    val fresh = runtime.capture()
                    check(fresh.account == ticket.account && fresh.tracker == ticket.tracker)
                    action(fresh)
                }
            }
        }
    }

    internal suspend fun queueRestoredTrackerChoices(plan: PreparedMediaRestore, tracker: com.anilili.data.auth.TrackerSession) {
        val runtime = checkNotNull(nativeRuntime)
        val ticket = runtime.capture()
        check(ticket.account == plan.account && ticket.tracker == tracker)
        tracker.requireCurrent()
        runtime.mutate(ticket) { account ->
            tracker.requireCurrent()
            queueRestoredTrackerChoices(account, plan, SettingsStore.syncSavedToAniList.value)
        }
        retryPendingSavedSync()
    }

    internal suspend fun <T> accountRequest(ticket: LibraryWriteTicket? = captureWriteTicket(),
        targetSession: com.anilili.data.auth.TrackerSession? = null, deliveryGuard: () -> Unit = {}, action: suspend () -> T): T {
        val runtime = nativeRuntime
        val captured = ticket ?: runtime?.capture()
        if (runtime != null) runtime.awaitReady(requireNotNull(captured))
        val tracker = targetSession ?: if (captured == null) AccountService.captureSession() else captured.tracker
        tracker?.requireCurrent()
        suspend fun request(): T {
            // Admission can change while this request waits for the provider's mutex. A stable
            // credential identity alone does not authorize an old native-generation callback.
            if (runtime != null) runtime.awaitReady(requireNotNull(captured))
            val result = withContext(LibraryRequestContext(captured)) { com.anilili.data.auth.withTrackerSession(tracker, deliveryGuard, action) }
            if (runtime != null) runtime.awaitReady(requireNotNull(captured))
            return result
        }
        return if (tracker == null) request()
        else accountRequestMutexes.getValue(tracker.service).withLock { request() }
    }

    /** Serialize an explicit count correction with workers for this account. A failed request
     * leaves the old queue intact. Completions during the network call keep their own event IDs. */
    internal suspend fun correctEpisodeCount(animeId: Int, ticket: LibraryWriteTicket?, save: suspend () -> Unit) {
        val runtime = nativeRuntime
        val captured = ticket ?: runtime?.capture()
        accountRequest(captured) {
            if (runtime == null || captured == null) return@accountRequest save()
            val tracker = checkNotNull(captured.tracker)
            val target = LegacyTrackerTarget(tracker.service, tracker.key)
            val older = runtime.inspect(captured) { progressForTitle(target, animeId) }
            save()
            if (older.isNotEmpty()) runtime.mutate(captured) { account ->
                older.forEach { acknowledgeLegacyProgress(account, it) }
            }
        }
    }

    /** Credential publication and native tracker cleanup share one admission barrier. */
    internal suspend fun <T> changeTracker(requeueDeviceLists: Boolean = true, action: suspend () -> T): T {
        remoteRefreshJob?.cancel(); remoteRefreshJob = null
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) {
            val result = action()
            clearRemoteLibrary()
            result
        }
        val seeded = _history.value.filter { it.fromRemote }.map { it.anilistId }
        val result = runtime.changeTracker(requeueDeviceLists, action)
        scheduleWatchNext(removed = seeded, ticket = runtime.capture())
        return result
    }

    /** Called by the single runtime only after disk commit; no facade writes independently. */
    internal fun acceptCommitted(state: LegacyLibraryState) {
        _history.value = state.history; _watchlist.value = state.watchlist
        TasteStore.acceptCommitted(state)
        _remoteStatuses.value = state.remoteStatuses.associate { it.anilistId to it.status }
        _remoteScores.value = state.remoteScores.associate { it.anilistId to it.score }
        dismissedRemoteHistory = state.dismissals.associateBy(DismissedRemoteRow::anilistId)
        pendingSavedSync = state.pendingSavedSync.toSet()
        CustomListStore.acceptCommitted(state); LocalWatchedStore.acceptCommitted(state)
        WatchActivityStore.acceptCommitted(state)
    }

    /**
     * Dismissals were a StringSet of bare ids before they carried the account's progress. Reading
     * the old shape leaves [DismissedRemoteRow.progressAtDismissal] null, which the next refresh
     * fills in from the account — so an upgrade keeps every dismissal the viewer had rather than
     * lapsing them all at once.
     */
    private fun loadDismissedRemoteHistory(): Map<Int, DismissedRemoteRow> {
        // Both accessors throw ClassCastException when the key holds the other type, and on an
        // install written by an older build it holds the StringSet, so each attempt is guarded.
        val encoded = runCatching { prefs.getString(KEY_DISMISSED_REMOTE_HISTORY, null) }.getOrNull()
        if (encoded != null) {
            return decodeList(encoded, DismissedRemoteRow.serializer())
                .associateBy(DismissedRemoteRow::anilistId)
        }
        return runCatching { prefs.getStringSet(KEY_DISMISSED_REMOTE_HISTORY, emptySet()) }
            .getOrNull()
            .orEmpty()
            .mapNotNull(String::toIntOrNull)
            .associateWith { DismissedRemoteRow(anilistId = it) }
    }

    // ---- history ----

    /** Insert/replace the anime's record (keeps one per anime, most-recent first). */
    suspend fun upsertHistory(entry: HistoryEntry, automatic: Boolean = false, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { upsertHistoryLegacy(entry, automatic) }
        val origin = ticket ?: runtime.capture()
        val privateSession = com.anilili.data.privacy.IncognitoMode.on
        suspend fun write(captured: LibraryWriteTicket) = captured to runtime.mutate(captured) { account ->
            if (automatic && !entry.fromRemote) requirePhysicalProgress(captured.physical, com.anilili.data.model.legacyAndroidAnimeRef(entry.anilistId).target)
            upsertLegacyHistory(account, entry, automatic, privateSession)
        }
        val (captured, changed) = if (automatic && !entry.fromRemote) runtime.withPhysicalTicket(origin, ::write) else write(origin)
        if (changed) historyFor(entry.anilistId)?.let { scheduleWatchNext(entries = listOf(it), ticket = captured) }
    }

    private fun upsertHistoryLegacy(entry: HistoryEntry, automatic: Boolean = false) {
        if (automatic && com.anilili.data.privacy.IncognitoMode.on) return
        if (entry.anilistId in dismissedRemoteHistory) {
            dismissedRemoteHistory = dismissedRemoteHistory - entry.anilistId
            persistDismissedRemoteHistory()
        }
        val stamped = entry.copy(updatedAt = System.currentTimeMillis())
        val updated = sortHistoryLatestFirst(
            buildList {
                add(stamped)
                addAll(_history.value.filter { it.anilistId != entry.anilistId })
            },
        ).take(MAX_HISTORY)
        _history.value = updated
        persist(KEY_HISTORY, updated, HistoryEntry.serializer())
        // TV launchers surface in-progress titles in their Continue Watching row; publishing is
        // throttled inside the manager and a no-op off Android TV.
        scheduleWatchNext(entries = listOf(stamped))
    }

    /**
     * Record a playback clock against the episode it actually belongs to.
     *
     * This used to ignore anything but the episode the row points at, which is why a half-watched
     * episode restarted from zero the moment the viewer played a different one in the same series
     * or the row advanced past the watched threshold. [HistoryEntry.withEpisodeProgress] keeps the
     * clock per episode and still refuses a late callback for one already counted as watched, which
     * is what the old episode check was really guarding against.
     */
    suspend fun updateProgress(anilistId: Int, episodeNumber: Double, positionMs: Long, durationMs: Long, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime != null) {
            val origin = ticket ?: runtime.capture()
            val (captured, changed) = runtime.withPhysicalTicket(origin) { current ->
                current to runtime.checkpoint(anilistId, episodeNumber, positionMs, durationMs, com.anilili.data.privacy.IncognitoMode.on, current)
            }
            if (changed) historyFor(anilistId)?.let { scheduleWatchNext(entries = listOf(it), ticket = captured) }
            return
        }
        withContext(Dispatchers.IO) { updateProgressLegacy(anilistId, episodeNumber, positionMs, durationMs) }
    }

    private fun updateProgressLegacy(anilistId: Int, episodeNumber: Double, positionMs: Long, durationMs: Long) {
        if (com.anilili.data.privacy.IncognitoMode.on) return
        val existing = _history.value.firstOrNull { it.anilistId == anilistId } ?: return
        val updated = existing.withEpisodeProgress(episodeNumber, positionMs, durationMs)
        if (updated == existing) return
        upsertHistoryLegacy(updated)
    }

    /**
     * Advance the local Continue Watching row as soon as playback counts an episode as watched.
     * This is intentionally independent from account sync: local history remains correct even
     * while offline, logged out, or when a remote service rejects an update.
     *
     * A [seriesCompleted] episode also marks the title watched when nobody is signed in, which is
     * what the account's progress sync does for a viewer who is ([LocalWatchedStore.markFinished]).
     * [totalEpisodes] is the series' length, recorded so the account gets the full count later.
     * Returns whether this change is a new or final completion eligible for tracker delivery.
     */
    suspend fun markEpisodeWatched(
        anilistId: Int,
        watchedEpisode: Double,
        nextEpisode: Double?,
        nextEpisodeTitle: String?,
        seriesCompleted: Boolean,
        totalEpisodes: Int? = null,
        ticket: LibraryWriteTicket? = null,
        playbackClock: EpisodeResume? = null,
    ): Boolean {
        val runtime = nativeRuntime
        if (runtime != null) {
            val origin = ticket ?: runtime.capture()
            val (captured, result) = runtime.withPhysicalTicket(origin) { captured ->
            val service = AccountService.active
            val queueSaved = service != null && SettingsStore.syncSavedToAniList.value
            val privateSession = com.anilili.data.privacy.IncognitoMode.on
            val targets = progressTargets(captured)
            val threshold = SettingsStore.watchedThresholdPercent.value
            val result = runtime.mutate(captured) { account ->
                requirePhysicalProgress(captured.physical, com.anilili.data.model.legacyAndroidAnimeRef(anilistId).target)
                completeLegacyEpisode(account, anilistId, watchedEpisode,
                nextEpisode, nextEpisodeTitle, seriesCompleted, totalEpisodes, privateSession, service == null,
                if (service == null) null else DismissedRemoteRow(anilistId, remoteProgress[anilistId]), queueSaved,
                deliveryTargets = targets, deliveryThresholdPercent = threshold, playbackClock = playbackClock) }
            captured to result
            }
            if (result == LegacyCompletionResult.COMPLETED) resumePendingProgress(captured)
            if (result != LegacyCompletionResult.IGNORED) {
                val row = historyFor(anilistId)
                scope.launch {
                    try {
                        runtime.awaitReady(captured)
                        scheduleWatchNext(entries = listOfNotNull(row), removed = if (row == null) listOf(anilistId) else emptyList(), ticket = captured)
                        if (seriesCompleted) { ReleaseSyncScheduler.runNow(appContext); retryPendingSavedSync() }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) { DiagnosticsLog.throwable("Episode completion follow-up failed", error) }
                }
            }
            return result == LegacyCompletionResult.COMPLETED
        }
        return withContext(Dispatchers.IO) { markEpisodeWatchedLegacy(anilistId, watchedEpisode, nextEpisode, nextEpisodeTitle, seriesCompleted, totalEpisodes) }
    }

    private fun markEpisodeWatchedLegacy(anilistId: Int, watchedEpisode: Double, nextEpisode: Double?, nextEpisodeTitle: String?,
        seriesCompleted: Boolean, totalEpisodes: Int?): Boolean {
        if (com.anilili.data.privacy.IncognitoMode.on) return false
        val existing = historyFor(anilistId) ?: return false
        if (existing.episodeNumber != watchedEpisode) return false
        if (seriesCompleted) LocalWatchedStore.markFinished(anilistId, existing.title, existing.cover, totalEpisodes)
        val updated = historyAfterEpisodeWatched(
            existing = existing,
            watchedEpisode = watchedEpisode,
            nextEpisode = nextEpisode,
            nextEpisodeTitle = nextEpisodeTitle,
            seriesCompleted = seriesCompleted,
        )
        if (updated == existing) return false
        // A caught-up row can advance when a next episode becomes available even though this one
        // was already watched. The activity log also checks the old watched set before counting.
        WatchActivityStore.recordEpisode(existing, watchedEpisode)
        if (updated == null) {
            DiagnosticsLog.event(
                "Continue Watching completed id=$anilistId episode=${existing.episodeLabel}",
            )
            // Prevent a still-stale remote CURRENT record from immediately recreating the row.
            removeHistoryLegacy(anilistId, dismissRemoteSeed = AccountService.active != null)
        } else {
            DiagnosticsLog.event(
                "Continue Watching advanced id=$anilistId from=${existing.episodeLabel} " +
                    "to=${updated.episodeLabel}",
            )
            upsertHistoryLegacy(updated)
        }
        return seriesCompleted || !existing.isEpisodeWatched(watchedEpisode)
    }

    /**
     * Persist progress delivery across navigation, process death, and lost connectivity — to the
     * signed-in list service, and to Simkl when that is connected beside it (or instead of one).
     */
    fun enqueueProgressSync(anilistId: Int, progress: Int, totalEpisodes: Int?, automatic: Boolean = false) {
        if (automatic && com.anilili.data.privacy.IncognitoMode.on) return
        if (nativeRuntime != null) resumePendingProgress()
        else if (AccountService.active != null) {
            ListProgressSyncWorker.enqueue(appContext, anilistId, progress, totalEpisodes)
        }
        if (nativeRuntime == null) com.anilili.data.remote.SimklTracker.progress(anilistId, progress)
    }

    /**
     * Mark one episode watched or unwatched by hand, from the detail screen's episode list.
     *
     * The change is local only — remote delivery, when wanted, is the caller's
     * [enqueueProgressSync]. A title with no row yet gets a minimal one pointing at the toggled
     * episode: without a row the mark would be invisible everywhere, since every episode picker
     * reads watched state from here. Unmarking a title with no row is a no-op.
     *
     * [airedEpisodes] is the season's playable list, and lets the mark move the row the way
     * finishing the episode would — see [historyAfterEpisodeToggled].
     */
    suspend fun setEpisodeWatched(
        anilistId: Int,
        episodeNumber: Double,
        watched: Boolean,
        title: String? = null,
        cover: String? = null,
        airedEpisodes: List<EpisodeStop> = emptyList(),
        totalEpisodes: Int? = null,
        ticket: LibraryWriteTicket? = null,
    ) {
        val runtime = nativeRuntime
        if (runtime != null) {
            val captured = ticket ?: runtime.capture()
            val service = AccountService.active
            val queueSaved = service != null && SettingsStore.syncSavedToAniList.value
            val preferDub = SettingsStore.preferDub.value
            val targets = progressTargets(captured, respectPreferences = watched)
            runtime.mutate(captured) { account -> editLegacyEpisode(account, anilistId, episodeNumber,
                watched, title, cover, preferDub, airedEpisodes, totalEpisodes, service == null, queueSaved, targets) }
            if (watched) resumePendingProgress(captured)
            return
        }
        withContext(Dispatchers.IO) { setEpisodeWatchedLegacy(anilistId, episodeNumber, watched, title, cover, airedEpisodes, totalEpisodes) }
    }

    private fun setEpisodeWatchedLegacy(anilistId: Int, episodeNumber: Double, watched: Boolean, title: String?, cover: String?,
        airedEpisodes: List<EpisodeStop>, totalEpisodes: Int?) {
        val existing = historyFor(anilistId)
        if (existing == null) {
            if (!watched || title == null) return
            // Built on the marked episode unmarked, so the mark itself goes through the same rule as
            // on an existing row and the new row lands on the next episode rather than this one.
            val seed = HistoryEntry(
                anilistId = anilistId,
                title = title,
                cover = cover,
                episodeNumber = episodeNumber,
                provider = AUTO_PROVIDER,
                category = if (SettingsStore.preferDub.value) "dub" else "sub",
            )
            val created = historyAfterEpisodeToggled(seed, episodeNumber, true, airedEpisodes) ?: return
            upsertHistoryLegacy(created)
            if (finishesSeries(maxOf(created.furthestWatchedEpisode() ?: episodeNumber, episodeNumber).toInt(), totalEpisodes)) {
                LocalWatchedStore.markFinished(anilistId, created.title, created.cover, totalEpisodes)
            }
            DiagnosticsLog.event(
                "Episode marked watched id=$anilistId episode=${episodeKey(episodeNumber)} " +
                    "(new row on ${created.episodeLabel})",
            )
            return
        }
        val updated = historyAfterEpisodeToggled(existing, episodeNumber, watched, airedEpisodes) ?: return
        DiagnosticsLog.event(
            "Episode marked ${if (watched) "watched" else "unwatched"} " +
                "id=$anilistId episode=${episodeKey(episodeNumber)}" +
                if (updated.episodeNumber != existing.episodeNumber) {
                    " row ${existing.episodeLabel}->${updated.episodeLabel}"
                } else {
                    ""
                },
        )
        upsertHistoryLegacy(updated)
        if (watched && finishesSeries(maxOf(updated.furthestWatchedEpisode() ?: episodeNumber, episodeNumber).toInt(), totalEpisodes)) {
            LocalWatchedStore.markFinished(anilistId, updated.title, updated.cover, totalEpisodes)
        }
    }

    /**
     * Whether a finished episode of this title should reach the signed-in list service at all.
     *
     * Every player asks the same three questions, so they live here rather than in each screen —
     * the offline player was missing them, and with them the sync call itself.
     *
     * Catalogue-native entries (hanime, One Pace) carry a negative, app-owned id. Posting one to
     * AniList or MAL would be a request about somebody else's anime, so they never sync — the same
     * rule the Save button applies in [toggleWatchlist].
     *
     * Simkl counts as somewhere to send it: it tracks beside AniList or MyAnimeList, or alone.
     */
    fun canSyncProgress(anilistId: Int): Boolean =
        (AccountService.active != null || com.anilili.data.auth.SimklAuthManager.isLoggedIn) &&
            !com.anilili.data.remote.isCatalogueNativeMediaId(anilistId) &&
            SettingsStore.autoSyncAniList.value

    internal val usesNativeProgress: Boolean get() = nativeRuntime != null

    private fun progressTargets(ticket: LibraryWriteTicket, respectPreferences: Boolean = true): List<LegacyTrackerTarget> {
        if (respectPreferences && !SettingsStore.autoSyncAniList.value) return emptyList()
        return buildList {
            AccountService.connectedSessions().filter { !respectPreferences || SettingsStore.completionEnabled(it.service) }
                .forEach { add(LegacyTrackerTarget(it.service, it.key)) }
            com.anilili.data.auth.SimklAuthManager.session()?.takeIf { it.profile == ticket.profile }?.let {
                add(LegacyTrackerTarget(LegacyProgressService.SIMKL, it.key))
            }
        }
    }

    /** Also called by startup/foreground recovery: WorkManager only wakes an already durable event. */
    internal fun resumePendingProgress(ticket: LibraryWriteTicket? = captureWriteTicket()) {
        resumePendingSimklIntents(ticket)
        val runtime = nativeRuntime ?: return
        val captured = ticket ?: runtime.capture()
        scope.launch {
            try {
                SettingsStore.awaitLoaded()
                if (!SettingsStore.autoSyncAniList.value) return@launch
                val simkl = com.anilili.data.auth.SimklAuthManager.session()
                val origin = simkl?.let { com.anilili.data.remote.SimklWorkOrigin.forTicket(captured, it) }
                val targets = progressTargets(captured)
                val pending = runtime.inspect(captured) { targets.flatMap { pendingLegacyProgress(it) } }
                for (delivery in pending) {
                    if (delivery.target.service == LegacyProgressService.SIMKL) {
                        if (origin != null && delivery.target.identity == origin.loginKey)
                            com.anilili.data.remote.SimklSyncWorker.enqueueEvent(appContext, origin, delivery)
                    } else ListProgressSyncWorker.enqueueEvent(appContext, captured.profile, delivery)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Pending progress scheduling failed", error) }
        }
    }

    internal suspend fun queuedProgress(eventId: String, ticket: LibraryWriteTicket,
        targetSession: com.anilili.data.auth.TrackerSession? = ticket.tracker): LegacyProgressDelivery? {
        val tracker = targetSession ?: return null
        return requireNotNull(nativeRuntime).inspect(ticket) {
            tracker.requireCurrent(); legacyProgressDelivery(eventId, LegacyTrackerTarget(tracker.service, tracker.key))
        }
    }

    internal suspend fun retainProgress(delivery: LegacyProgressDelivery, ticket: LibraryWriteTicket,
        state: LegacyDeliveryState = LegacyDeliveryState.PENDING) {
        val tracker = kotlinx.coroutines.currentCoroutineContext()[com.anilili.data.auth.TrackerRequestContext]?.session ?: ticket.tracker
        require(delivery.target.service.listService == tracker?.service && delivery.target.identity == tracker?.key)
        requireNotNull(nativeRuntime).mutate(ticket) { account ->
            requireNotNull(tracker).requireCurrent(); retryLegacyProgress(account, delivery, state)
        }
    }

    /** Simkl has its own target authority. Primary-list reconnects cannot consume or block its ACK. */
    internal suspend fun verifyPhysicalOwner(ticket: LibraryWriteTicket) {
        val runtime = requireNotNull(nativeRuntime)
        runtime.withPhysicalTicket(ticket) { current -> runtime.inspect(current) { Unit } }
    }

    internal suspend fun queuedSimklProgress(eventId: String, identity: String, ticket: LibraryWriteTicket): LegacyProgressDelivery? {
        val runtime = requireNotNull(nativeRuntime)
        return runtime.withPhysicalTicket(ticket) { current -> runtime.inspect(current) {
            legacyProgressDelivery(eventId, LegacyTrackerTarget(LegacyProgressService.SIMKL, identity))
        } }
    }

    internal suspend fun settleSimklProgress(delivery: LegacyProgressDelivery, ticket: LibraryWriteTicket,
        retryState: LegacyDeliveryState? = null): Boolean {
        require(delivery.target.service == LegacyProgressService.SIMKL)
        val runtime = requireNotNull(nativeRuntime)
        return runtime.withPhysicalTicket(ticket) { current -> runtime.mutate(current) { account ->
            if (retryState == null) acknowledgeLegacyProgress(account, delivery)
            else retryLegacyProgress(account, delivery, retryState)
        } }
    }

    /** Persist before a primary-provider side effect; failure leaves a blocked, reviewable choice. */
    internal suspend fun prepareSimklIntent(animeId: Int, operation: String, value: String): PreparedTrackerIntent? {
        val runtime = nativeRuntime ?: return null
        if (animeId <= 0) return null
        val ticket = kotlinx.coroutines.currentCoroutineContext()[LibraryRequestContext]?.ticket ?: runtime.capture()
        val trackerContext = kotlinx.coroutines.currentCoroutineContext()[com.anilili.data.auth.TrackerRequestContext]
        if (trackerContext != null && trackerContext.session != ticket.tracker) throw StaleAccountScopeException()
        val simkl = com.anilili.data.auth.SimklAuthManager.session()?.takeIf { it.profile == ticket.profile } ?: return null
        simkl.requireCurrent()
        val intent = runtime.mutate(ticket) { account -> queueLegacyTrackerIntent(account, animeId,
            LegacyTrackerTarget(LegacyProgressService.SIMKL, simkl.key), operation, value, prepared = true) }
        return PreparedTrackerIntent(ticket, intent)
    }

    internal suspend fun activateSimklIntent(prepared: PreparedTrackerIntent?) {
        if (prepared == null) return
        val activated = requireNotNull(nativeRuntime).mutate(prepared.ticket) { account ->
            if (!changeLegacyTrackerIntent(account, prepared.intent, LegacyIntentState.PENDING)) false
            else {
                cancelLegacyProgress(account, prepared.intent.target, prepared.intent.animeId)
                true
            }
        }
        if (activated) resumePendingSimklIntents(prepared.ticket)
    }

    internal suspend fun queuedSimklIntent(id: String, identity: String, ticket: LibraryWriteTicket): LegacyTrackerIntent? {
        val runtime = requireNotNull(nativeRuntime)
        return runtime.withPhysicalTicket(ticket) { current -> runtime.inspect(current) {
            legacyTrackerIntent(id, LegacyTrackerTarget(LegacyProgressService.SIMKL, identity))
        } }
    }

    internal suspend fun settleSimklIntent(intent: LegacyTrackerIntent, ticket: LibraryWriteTicket,
        state: LegacyIntentState? = null): Boolean {
        require(intent.target.service == LegacyProgressService.SIMKL)
        val runtime = requireNotNull(nativeRuntime)
        return runtime.withPhysicalTicket(ticket) { current -> runtime.mutate(current) { account ->
            changeLegacyTrackerIntent(account, intent, state, attempt = state != null)
        } }
    }

    internal fun resumePendingSimklIntents(ticket: LibraryWriteTicket? = captureWriteTicket()) {
        val runtime = nativeRuntime ?: return
        val captured = ticket ?: runtime.capture()
        scope.launch {
            try {
                SettingsStore.awaitLoaded()
                val simkl = com.anilili.data.auth.SimklAuthManager.session() ?: return@launch
                val origin = com.anilili.data.remote.SimklWorkOrigin.forTicket(captured, simkl) ?: return@launch
                val pending = runtime.inspect(captured) {
                    pendingLegacyTrackerIntents(LegacyTrackerTarget(LegacyProgressService.SIMKL, simkl.key))
                }
                pending.filter { it.operation != "saved" || SettingsStore.syncSavedToAniList.value }.forEach {
                    com.anilili.data.remote.SimklSyncWorker.enqueueIntent(appContext, origin, it)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Pending tracker choices could not be scheduled", error) }
        }
    }

    /** An explicit retry replaces just this wakeup's backoff; the native row remains its owner. */
    internal suspend fun retryTrackerReviewItem(item: TrackerReviewItem, ticket: LibraryWriteTicket) {
        when (item) {
            is TrackerReviewItem.Episode -> if (item.delivery.target.service == LegacyProgressService.SIMKL) {
                val session = com.anilili.data.auth.SimklAuthManager.session() ?: return
                if (session.key != item.delivery.target.identity) return
                val origin = com.anilili.data.remote.SimklWorkOrigin.forTicket(ticket, session) ?: return
                val delivery = queuedSimklProgress(item.delivery.event.id, session.key, ticket) ?: return
                com.anilili.data.remote.SimklSyncWorker.enqueueEvent(appContext, origin, delivery, replace = true)
            } else {
                val target = item.delivery.target
                val session = target.service.listService?.let { AccountService.captureSession(it) } ?: return
                if (session.key != target.identity) return
                val delivery = queuedProgress(item.delivery.event.id, ticket, session) ?: return
                ListProgressSyncWorker.enqueueEvent(appContext, ticket.profile, delivery, replace = true)
            }
            is TrackerReviewItem.Choice -> {
                val session = com.anilili.data.auth.SimklAuthManager.session() ?: return
                if (session.key != item.intent.target.identity) return
                val origin = com.anilili.data.remote.SimklWorkOrigin.forTicket(ticket, session) ?: return
                val intent = queuedSimklIntent(item.intent.id, session.key, ticket) ?: return
                com.anilili.data.remote.SimklSyncWorker.enqueueIntent(appContext, origin, intent, replace = true)
            }
            is TrackerReviewItem.Older -> error("Older updates require explicit account review")
        }
    }

    fun historyFor(anilistId: Int): HistoryEntry? = _history.value.firstOrNull { it.anilistId == anilistId }

    /**
     * Remove one Continue Watching row. With [dismissRemoteSeed], account sync cannot immediately
     * recreate it; actually playing the title again clears that dismissal.
     */
    suspend fun removeHistory(anilistId: Int, dismissRemoteSeed: Boolean = true, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { removeHistoryLegacy(anilistId, dismissRemoteSeed) }
        val dismiss = dismissRemoteSeed && AccountService.active != null
        val removed = runtime.mutate(ticket ?: runtime.capture()) { account ->
            removeLegacyHistory(account, setOf(anilistId), if (dismiss) mapOf(anilistId to remoteProgress[anilistId]) else emptyMap())
        }
        scheduleWatchNext(removed = removed, ticket = ticket ?: runtime.capture())
    }

    private fun removeHistoryLegacy(anilistId: Int, dismissRemoteSeed: Boolean) {
        val updated = _history.value.filter { it.anilistId != anilistId }
        if (updated == _history.value) return
        val dismissals = if (dismissRemoteSeed && AccountService.active != null) dismissedRemoteHistory +
            (anilistId to DismissedRemoteRow(anilistId, remoteProgress[anilistId])) else dismissedRemoteHistory
        commitHistoryAndDismissals(updated, dismissals)
        scheduleWatchNext(removed = listOf(anilistId))
    }

    suspend fun clearHistory(ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime != null) {
            val dismiss = AccountService.active != null
            runtime.mutate(ticket ?: runtime.capture()) { account ->
                val ids = legacyLibraryState().history.map { it.anilistId }.toSet()
                removeLegacyHistory(account, ids, if (dismiss) ids.associateWith { remoteProgress[it] } else emptyMap())
            }
        } else withContext(Dispatchers.IO) {
            val dismissals = if (AccountService.active != null) dismissedRemoteHistory + _history.value.associate { row ->
                row.anilistId to DismissedRemoteRow(row.anilistId, remoteProgress[row.anilistId])
            } else dismissedRemoteHistory
            commitHistoryAndDismissals(emptyList(), dismissals)
        }
        scheduleWatchNext(clearMissing = true, ticket = ticket ?: captureWriteTicket())
    }

    private fun commitHistoryAndDismissals(history: List<HistoryEntry>, dismissals: Map<Int, DismissedRemoteRow>) {
        check(nativeRuntime == null) { "Native history belongs to the shared library transaction" }
        val committed = prefs.edit()
            .putString(KEY_HISTORY, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(HistoryEntry.serializer()), history))
            .putString(KEY_DISMISSED_REMOTE_HISTORY, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(DismissedRemoteRow.serializer()), dismissals.values.toList()))
            .commit()
        if (!committed) throw java.io.IOException("History could not be saved")
        dismissedRemoteHistory = dismissals; _history.value = history
    }

    /**
     * Merge Continue Watching rows from a device backup, and report how many rows it changed.
     *
     * A restore adds to this device rather than replacing it, and where both devices know a title
     * the newer record wins — [mergedHistory] already resolves that by [HistoryEntry.updatedAt],
     * which is the same rule account sync uses. Restoring a backup taken before this evening's
     * viewing therefore cannot rewind anything watched since.
     *
     * The launcher's own Continue Watching row is left alone: publishing a hundred titles at once
     * is not what that row is for, and the next episode actually played republishes normally.
     *
     * A restored row's watched episodes are taken as written. They used to be back-filled the way
     * [seedLegacyWatchedEpisodes] does it for rows read off this device's own disk, but that guess
     * needs the stored JSON to tell a pre-v0.1.56 row from an accurate empty one, and a backup
     * document arrives here already decoded. Guessing without it marks episodes watched that the
     * other device knew were not.
     */
    suspend fun restoreHistory(entries: List<HistoryEntry>, ticket: LibraryWriteTicket? = null): Int {
        val runtime = nativeRuntime
        if (runtime != null) return runtime.mutate(ticket ?: runtime.capture()) { account -> restoreLegacyHistory(account, entries) }
        return withContext(Dispatchers.IO) { restoreHistoryLegacy(entries) }
    }

    private fun restoreHistoryLegacy(entries: List<HistoryEntry>): Int {
        if (entries.isEmpty()) return 0
        val before = _history.value
        val merged = mergedHistory(local = before, seeded = entries, max = MAX_HISTORY)
        if (merged == before) return 0
        commitHistoryAndDismissals(merged, dismissedRemoteHistory)
        val previous = before.associateBy(HistoryEntry::anilistId)
        return merged.count { it != previous[it.anilistId] }
    }

    // ---- watchlist ----

    fun isInWatchlist(anilistId: Int): Boolean = _watchlist.value.any { it.anilistId == anilistId }

    suspend fun toggleWatchlist(entry: WatchlistEntry, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { toggleWatchlistLegacy(entry) }
        val captured = ticket ?: runtime.capture()
        val sync = SettingsStore.syncSavedToAniList.value
        val simkl = if (sync) progressTargets(captured, respectPreferences = false).firstOrNull { it.service == LegacyProgressService.SIMKL } else null
        runtime.mutate(captured) { account ->
            val saved = legacyLibraryState().watchlist.none { it.anilistId == entry.anilistId }
            changeLegacySaves(account, if (saved) listOf(entry) else emptyList(), if (saved) emptySet() else setOf(entry.anilistId), sync)
            if (simkl != null && entry.anilistId > 0) queueLegacyTrackerIntent(account, entry.anilistId, simkl, "saved", saved.toString())
            saved
        }
        scope.launch {
            try {
                runtime.awaitReady(captured)
                ReleaseSyncScheduler.runNow(appContext)
                resumePendingSimklIntents(captured)
                retryPendingSavedSync()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Saved title follow-up failed", error) }
        }
    }

    internal fun toggleWatchlistLegacy(entry: WatchlistEntry) {
        check(nativeRuntime == null) { "Native saves belong to the shared library transaction" }
        val updated = if (isInWatchlist(entry.anilistId)) {
            _watchlist.value.filter { it.anilistId != entry.anilistId }
        } else {
            listOf(entry.copy(addedAt = System.currentTimeMillis())) + _watchlist.value
        }
        _watchlist.value = updated
        persist(KEY_WATCHLIST, updated, WatchlistEntry.serializer())
        ReleaseSyncScheduler.runNow(appContext)
        val service = AccountService.active
        // Catalogue-native entries (hanime, One Pace) carry a negative, app-owned id. Posting one
        // to AniList or MAL would be a request about somebody else's anime, so they never sync.
        val syncable = !com.anilili.data.remote.isCatalogueNativeMediaId(entry.anilistId)
        if (syncable && SettingsStore.syncSavedToAniList.value) {
            com.anilili.data.remote.SimklTracker.saved(
                entry.anilistId,
                saved = updated.any { it.anilistId == entry.anilistId },
            )
        }
        if (service != null && syncable && SettingsStore.syncSavedToAniList.value) {
            val saved = updated.any { it.anilistId == entry.anilistId }
            scope.launch {
                aniListSyncMutex.withLock {
                    runCatching { pushSavedState(service, entry.anilistId, saved) }
                        .onSuccess {
                            markSavedSyncSettled(setOf(entry.anilistId))
                            refreshRemoteLibrary(force = true)
                        }
                        .onFailure {
                            // Held for the next launch to retry; without this the account simply
                            // never learns about this save.
                            markSavedSyncPending(setOf(entry.anilistId))
                            com.anilili.diagnostics.DiagnosticsLog.throwable(
                                "${service.label} saved sync failed id=${entry.anilistId} saved=$saved",
                                it,
                            )
                        }
                }
            }
        }
    }

    private suspend fun pushSavedState(service: AccountService, anilistId: Int, saved: Boolean) {
        when (service) {
            AccountService.ANILIST -> AppGraph.repository.syncSavedAnime(anilistId, saved)
            AccountService.MAL -> AppGraph.repository.malSyncSavedAnime(anilistId, saved)
        }
    }

    /** Push the whole device watchlist to whichever list service is signed in. */
    fun syncSavedToRemote() {
        resumePendingSimklIntents()
        val service = AccountService.active ?: return
        if (!SettingsStore.syncSavedToAniList.value) return
        val runtime = nativeRuntime
        if (runtime != null) {
            val ticket = runtime.capture()
            scope.launch {
                try {
                    runtime.mutate(ticket) { account -> queueLegacySavedDelivery(account, legacyLibraryState().watchlist.map { it.anilistId }) }
                    retryPendingSavedSync()
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { DiagnosticsLog.throwable("Saved title delivery could not be queued", error) }
            }
            return
        }
        val savedIds = _watchlist.value.map { it.anilistId }
        scope.launch {
            aniListSyncMutex.withLock {
                runCatching {
                    when (service) {
                        AccountService.ANILIST -> AppGraph.repository.syncSavedAnime(savedIds)
                        AccountService.MAL -> AppGraph.repository.malSyncSavedAnime(savedIds)
                    }
                }.onSuccess {
                    markSavedSyncSettled(savedIds.toSet())
                    refreshRemoteLibrary(force = true)
                }.onFailure {
                    markSavedSyncPending(savedIds)
                    com.anilili.diagnostics.DiagnosticsLog.throwable(
                        "${service.label} watchlist sync failed (${savedIds.size} titles)",
                        it,
                    )
                }
            }
        }
    }

    /**
     * Re-push the saves whose last attempt failed. Safe to call on every launch: it does nothing
     * at all unless something is actually outstanding.
     *
     * Each title is pushed as whatever the device says *now*, so an unsave that failed is delivered
     * as an unsave rather than replayed as the save that preceded it.
     */
    fun retryPendingSavedSync() {
        // Custom lists keep their own queue, and it is owed whatever the watchlist setting says.
        CustomListStore.pushPending()
        val service = AccountService.active ?: return
        if (!SettingsStore.syncSavedToAniList.value) return
        val runtime = nativeRuntime
        if (runtime != null) {
            retryNativeSavedSync(runtime, runtime.capture(), service)
            return
        }
        val batch = pendingSavedSync.take(MAX_SAVED_SYNC_RETRIES_PER_RUN)
        if (batch.isEmpty()) return
        scope.launch {
            aniListSyncMutex.withLock {
                DiagnosticsLog.event(
                    "${service.label} saved sync retry starting titles=${batch.size} " +
                        "outstanding=${pendingSavedSync.size}",
                )
                val settled = mutableSetOf<Int>()
                batch.forEach { anilistId ->
                    val saved = _watchlist.value.any { it.anilistId == anilistId }
                    runCatching { pushSavedState(service, anilistId, saved) }
                        .onSuccess { settled += anilistId }
                        .onFailure {
                            DiagnosticsLog.throwable(
                                "${service.label} saved sync retry failed id=$anilistId saved=$saved",
                                it,
                            )
                        }
                }
                if (settled.isNotEmpty()) {
                    markSavedSyncSettled(settled)
                    DiagnosticsLog.event(
                        "${service.label} saved sync retry delivered titles=${settled.size} " +
                            "outstanding=${pendingSavedSync.size}",
                    )
                    refreshRemoteLibrary(force = true)
                }
            }
        }
    }

    // Accessed under aniListSyncMutex. Keep the per-launch quota while rotating past
    // failed titles on subsequent passes. The cursor grants no permission to send.
    private var lastFailedSave: Int? = null

    internal fun savedRetryBatch(ids: List<Int>, afterFailure: Int?): List<Int> {
        if (ids.size <= MAX_SAVED_SYNC_RETRIES_PER_RUN) return ids
        val start = afterFailure?.let { ids.indexOf(it) + 1 } ?: 0
        return List(MAX_SAVED_SYNC_RETRIES_PER_RUN) { ids[(start + it) % ids.size] }
    }

    private fun retryNativeSavedSync(runtime: LegacyLibraryRuntime, ticket: LibraryWriteTicket, service: AccountService) {
        scope.launch {
            try {
                aniListSyncMutex.withLock {
                    val snapshot = runtime.snapshot(ticket)
                    var delivered = 0
                    for (id in savedRetryBatch(snapshot.pendingSavedSync, lastFailedSave)) {
                        if (!SettingsStore.syncSavedToAniList.value) break
                        try { accountRequest(ticket, deliveryGuard = {
                            if (!SettingsStore.syncSavedToAniList.value) throw StaleAccountScopeException()
                        }) {
                            val current = runtime.snapshot(ticket)
                            if (id in current.pendingSavedSync) {
                                val saved = current.watchlist.any { it.anilistId == id }
                                pushSavedState(service, id, saved)
                                runtime.mutate(ticket) { account -> settleLegacySaves(account, mapOf(id to saved)) }
                                delivered++
                            }
                        } }
                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: StaleAccountScopeException) { break }
                        catch (error: Exception) {
                            lastFailedSave = id
                            DiagnosticsLog.throwable("${service.label} saved sync failed id=$id", error)
                        }
                    }
                    if (delivered > 0) {
                        refreshRemoteLibrary(force = true)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Saved title retry failed", error) }
        }
    }

    private fun markSavedSyncPending(anilistIds: Collection<Int>) {
        check(nativeRuntime == null) { "Native delivery belongs to the shared library transaction" }
        val updated = pendingSavedSync + anilistIds
        if (updated == pendingSavedSync) return
        pendingSavedSync = updated
        persistPendingSavedSync()
    }

    private fun markSavedSyncSettled(anilistIds: Set<Int>) {
        check(nativeRuntime == null) { "Native delivery belongs to the shared library transaction" }
        val updated = pendingSavedSync - anilistIds
        if (updated == pendingSavedSync) return
        pendingSavedSync = updated
        persistPendingSavedSync()
    }

    private fun persistPendingSavedSync() {
        persist(KEY_PENDING_SAVED_SYNC, pendingSavedSync.toList(), Int.serializer())
    }

    /**
     * Bulk add from a MAL XML import or a device backup. Existing saves keep their position and
     * addedAt; the whole batch syncs to the signed-in list service in one push rather than per
     * title. Returns how many entries were actually new.
     */
    suspend fun importWatchlist(entries: List<WatchlistEntry>, ticket: LibraryWriteTicket? = null): Int {
        val runtime = nativeRuntime
        if (runtime != null) {
            val sync = SettingsStore.syncSavedToAniList.value
            val captured = ticket ?: runtime.capture()
            val added = runtime.mutate(captured) { account -> changeLegacySaves(account, entries, emptySet(), sync).size }
            if (added > 0) scope.launch {
                try { runtime.awaitReady(captured); ReleaseSyncScheduler.runNow(appContext); retryPendingSavedSync() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { DiagnosticsLog.throwable("Imported saves follow-up failed", error) }
            }
            return added
        }
        return withContext(Dispatchers.IO) { importWatchlistLegacy(entries) }
    }

    private fun importWatchlistLegacy(entries: List<WatchlistEntry>): Int {
        val current = _watchlist.value
        val existing = current.mapTo(mutableSetOf()) { it.anilistId }
        val now = System.currentTimeMillis()
        val newEntries = entries
            .distinctBy { it.anilistId }
            .filter { it.anilistId !in existing }
            .map { it.copy(addedAt = now) }
        if (newEntries.isEmpty()) return 0
        val updated = newEntries + current
        _watchlist.value = updated
        persist(KEY_WATCHLIST, updated, WatchlistEntry.serializer())
        ReleaseSyncScheduler.runNow(appContext)
        syncSavedToRemote()
        return newEntries.size
    }

    /**
     * Merge the account's Planning list into this device, keeping device-only saves and dropping
     * the ones the account has since lost. [knownRemoteIds] and [previousRemoteIds] are what let
     * [mergeWatchlistEntries] tell a removal apart from a save that has simply never been pushed.
     */
    private fun hydrateWatchlistFromAniList(
        entries: List<WatchlistEntry>,
        knownRemoteIds: Set<Int> = emptySet(),
        previousRemoteIds: Set<Int> = emptySet(),
    ) {
        val merged = mergeWatchlistEntries(
            local = _watchlist.value,
            fromAniList = entries,
            knownRemoteIds = knownRemoteIds,
            previousRemoteIds = previousRemoteIds,
        )
        if (merged == _watchlist.value) return
        val dropped = _watchlist.value.map(WatchlistEntry::anilistId) - merged.map(WatchlistEntry::anilistId).toSet()
        if (dropped.isNotEmpty()) {
            DiagnosticsLog.event("Watchlist removals from account ids=${dropped.joinToString(",")}")
        }
        _watchlist.value = merged
        persist(KEY_WATCHLIST, merged, WatchlistEntry.serializer())
        ReleaseSyncScheduler.runNow(appContext)
    }

    /**
     * Publish a freshly fetched remote collection to every screen immediately. Unlike the local
     * watchlist, this includes every list state so Detail can distinguish Watching, Completed,
     * Paused, and Dropped from a title that truly is not tracked.
     */
    suspend fun hydrateRemoteLibrary(
        allEntries: List<MediaListEntry>,
        aniListCustomListNames: List<String>? = null,
        service: AccountService? = AccountService.active,
        ticket: LibraryWriteTicket? = null,
    ) {
        val runtime = nativeRuntime
        if (runtime != null) {
            val captured = ticket ?: runtime.capture()
            val entries = allEntries.filterNot { it.hiddenFromStatusLists }
            val lists = service?.let { CustomListStore.projectAccountLists(it, allEntries, aniListCustomListNames) }
            val syncSaves = SettingsStore.syncSavedToAniList.value
            val preferDub = SettingsStore.preferDub.value
            val statuses = remoteListStatuses(entries)
            val scores = remoteListScores(entries)
            val result = runtime.mutate(captured, onCommitted = { history: RemoteHistoryMerge ->
                remoteProgress = history.remoteProgress
                lastRemoteRefreshAt = System.currentTimeMillis()
                lists?.let { CustomListStore.acceptAccountTags(it.tags) }
                TasteStore.recordAccount(entries)
            }) { account ->
                val before = legacyLibraryState()
                val history = reconcileLegacyRemoteHistory(account, entries, preferDub)
                replaceLegacyRemoteCache(account, statuses.map { RemoteListStatus(it.key, it.value) }, scores.map { RemoteListScore(it.key, it.value) })
                lists?.let { hydrateLegacyLists(account, it.names, it.members) }
                if (service != null) {
                    val remote = entries.mapNotNull { entry -> entry.media?.let { media ->
                        entry.status?.let { media.id to (it.uppercase() to entry.updatedAt * 1_000L) }
                    } }.toMap()
                    captured.tracker?.let { tracker ->
                        val target = LegacyTrackerTarget(tracker.service, tracker.key)
                        val approved = approvedLocalWatched(target)
                        val settled = plannedWatchedDelivery(approved, remote).settled
                        settleApprovedLocalWatched(account, target, approved.filter { it.anilistId in settled })
                    }
                }
                if (syncSaves) hydrateLegacySaves(account, planningSaves(entries), statuses.keys, before.remoteStatuses.map { it.anilistId }.toSet())
                history
            }
            scope.launch {
                try {
                    runtime.awaitReady(captured)
                    CustomListStore.pushAfterHydration()
                    scheduleWatchNext(removed = result.finishedElsewhere, ticket = captured)
                    service?.let { LocalWatchedStore.deliverToAccount(it, entries, captured) }
                    if (syncSaves) ReleaseSyncScheduler.runNow(appContext)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { DiagnosticsLog.throwable("Account snapshot follow-up failed", error) }
            }
            return
        }
        withContext(Dispatchers.IO) { hydrateRemoteLibraryLegacy(allEntries, aniListCustomListNames, service) }
    }

    private fun planningSaves(entries: List<MediaListEntry>): List<WatchlistEntry> = entries.mapNotNull { entry ->
        if (entry.status != "PLANNING") return@mapNotNull null
        val media = entry.media ?: return@mapNotNull null
        WatchlistEntry(media.id, media.title.preferred, media.coverImage.best, media.format, media.averageScore)
    }

    private fun hydrateRemoteLibraryLegacy(allEntries: List<MediaListEntry>, aniListCustomListNames: List<String>?, service: AccountService?) {
        check(nativeRuntime == null) { "Native hydration belongs to the shared library transaction" }
        service?.let { CustomListStore.hydrateFromAccount(it, allEntries, aniListCustomListNames) }
        // An entry filed in custom lists only is not on any status list — the viewer put it in a list,
        // they did not plan it — so the watchlist, Continue Watching and the status snapshot never
        // see it. Its status is a placeholder AniList insists on, not a statement.
        val entries = allEntries.filterNot { it.hiddenFromStatusLists }
        val statuses = remoteListStatuses(entries)
        // Captured before the snapshot is replaced: the difference between the two is how a save
        // the account lost is told apart from one it has never been told about, and how a title
        // finished or dropped elsewhere is told apart from one that was always finished.
        val previousStatuses = _remoteStatuses.value
        val previousRemoteIds = previousStatuses.keys
        _remoteStatuses.value = statuses
        persist(
            KEY_REMOTE_STATUSES,
            statuses.map { (id, status) -> RemoteListStatus(id, status) },
            RemoteListStatus.serializer(),
        )
        val scores = remoteListScores(entries)
        _remoteScores.value = scores
        persistScores(scores)
        lastRemoteRefreshAt = System.currentTimeMillis()
        seedHistoryFromRemote(entries, movedOffWatching = remoteMovesOffWatching(previousStatuses, statuses))
        TasteStore.recordAccount(entries)
        // Titles marked watched before signing in become Completed on the account, after the
        // snapshot above so a mark the account already agrees with is recognised as settled.
        service?.let { LocalWatchedStore.deliverToAccount(it, entries) }

        if (SettingsStore.syncSavedToAniList.value) {
            hydrateWatchlistFromAniList(
                planningSaves(entries),
                knownRemoteIds = statuses.keys,
                previousRemoteIds = previousRemoteIds,
            )
        }
    }

    /**
     * Reconcile Continue Watching with the signed-in service, in two parts.
     *
     * A title with no local row is *seeded*: it becomes a resumable row pointing at the next
     * unwatched episode, so a fresh install isn't blank. Seeded rows are replaced wholesale on
     * every refresh, superseded by a real record the moment the title is played here, and vanish
     * on logout. The "auto" provider is the same sentinel Watch Now uses when nothing local
     * exists: the watch screen resolves a source itself.
     *
     * A title that *does* have a local row is reconciled through [historyAfterRemoteProgress] —
     * this is the half that makes sync work across devices rather than only on a fresh install.
     * Remote progress can carry that row forward, but never backwards, and it changes nothing
     * else about it.
     *
     * A title the account *calls* COMPLETED or DROPPED is left alone: neither status distinguishes
     * "finished everywhere" from "finished once and being rewatched here", and the services refuse
     * the progress regression a rewatch would push. A title the account has *moved* there since the
     * last refresh — [movedOffWatching], see [remoteMovesOffWatching] — is different: the viewer
     * finished, dropped or paused it somewhere else, and its row comes off. Before this, a series
     * finished on another app stayed in Continue Watching on the episode this device last saw.
     * So does a COMPLETED title whose row already sits on its final episode, watched
     * ([isFinishedSeriesLeftover]): nothing is left to continue, and no rewatch looks like that.
     */
    private fun seedHistoryFromRemote(entries: List<MediaListEntry>, movedOffWatching: Set<Int> = emptySet()) {
        val result = reconcileRemoteHistory(_history.value, dismissedRemoteHistory.values, entries, SettingsStore.preferDub.value, movedOffWatching)
        if (result.finishedElsewhere.isNotEmpty()) {
            DiagnosticsLog.event(
                "Continue Watching finished or moved off Watching on the account " +
                    "ids=${result.finishedElsewhere.joinToString(",")}",
            )
            // Not dismissed: a dismissal is for a row the viewer removed, and stamping one here
            // would keep a rewatch begun on the account from ever coming back.
            scheduleWatchNext(removed = result.finishedElsewhere)
        }
        remoteProgress = result.remoteProgress
        // A row the viewer removed here stays removed until another device moves the account past
        // the point it was removed at; then the dismissal is stale and the row comes back.
        val retained = result.dismissals.associateBy(DismissedRemoteRow::anilistId)
        if (retained != dismissedRemoteHistory) {
            val lapsed = dismissedRemoteHistory.keys - retained.keys
            if (lapsed.isNotEmpty()) {
                DiagnosticsLog.event("Continue Watching dismissals lapsed ids=${lapsed.joinToString(",")}")
            }
            dismissedRemoteHistory = retained
            persistDismissedRemoteHistory()
        }
        // A row this device wrote still has to hear about episodes finished on another one. Only
        // its episode count moves; the provider, category and title it chose here are its own.
        result.reconciled.forEach { (row, updated) ->
            DiagnosticsLog.event("Continue Watching reconciled id=${row.anilistId} from=${row.episodeLabel} " +
                "to=${updated.episodeLabel} remoteProgress=${remoteProgress[row.anilistId]}")
        }
        val updated = result.history
        if (updated == _history.value) return
        _history.value = updated
        // No WatchNextManager publish for seeded rows: the launcher's Continue Watching channel
        // is reserved for titles actually played on this device.
        persist(KEY_HISTORY, updated, HistoryEntry.serializer())
    }

    /**
     * The account has just confirmed a progress push that took [anilistId] to Completed: the
     * series is finished, so its Continue Watching row comes off.
     *
     * The player normally does this itself at the finale, but only when it knows the series' length,
     * and the push looks the length up on its own when it was not given one. A finale played from
     * downloads with nothing cached was exactly that case: the account went to Completed and the row
     * stayed on the last episode, with the snapshot already saying COMPLETED so no later refresh saw
     * a move to act on either. A row the push did not reach — on an episode past [progress] — is
     * left alone. Not dismissed: a rewatch begun on another device should still be able to bring it
     * back.
     */
    suspend fun finishedOnAccount(anilistId: Int, progress: Int, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime != null) {
            val removed = runtime.mutate(ticket ?: runtime.capture()) { account ->
                val row = legacyLibraryState().history.firstOrNull { it.anilistId == anilistId }
                if (row == null || row.episodeNumber > progress) emptySet() else removeLegacyHistory(account, setOf(anilistId))
            }
            scheduleWatchNext(removed = removed, ticket = ticket ?: runtime.capture())
            return
        }
        val row = historyFor(anilistId) ?: return
        if (row.episodeNumber > progress) return
        DiagnosticsLog.event(
            "Continue Watching completed by the account id=$anilistId episode=${row.episodeLabel} progress=$progress",
        )
        removeHistory(anilistId, dismissRemoteSeed = false)
    }

    /** Publish confirmed provider progress and final Continue cleanup in the same commit. */
    internal suspend fun confirmRemoteProgress(anilistId: Int, status: String?, progress: Int, ticket: LibraryWriteTicket? = null,
        delivery: LegacyProgressDelivery? = null) {
        require(anilistId > 0 && progress >= 0)
        val runtime = nativeRuntime
        if (runtime == null) {
            status?.let { updateRemoteStatus(anilistId, it) }
            if (status == "COMPLETED") finishedOnAccount(anilistId, progress)
            return
        }
        val captured = ticket ?: runtime.capture()
        val destination = kotlinx.coroutines.currentCoroutineContext()[com.anilili.data.auth.TrackerRequestContext]?.session ?: captured.tracker
        val removed = runtime.mutate(captured) { account ->
            if (delivery != null) {
                require(delivery.event.animeId == anilistId && delivery.target.service.listService == destination?.service &&
                    delivery.target.identity == destination?.key)
                requireNotNull(destination).requireCurrent()
                check(acknowledgeLegacyProgress(account, delivery)) { "Progress acknowledgment is no longer current" }
            }
            if (destination != captured.tracker) return@mutate emptySet<Int>()
            val state = legacyLibraryState()
            status?.let { replaceLegacyRemoteCache(account, state.remoteStatuses.filterNot { it.anilistId == anilistId } +
                RemoteListStatus(anilistId, it), state.remoteScores) }
            val row = state.history.firstOrNull { it.anilistId == anilistId }
            val ownsContinue = delivery?.event?.let { event ->
                event.origin == LegacyProgressOrigin.LOCAL && row != null && row.episodeNumber == event.progress.toDouble() && row.updatedAt <= event.createdAt
            } ?: true
            if (status == "COMPLETED" && row != null && row.episodeNumber <= progress && ownsContinue)
                removeLegacyHistory(account, setOf(anilistId)) else emptySet()
        }
        if (delivery != null && destination == captured.tracker) _primaryProgressRevision.update { it + 1 }
        if (removed.isNotEmpty()) scheduleWatchNext(removed = removed, ticket = captured)
    }

    /** Record a score the account has just confirmed, so every screen shows it before the next read. */
    suspend fun updateRemoteScore(anilistId: Int, score: Int, ticket: LibraryWriteTicket? = null) {
        require(score in 0..10)
        val runtime = nativeRuntime
        if (runtime != null) {
            runtime.mutate(ticket ?: runtime.capture()) { account ->
                val state = legacyLibraryState()
                replaceLegacyRemoteCache(account, state.remoteStatuses, state.remoteScores.filterNot { it.anilistId == anilistId } +
                    if (score == 0) emptyList() else listOf(RemoteListScore(anilistId, score.toDouble())))
            }
            return
        }
        withContext(Dispatchers.IO) { updateRemoteScoreLegacy(anilistId, score) }
    }

    private fun updateRemoteScoreLegacy(anilistId: Int, score: Int) {
        val updated = _remoteScores.value.toMutableMap().apply {
            if (score > 0) put(anilistId, score.toDouble()) else remove(anilistId)
        }
        commitRemoteCache(_remoteStatuses.value, updated)
    }

    private fun persistScores(scores: Map<Int, Double>) {
        persist(
            KEY_REMOTE_SCORES,
            scores.map { (id, score) -> RemoteListScore(id, score) },
            RemoteListScore.serializer(),
        )
    }

    /** Await the committed snapshot after playback changes an AniList/MAL list state. */
    suspend fun updateRemoteStatus(anilistId: Int, status: String?, ticket: LibraryWriteTicket? = null) {
        val normalized = status?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val runtime = nativeRuntime
        if (runtime != null) {
            runtime.mutate(ticket ?: runtime.capture()) { account ->
                val state = legacyLibraryState()
                replaceLegacyRemoteCache(account, state.remoteStatuses.filterNot { it.anilistId == anilistId } +
                    if (normalized == null) emptyList() else listOf(RemoteListStatus(anilistId, normalized)), state.remoteScores)
            }
            return
        }
        withContext(Dispatchers.IO) { updateRemoteStatusLegacy(anilistId, normalized) }
    }

    private fun updateRemoteStatusLegacy(anilistId: Int, normalized: String?) {
        val updated = _remoteStatuses.value.toMutableMap().apply {
            if (normalized == null) remove(anilistId) else put(anilistId, normalized)
        }
        commitRemoteCache(updated, _remoteScores.value)
    }

    private fun commitRemoteCache(statuses: Map<Int, String>, scores: Map<Int, Double>) {
        check(nativeRuntime == null) { "Native cache belongs to the shared library transaction" }
        if (!prefs.edit()
            .putString(KEY_REMOTE_STATUSES, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(RemoteListStatus.serializer()), statuses.map { RemoteListStatus(it.key, it.value) }))
            .putString(KEY_REMOTE_SCORES, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(RemoteListScore.serializer()), scores.map { RemoteListScore(it.key, it.value) }))
            .commit()) throw java.io.IOException("Account snapshot could not be saved")
        _remoteStatuses.value = statuses; _remoteScores.value = scores
    }

    /** One confirmed account edit updates its cache, Planning save and Continue row together. */
    internal suspend fun confirmRemoteListChange(anilistId: Int, status: String?, ticket: LibraryWriteTicket? = null,
        planningEntry: WatchlistEntry? = null) {
        require(anilistId != 0)
        require(planningEntry == null || planningEntry.anilistId == anilistId)
        val normalized = status?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        require(normalized == null || anilistId > 0)
        val keepsHistory = normalized == "CURRENT" || normalized == "REPEATING"
        val keepsSave = normalized == "PLANNING"
        val runtime = nativeRuntime
        if (runtime == null) {
            updateRemoteStatus(anilistId, normalized)
            if (normalized == null) updateRemoteScore(anilistId, 0)
            if (!keepsHistory) removeHistory(anilistId, true)
            if (!keepsSave) _watchlist.value.firstOrNull { it.anilistId == anilistId }?.let { toggleWatchlist(it) }
            else if (!isInWatchlist(anilistId) && planningEntry != null) toggleWatchlist(planningEntry)
            return
        }
        val captured = ticket ?: runtime.capture()
        val dismiss = AccountService.active != null
        val supersededTargets = progressTargets(captured, respectPreferences = false).filter {
            it.service == LegacyProgressService.SIMKL || it.service.listService == captured.tracker?.service
        }
        val cleanup = runtime.mutate(captured) { account ->
            supersededTargets.forEach { cancelLegacyProgress(account, it, anilistId) }
            val state = legacyLibraryState()
            replaceLegacyRemoteCache(account, state.remoteStatuses.filterNot { it.anilistId == anilistId } +
                if (normalized == null) emptyList() else listOf(RemoteListStatus(anilistId, normalized)),
                if (normalized == null) state.remoteScores.filterNot { it.anilistId == anilistId } else state.remoteScores)
            val removedHistory = if (keepsHistory) emptySet() else removeLegacyHistory(account, setOf(anilistId),
                if (dismiss) mapOf(anilistId to remoteProgress[anilistId]) else emptyMap())
            val savedChanged = if (!keepsSave) changeLegacySaves(account, emptyList(), setOf(anilistId), false).isNotEmpty()
                else planningEntry != null && changeLegacySaves(account, listOf(planningEntry), emptySet(), false).isNotEmpty()
            if (anilistId > 0) settleLegacySaves(account, mapOf(anilistId to keepsSave))
            if (normalized == null) forgetLegacyListTitle(account, anilistId, AccountService.active == AccountService.MAL)
            removedHistory to savedChanged
        }
        scope.launch {
            try {
                runtime.awaitReady(captured)
                scheduleWatchNext(removed = cleanup.first, ticket = captured)
                if (cleanup.second) {
                    ReleaseSyncScheduler.runNow(appContext)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Confirmed list change follow-up failed", error) }
        }
    }

    /** Refresh on cold start/foreground, while bounding AniList's shared API rate limit. */
    @Synchronized
    fun refreshRemoteLibrary(force: Boolean = false) {
        val service = AccountService.active
        if (service == null) {
            if (_remoteStatuses.value.isNotEmpty()) {
                val ticket = captureWriteTicket()
                scope.launch {
                    try { clearRemoteLibrary(ticket) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) { DiagnosticsLog.throwable("Signed-out library cleanup failed", error) }
                }
            }
            return
        }
        val now = System.currentTimeMillis()
        if (remoteRefreshJob?.isActive == true) return
        if (!force && now - lastRemoteRefreshAt < REMOTE_REFRESH_INTERVAL_MS) return
        lastRemoteRefreshAt = now
        val ticket = captureWriteTicket()
        remoteRefreshJob = scope.launch {
            runCatching {
                aniListSyncMutex.withLock {
                    var customListNames: List<String>? = null
                    accountRequest(ticket) {
                        val entries = when (service) {
                            AccountService.ANILIST -> {
                                val viewerId = AuthManager.viewerId() ?: AppGraph.repository.viewer()?.id
                                    ?: error("Couldn't load your AniList account")
                                val collection = AppGraph.repository.userAnimeList(viewerId)
                                    ?: error("Couldn't load your AniList library")
                                customListNames = collection.customListNames
                                collection.lists
                                    .flatMap { it.entries }
                                    .distinctBy { it.id }
                            }
                            AccountService.MAL -> AppGraph.repository.malAnimeList()
                        }
                        hydrateRemoteLibrary(entries, customListNames, service, ticket)
                    }
                    com.anilili.diagnostics.DiagnosticsLog.event(
                        "${service.label} library refreshed statuses=${_remoteStatuses.value.size}",
                    )
                }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                lastRemoteRefreshAt = 0L
                com.anilili.diagnostics.DiagnosticsLog.throwable(
                    "${service.label} library refresh failed",
                    it,
                )
            }
        }
    }

    /**
     * Forget everything that describes the account being left — on logout, and on a switch between
     * the two services *before* the replacement's first refresh can read it as its own.
     *
     * Every one of these is keyed by AniList media id, which the MAL path shares, so none of it
     * announces which account wrote it. Left in place across a switch, the stale snapshot became
     * [mergeWatchlistEntries]'s `previousRemoteIds`: a title the old account knew and the new one
     * does not looks exactly like a save the viewer deleted elsewhere, and the device dropped it.
     * Clearing first leaves that set empty, so the first refresh on a new account can only add.
     */
    suspend fun clearRemoteLibrary(ticket: LibraryWriteTicket? = null) {
        remoteRefreshJob?.cancel()
        remoteRefreshJob = null
        val runtime = nativeRuntime
        if (runtime != null) {
            val captured = ticket ?: runtime.capture()
            val seeded = runtime.mutate(captured, onCommitted = { _: List<Int> ->
                lastRemoteRefreshAt = 0L; remoteProgress = emptyMap()
                CustomListStore.acceptAccountTags(emptyList())
                TasteStore.clearAccount()
            }) { account ->
                val seeded = legacyLibraryState().history.filter { it.fromRemote }.map { it.anilistId }
                clearLegacyTrackerState(account)
                seeded
            }
            scheduleWatchNext(removed = seeded, ticket = captured)
            return
        }
        withContext(Dispatchers.IO) { clearRemoteLibraryLegacy() }
    }

    private fun clearRemoteLibraryLegacy() {
        check(nativeRuntime == null) { "Native tracker cleanup belongs to the shared library transaction" }
        lastRemoteRefreshAt = 0L
        _remoteStatuses.value = emptyMap()
        _remoteScores.value = emptyMap()
        TasteStore.clearAccount()
        dismissedRemoteHistory = emptyMap()
        remoteProgress = emptyMap()
        // Outstanding pushes were owed to the account being left. A switch re-pushes the whole
        // watchlist to the replacement anyway, so nothing is lost by dropping them here.
        pendingSavedSync = emptySet()
        prefs.edit()
            .remove(KEY_REMOTE_STATUSES)
            .remove(KEY_REMOTE_SCORES)
            .remove(KEY_DISMISSED_REMOTE_HISTORY)
            .remove(KEY_PENDING_SAVED_SYNC)
            .apply()
        CustomListStore.onAccountLeft()
        // Seeded Continue Watching rows belong to the account that just signed out.
        val localOnly = sortHistoryLatestFirst(_history.value.filterNot { it.fromRemote })
        if (localOnly != _history.value) {
            _history.value = localOnly
            persist(KEY_HISTORY, localOnly, HistoryEntry.serializer())
        }
    }

    // ---- persistence ----

    private fun <T> persist(key: String, list: List<T>, serializer: kotlinx.serialization.KSerializer<T>) {
        check(nativeRuntime == null) { "Native library belongs to the shared library transaction" }
        val encoded = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(serializer), list)
        prefs.edit().putString(key, encoded).apply()
    }

    /**
     * Stamp each dismissal with what the account currently says, so it lapses if that moves.
     * Titles the account isn't tracking are stamped null and adopt a baseline on the next refresh.
     */
    private fun dismiss(anilistIds: Collection<Int>) {
        dismissedRemoteHistory = dismissedRemoteHistory + anilistIds.associateWith { id ->
            DismissedRemoteRow(anilistId = id, progressAtDismissal = remoteProgress[id])
        }
        persistDismissedRemoteHistory()
    }

    private fun persistDismissedRemoteHistory() {
        persist(
            KEY_DISMISSED_REMOTE_HISTORY,
            dismissedRemoteHistory.values.toList(),
            DismissedRemoteRow.serializer(),
        )
    }

    private fun <T> decodeList(raw: String?, serializer: kotlinx.serialization.KSerializer<T>): List<T> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(serializer), raw)
        }.getOrDefault(emptyList())
    }
}
