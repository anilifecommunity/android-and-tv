package com.anilili.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** Register a setter synchronously, before its IO coroutine can be overtaken by a restart. */
internal class ProfileSettingsWrites(private val scope: CoroutineScope, private val failed: (Exception) -> Unit) {
    private val lock = Any()
    private val pending = ArrayDeque<suspend () -> Unit>()
    private val drain = Mutex()
    private var accepting = true

    fun enqueue(write: suspend () -> Unit): Boolean {
        val accepted = synchronized(lock) {
            if (!accepting || pending.size >= 256) false else { pending.addLast(write); true }
        }
        if (!accepted) { failed(IOException("Settings writes are paused or full; retry this change")); return false }
        scope.launch {
            try { drainPending() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { failed(error) }
        }
        return true
    }

    private suspend fun drainPending() = drain.withLock {
        while (true) {
            val next = synchronized(lock) { pending.firstOrNull() } ?: break
            // A failed edit stays ahead of newer edits. Retrying cannot replay an old value over
            // a newer successful value, or report success after merely waiting a fixed interval.
            next()
            synchronized(lock) { pending.removeFirst() }
        }
    }

    suspend fun quiesce() {
        synchronized(lock) { accepting = false }
        try { drainPending() }
        catch (error: Throwable) { resume(); throw error }
    }

    fun resume() { synchronized(lock) { accepting = true } }

    /** A real replacement actor cannot inherit closures accepted by its stopped predecessor. */
    fun beginActor() {
        check(drain.tryLock()) { "Settings writes from the previous actor are still running" }
        try { synchronized(lock) { pending.clear(); accepting = true } }
        finally { drain.unlock() }
    }
}

/** A fence around the existing actor, including direct suspending edits and backup restores. */
internal class ProfileSettingsDataStore(private val delegate: DataStore<Preferences>) : DataStore<Preferences> {
    private val writes = Mutex()
    private var stopped = false
    override val data get() = delegate.data
    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = writes.withLock {
        check(!stopped) { "Profile restart is pending" }
        delegate.updateData(transform)
    }

    suspend fun quiesce(transform: suspend (Preferences) -> Preferences) = writes.withLock {
        check(!stopped) { "Profile restart is pending" }
        delegate.updateData(transform)
        stopped = true
    }

    suspend fun resume() = writes.withLock { stopped = false }
}
