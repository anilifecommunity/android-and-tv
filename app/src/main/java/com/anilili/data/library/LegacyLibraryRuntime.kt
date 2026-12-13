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
    internal val account: AccountScope?) {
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
) {
    private val mutex = Mutex()
    private val _readiness = MutableStateFlow<LegacyLibraryReadiness>(LegacyLibraryReadiness.Loading)
    val readiness = _readiness.asStateFlow()
    @Volatile private var generation = 0L
    @Volatile private var publishedRevision = -1L
    private var cache: LegacyLibraryState? = null

    fun capture(): LibraryWriteTicket {
        val profile = activeProfile()
        val ready = (_readiness.value as? LegacyLibraryReadiness.Ready)?.ticket
        return LibraryWriteTicket(profile, generation, ready?.account?.takeIf { ready.profile == profile })
    }

    suspend fun initialize(snapshot: LegacyMediaSnapshot) = initialize { snapshot }

    suspend fun initialize(loadSnapshot: suspend () -> LegacyMediaSnapshot) = withContext(Dispatchers.IO) {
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
                    val session = LibraryWriteTicket(ticket.profile, ticket.generation, account)
                    verify(ticket, session)
                    Loaded(session, readState(), database.changes.value)
                }
                verify(ticket, loaded.ticket)
                publish(loaded.state)
                cache = loaded.state
                publishedRevision = loaded.revision
                _readiness.value = LegacyLibraryReadiness.Ready(loaded.ticket)
            } catch (error: Throwable) {
                _readiness.value = LegacyLibraryReadiness.Failed(error)
                throw error
            }
        }
    }

    suspend fun awaitReady(ticket: LibraryWriteTicket = capture()): LibraryWriteTicket {
        return when (val state = readiness.first { it !is LegacyLibraryReadiness.Loading }) {
            is LegacyLibraryReadiness.Ready -> state.ticket.also { verify(ticket, it) }
            is LegacyLibraryReadiness.Failed -> throw state.cause
            LegacyLibraryReadiness.Loading -> error("Unreachable library readiness")
        }
    }

    private fun verify(ticket: LibraryWriteTicket, session: LibraryWriteTicket) {
        if (ticket.generation != generation || session.generation != generation ||
            ticket.profile != activeProfile() || session.profile != ticket.profile ||
            ticket.account != null && ticket.account != session.account) throw StaleAccountScopeException()
    }

    private fun session(ticket: LibraryWriteTicket): LibraryWriteTicket {
        val ready = _readiness.value
        if (ready is LegacyLibraryReadiness.Failed) throw ready.cause
        check(ready is LegacyLibraryReadiness.Ready) { "Local library is not ready" }
        verify(ticket, ready.ticket)
        return ready.ticket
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
                    val result = action(account)
                    verify(ticket, current)
                    Commit(result, readState(), database.changes.value + if (changed) 1 else 0)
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
                    val before = if (publishedRevision == database.changes.value) requireNotNull(cache) else readState()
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
                    Commit(edited, after, database.changes.value + if (changed) 1 else 0)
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

    private suspend fun refresh(ticket: LibraryWriteTicket): LegacyLibraryState = withContext(Dispatchers.IO) { mutex.withLock {
        val current = session(ticket)
        val loaded = database.transaction(ticket.profile) {
            verify(ticket, current); requireAccountScope(requireNotNull(current.account))
            Commit(Unit, readState(), database.changes.value)
        }
        publishCommitted(ticket, current, loaded.state, loaded.revision)
        loaded.state
    } }

    private fun publishCommitted(ticket: LibraryWriteTicket, session: LibraryWriteTicket, state: LegacyLibraryState, revision: Long) {
        verify(ticket, session)
        if (state != cache) publish(state)
        cache = state
        publishedRevision = revision
    }

    /** Includes readiness so a change during initialization cannot fall between the two emissions. */
    suspend fun observeChanges() {
        combine(database.changes, readiness) { revision, ready -> revision to ready }.collect { (revision, ready) ->
            if (ready is LegacyLibraryReadiness.Ready && revision > publishedRevision) {
                try { refresh(ready.ticket) }
                catch (error: CancellationException) { throw error }
                catch (error: Throwable) {
                    if (ready.ticket.generation == generation) _readiness.value = LegacyLibraryReadiness.Failed(error)
                }
            }
        }
    }

    private class Loaded(val ticket: LibraryWriteTicket, val state: LegacyLibraryState, val revision: Long)
    private class Commit<T>(val result: T, val state: LegacyLibraryState, val revision: Long)
}
