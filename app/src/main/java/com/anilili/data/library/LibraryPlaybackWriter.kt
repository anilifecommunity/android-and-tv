package com.anilili.data.library

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/** Ordered, bounded playback writes. Closing admits no more work but drains accepted final saves. */
internal class LibraryPlaybackWriter(private val scope: CoroutineScope, private val ticket: LibraryWriteTicket?,
    private val privateSession: () -> Boolean, private val failed: (Exception) -> Unit,
    private val settled: (LibraryPlaybackWriter) -> Unit = {}) {
    internal val originTicket: LibraryWriteTicket? get() = ticket
    private class Write(val action: suspend (LibraryWriteTicket?) -> Unit, val done: CompletableDeferred<Unit>,
        val hidden: Boolean, val barrier: Boolean = false)
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()
    private val pending = ArrayDeque<Write>()
    private val processing = kotlinx.coroutines.sync.Mutex()
    private var outstanding = 0
    private var paused = false
    private var closed = false
    /** Installed by the actual surface; sampled on Main before a profile restart is admitted. */
    var beforeQuiesce: (() -> Unit)? = null
    private val queue = Channel<Write>(32, onUndeliveredElement = {
        it.done.completeExceptionally(IOException("Playback history writer stopped before saving"))
    })
    private val worker = scope.launch {
        for (write in queue) {
            processing.lock()
            try {
                retryPending()
                apply(write)
                _saveFailed.value = false; write.done.complete(Unit)
            } catch (cancelled: CancellationException) {
                write.done.completeExceptionally(cancelled); throw cancelled
            } catch (_: com.anilili.data.storage.StaleAccountScopeException) {
                outstanding--; write.done.complete(Unit)
            } catch (error: Exception) {
                if (write.barrier) outstanding-- else pending.addLast(write)
                _saveFailed.value = true; write.done.completeExceptionally(error); failed(error)
            } finally { processing.unlock() }
        }
    }.also { job -> job.invokeOnCompletion {
        queue.cancel()
        if (pending.isEmpty()) settled(this)
    } }

    private suspend fun apply(write: Write) {
        if (!write.hidden) write.action(ticket)
        outstanding--
    }

    private suspend fun retryPending() {
        while (pending.isNotEmpty()) {
            val write = pending.first()
            try { apply(write) }
            catch (_: com.anilili.data.storage.StaleAccountScopeException) { outstanding-- }
            pending.removeFirst()
        }
    }

    fun submit(action: suspend (LibraryWriteTicket?) -> Unit): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        if (paused || closed || outstanding >= 33) {
            reject(done)
        } else {
            outstanding++
            if (queue.trySend(Write(action, done, privateSession())).isFailure) {
                outstanding--; reject(done)
            }
        }
        return done
    }

    private fun reject(done: CompletableDeferred<Unit>) {
            val error = IOException("Playback history queue is unavailable; retry saving")
            _saveFailed.value = true; done.completeExceptionally(error); failed(error)
    }

    /** Capture first, stop admission, then await every accepted write and retry retained failures. */
    suspend fun quiesce() {
        if (!closed) {
            awaitQueuedWrites()
            beforeQuiesce?.invoke()
        }
        paused = true
        // This marker is accepted behind the existing queue even when ordinary admission is full.
        if (!closed) {
            awaitQueuedWrites()
        } else worker.join()
        processing.lock()
        try { retryPending(); _saveFailed.value = false }
        finally { processing.unlock() }
        if (closed) settled(this)
    }

    private suspend fun awaitQueuedWrites() {
        val marker = CompletableDeferred<Unit>()
        outstanding++
        try { queue.send(Write({}, marker, hidden = true, barrier = true)) }
        catch (error: Throwable) { outstanding--; throw error }
        marker.await()
    }

    fun resume() { paused = false }
    fun pauseAdmission() { paused = true }
    fun close() { closed = true; beforeQuiesce = null; queue.close() }

    /** Synchronous surface disposal may still report its final clock later in the same UI turn. */
    fun closeAfterCallbacks() { scope.launch { yield(); close() } }
}
