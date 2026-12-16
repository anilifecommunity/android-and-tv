package com.anilili.data.library

import com.anilili.data.storage.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Ephemeral permission for one originating profile/session, never persisted or sent to a provider. */
class LibraryWriteTicket internal constructor(internal val profile: String, internal val generation: Long,
    internal val account: AccountScope?, internal val tracker: com.anilili.data.auth.TrackerSession? = com.anilili.data.auth.AccountService.captureSession(),
    internal val physical: PhysicalProgressOrigin? = null) {
    override fun toString() = "LibraryWriteTicket"
}

internal sealed interface LegacyLibraryReadiness {
    data object Loading : LegacyLibraryReadiness
    class Ready(val ticket: LibraryWriteTicket) : LegacyLibraryReadiness
    class Failed(val cause: Throwable) : LegacyLibraryReadiness
}

/** One fence spans the native commit and compatible facade-cache publication. */
internal class LegacyLibraryRuntime(
    private val database: MediaDatabase,
    private val activeProfile: () -> String,
    private val publish: (LegacyLibraryState) -> Unit,
    private val readState: MediaDatabase.Transaction.() -> LegacyLibraryState = { legacyLibraryState() },
    private val activeTracker: () -> com.anilili.data.auth.TrackerSession? = { com.anilili.data.auth.AccountService.captureSession() },
) {
    private val mutex = Mutex()
    private val _readiness = MutableStateFlow<LegacyLibraryReadiness>(LegacyLibraryReadiness.Loading)
    val readiness = _readiness.asStateFlow()
    @Volatile private var generation = 0L
    @Volatile private var publishedLegacyRevision = -1L
    private var cache: LegacyLibraryState? = null
    private var preparedInitialization: Loaded? = null
    private var publishedTrackerIdentity: String? = null
    /** Memory-only facade metadata, reset under the same committed publication fence. */
    internal var onTrackerChanged: () -> Unit = {}

    fun capture(): LibraryWriteTicket {
        val profile = activeProfile()
        val ready = (_readiness.value as? LegacyLibraryReadiness.Ready)?.ticket
        return LibraryWriteTicket(profile, generation, ready?.account?.takeIf { ready.profile == profile }, activeTracker(),
            ready?.physical?.takeIf { ready.profile == profile })
    }

    suspend fun initialize(snapshot: LegacyMediaSnapshot, deferReadiness: Boolean = false) = initialize(deferReadiness) { snapshot }

    suspend fun initialize(deferReadiness: Boolean = false, loadSnapshot: suspend () -> LegacyMediaSnapshot) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (_readiness.value is LegacyLibraryReadiness.Ready) return@withLock
            if (_readiness.value is LegacyLibraryReadiness.Failed) generation++
            val ticket = capture()
            _readiness.value = LegacyLibraryReadiness.Loading
            try {
                val needsImport = database.transaction(ticket.profile) { !migrationComplete(LEGACY_RICH_MIGRATION) }
                if (needsImport) database.importLegacyProfile(ticket.profile, loadSnapshot())
                val loaded = database.transaction(ticket.profile) {
                    val account = accountScope()
                    val session = LibraryWriteTicket(ticket.profile, ticket.generation, account, ticket.tracker, physicalProgressOrigin())
                    verify(ticket, session)
                    synchronizeLegacyTrackerOwner(account, trackerIdentity(ticket), retainOriginalSnapshot = needsImport)
                    val state = readState()
                    verify(ticket, session)
                    Loaded(session, state, legacyRevision + if (legacyChanged) 1 else 0)
                }
                if (deferReadiness) preparedInitialization = loaded
                else {
                    publishCommitted(ticket, loaded.ticket, loaded.state, loaded.revision)
                    _readiness.value = LegacyLibraryReadiness.Ready(loaded.ticket)
                }
            } catch (error: Throwable) {
                preparedInitialization = null
                _readiness.value = LegacyLibraryReadiness.Failed(error)
                throw error
            }
        }
    }

    /** Startup settings have been applied; now admit writers and publish the prepared native view. */
    internal suspend fun finishInitialization(onReady: () -> Unit = {}) = withContext(Dispatchers.IO) { mutex.withLock {
        if (_readiness.value is LegacyLibraryReadiness.Ready) { onReady(); return@withLock }
        try {
            val prepared = requireNotNull(preparedInitialization) { "Native library has not been prepared" }
            val ticket = prepared.ticket
            withContext(NonCancellable) {
                val loaded = database.transaction(ticket.profile) {
                    val current = LibraryWriteTicket(ticket.profile, ticket.generation, accountScope(), ticket.tracker, physicalProgressOrigin())
                    verify(ticket, current)
                    val state = if (legacyRevision == prepared.revision) prepared.state else readState()
                    verify(ticket, current)
                    Loaded(current, state, legacyRevision)
                }
                publishCommitted(ticket, loaded.ticket, loaded.state, loaded.revision)
                preparedInitialization = null
                _readiness.value = LegacyLibraryReadiness.Ready(loaded.ticket)
                onReady()
            }
        } catch (error: Throwable) {
            preparedInitialization = null
            _readiness.value = LegacyLibraryReadiness.Failed(error)
            throw error
        }
    } }

    internal suspend fun failInitialization(error: Throwable) = withContext(Dispatchers.IO) { mutex.withLock {
        preparedInitialization = null
        _readiness.value = LegacyLibraryReadiness.Failed(error)
    } }

    suspend fun awaitReady(ticket: LibraryWriteTicket = capture()): LibraryWriteTicket {
        return when (val state = readiness.first { it !is LegacyLibraryReadiness.Loading }) {
            is LegacyLibraryReadiness.Ready -> state.ticket.let {
                verify(ticket, it)
                LibraryWriteTicket(it.profile, it.generation, it.account, ticket.tracker, ticket.physical ?: it.physical)
            }
            is LegacyLibraryReadiness.Failed -> throw state.cause
            LegacyLibraryReadiness.Loading -> error("Unreachable library readiness")
        }
    }

    private fun verify(ticket: LibraryWriteTicket, session: LibraryWriteTicket) {
        if (ticket.generation != generation || session.generation != generation ||
            ticket.profile != activeProfile() || session.profile != ticket.profile ||
            ticket.tracker != activeTracker() ||
            ticket.account != null && ticket.account != session.account) throw StaleAccountScopeException()
    }

    private fun trackerIdentity(ticket: LibraryWriteTicket) = ticket.tracker?.let { "${it.service.name}:${it.key}" } ?: "guest"

    /** Physical clocks survive tracker reconnects; remote responses still use strict old tickets. */
    internal suspend fun <T> withPhysicalTicket(origin: LibraryWriteTicket, action: suspend (LibraryWriteTicket) -> T): T {
        repeat(2) {
            val ready = when (val state = readiness.first { it !is LegacyLibraryReadiness.Loading }) {
                is LegacyLibraryReadiness.Ready -> state.ticket
                is LegacyLibraryReadiness.Failed -> throw state.cause
                LegacyLibraryReadiness.Loading -> error("Unreachable library readiness")
            }
            if (origin.account == null || origin.profile != activeProfile() || origin.profile != ready.profile || origin.account != ready.account) {
                throw StaleAccountScopeException()
            }
            val current = LibraryWriteTicket(ready.profile, ready.generation, ready.account, activeTracker(), origin.physical)
            try { return action(current) }
            catch (stale: StaleAccountScopeException) {
                if (stale is StalePhysicalProgressException) throw stale
                if (origin.profile != activeProfile() || database.accountScope(origin.profile) != origin.account) throw stale
            }
        }
        // Repeated tracker churn is retryable storage work, not proof that a physical clock was
        // saved. The bounded playback writer retains this accepted action for a later attempt.
        throw java.io.IOException("Tracker changed while saving playback; retry the save")
    }

    /** Freeze admission before credentials change; recover the actual committed identity even on cancellation. */
    suspend fun <T> changeTracker(requeueDeviceLists: Boolean = true, action: suspend () -> T): T {
        val origin = awaitReady(capture())
        return withContext(Dispatchers.IO) { mutex.withLock {
            session(origin)
            generation++
            _readiness.value = LegacyLibraryReadiness.Loading
            val result = runCatching { action() }
            try {
                withContext(NonCancellable) {
                    val ticket = LibraryWriteTicket(origin.profile, generation, origin.account, activeTracker(), origin.physical)
                    val loaded = database.transaction(ticket.profile) {
                        val current = LibraryWriteTicket(ticket.profile, ticket.generation, accountScope(), ticket.tracker, physicalProgressOrigin())
                        verify(ticket, current)
                        synchronizeLegacyTrackerOwner(requireNotNull(current.account), trackerIdentity(ticket), requeueDeviceLists = requeueDeviceLists)
                        val state = readState()
                        verify(ticket, current)
                        Loaded(current, state, legacyRevision + if (legacyChanged) 1 else 0)
                    }
                    publishCommitted(ticket, loaded.ticket, loaded.state, loaded.revision)
                    _readiness.value = LegacyLibraryReadiness.Ready(loaded.ticket)
                }
            } catch (error: Throwable) {
                _readiness.value = LegacyLibraryReadiness.Failed(error)
                result.exceptionOrNull()?.let { if (it !== error) error.addSuppressed(it) }
                throw error
            }
            result.getOrThrow()
        } }
    }

    private fun session(ticket: LibraryWriteTicket): LibraryWriteTicket {
        val ready = _readiness.value
        if (ready is LegacyLibraryReadiness.Failed) throw ready.cause
        check(ready is LegacyLibraryReadiness.Ready) { "Local library is not ready" }
        verify(ticket, ready.ticket)
        val current = LibraryWriteTicket(ready.ticket.profile, ready.ticket.generation, ready.ticket.account, ticket.tracker, ticket.physical)
        if (current.tracker != ready.ticket.tracker) _readiness.value = LegacyLibraryReadiness.Ready(
            LibraryWriteTicket(current.profile, current.generation, current.account, current.tracker, ready.ticket.physical))
        return current
    }

    /** Memory-only publication, called from restore's onCommitted while this runtime fence is held. */
    internal fun publishPhysicalProgress(origin: PhysicalProgressOrigin) {
        val ready = _readiness.value as? LegacyLibraryReadiness.Ready ?: error("Library is not ready")
        check(ready.ticket.account == origin.account)
        _readiness.value = LegacyLibraryReadiness.Ready(LibraryWriteTicket(ready.ticket.profile, ready.ticket.generation,
            ready.ticket.account, ready.ticket.tracker, origin))
    }

    suspend fun <T> mutate(ticket: LibraryWriteTicket = capture(), onCommitted: (T) -> Unit = {},
        action: MediaDatabase.Transaction.(AccountScope) -> T): T {
        awaitReady(ticket)
        return withContext(Dispatchers.IO) { mutex.withLock {
            val current = session(ticket)
            // Once accepted into the transaction, navigation cancellation cannot strand publication.
            withContext(NonCancellable) {
                val committed = database.transaction(ticket.profile) {
                    verify(ticket, current)
                    val account = requireNotNull(current.account)
                    requireAccountScope(account)
                    val ownerChanged = synchronizeLegacyTrackerOwner(account, trackerIdentity(ticket))
                    val result = action(account)
                    val state = if (ownerChanged || legacyChanged || publishedLegacyRevision != legacyRevision) readState() else requireNotNull(cache)
                    verify(ticket, current)
                    Commit(result, state, legacyRevision + if (legacyChanged) 1 else 0)
                }
                publishCommitted(ticket, current, committed.state, committed.revision)
                // Ephemeral snapshot metadata must advance under the same publication fence.
                // The callback is memory-only; provider and launcher work belongs after return.
                onCommitted(committed.result)
                committed.result
            }
        } }
    }

    /** Clock ticks update only the cached title; external changes cause a single catch-up read. */
    suspend fun checkpoint(animeId: Int, episode: Double, positionMs: Long, durationMs: Long, privateSession: Boolean,
        ticket: LibraryWriteTicket = capture()): Boolean {
        awaitReady(ticket)
        return withContext(Dispatchers.IO) { mutex.withLock {
            val current = session(ticket)
            withContext(NonCancellable) {
                val committed = database.transaction(ticket.profile) {
                    verify(ticket, current)
                    val account = requireNotNull(current.account)
                    requireAccountScope(account)
                    val ownerChanged = synchronizeLegacyTrackerOwner(account, trackerIdentity(ticket))
                    val before = if (!ownerChanged && publishedLegacyRevision == legacyRevision) requireNotNull(cache) else readState()
                    requirePhysicalProgress(ticket.physical, com.anilili.data.model.legacyAndroidAnimeRef(animeId).target)
                    val edited = checkpointLegacyEpisode(account, animeId, episode, positionMs, durationMs, privateSession)
                    val after = if (!edited) before else {
                        val metadata = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "history:$animeId"))
                        val stamp = metadata.value.getValue("updatedAt").jsonPrimitive.long
                        before.copy(history = sortHistoryLatestFirst(before.history.map { row ->
                            if (row.anilistId != animeId) row else row.withEpisodeProgress(episode, positionMs, durationMs)
                                .copy(updatedAt = stamp, fromRemote = false)
                        }))
                    }
                    verify(ticket, current)
                    Commit(edited, after, legacyRevision + if (legacyChanged) 1 else 0)
                }
                publishCommitted(ticket, current, committed.state, committed.revision)
                committed.result
            }
        } }
    }

    suspend fun snapshot(ticket: LibraryWriteTicket = capture()): LegacyLibraryState {
        awaitReady(ticket)
        return refresh(ticket)
    }

    /** Targeted private queue reads do not reconstruct every title/list when the view is current. */
    suspend fun <T> inspect(ticket: LibraryWriteTicket = capture(), query: MediaDatabase.Transaction.() -> T): T {
        awaitReady(ticket)
        return withContext(Dispatchers.IO) { mutex.withLock {
            val current = session(ticket)
            withContext(NonCancellable) {
                val loaded = database.transaction(ticket.profile) {
                    verify(ticket, current); requireAccountScope(requireNotNull(current.account))
                    val ownerChanged = synchronizeLegacyTrackerOwner(requireNotNull(current.account), trackerIdentity(ticket))
                    val result = query()
                    val state = if (ownerChanged || legacyChanged || publishedLegacyRevision != legacyRevision) readState() else requireNotNull(cache)
                    verify(ticket, current)
                    Commit(result, state, legacyRevision + if (legacyChanged) 1 else 0)
                }
                publishCommitted(ticket, current, loaded.state, loaded.revision)
                loaded.result
            }
        } }
    }

    private suspend fun refresh(ticket: LibraryWriteTicket, onlyIfNewRevision: Boolean = false): LegacyLibraryState = withContext(Dispatchers.IO) { mutex.withLock {
        val current = session(ticket)
        // An own commit emits its revision before facade publication. An observer queued behind
        // that same mutex must not rebuild the view that the writer has already published.
        if (onlyIfNewRevision && (database.legacyChanges.value[ticket.profile] ?: 0L) <= publishedLegacyRevision &&
            trackerIdentity(current) == publishedTrackerIdentity) return@withLock requireNotNull(cache)
        val loaded = database.transaction(ticket.profile) {
            verify(ticket, current); requireAccountScope(requireNotNull(current.account))
            synchronizeLegacyTrackerOwner(requireNotNull(current.account), trackerIdentity(ticket))
            val state = readState()
            verify(ticket, current)
            Commit(Unit, state, legacyRevision + if (legacyChanged) 1 else 0)
        }
        publishCommitted(ticket, current, loaded.state, loaded.revision)
        loaded.state
    } }

    private fun publishCommitted(ticket: LibraryWriteTicket, session: LibraryWriteTicket, state: LegacyLibraryState, revision: Long) {
        verify(ticket, session)
        val identity = trackerIdentity(ticket)
        if (identity != publishedTrackerIdentity) {
            onTrackerChanged()
            publishedTrackerIdentity = identity
        }
        if (state != cache) publish(state)
        cache = state
        publishedLegacyRevision = revision
    }

    /** Includes readiness so a change during initialization cannot fall between the two emissions. */
    suspend fun observeChanges() {
        combine(database.legacyChanges, readiness) { revisions, ready -> (revisions[activeProfile()] ?: 0L) to ready }.collect { (revision, ready) ->
            if (ready is LegacyLibraryReadiness.Ready && revision > publishedLegacyRevision) {
                try { refresh(capture(), onlyIfNewRevision = true) }
                catch (error: CancellationException) { throw error }
                catch (stale: StaleAccountScopeException) {
                    try { refresh(capture(), onlyIfNewRevision = true) }
                    catch (error: CancellationException) { throw error }
                    catch (error: Throwable) {
                        if (ready.ticket.generation == generation) _readiness.value = LegacyLibraryReadiness.Failed(error)
                    }
                }
                catch (error: Throwable) {
                    if (ready.ticket.generation == generation) _readiness.value = LegacyLibraryReadiness.Failed(error)
                }
            }
        }
    }

    private class Loaded(val ticket: LibraryWriteTicket, val state: LegacyLibraryState, val revision: Long)
    private class Commit<T>(val result: T, val state: LegacyLibraryState, val revision: Long)
}
