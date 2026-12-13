package com.anilili.data.library

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/** Ordered, bounded playback writes. Closing admits no more work but drains accepted final saves. */
internal class LibraryPlaybackWriter(private val scope: CoroutineScope, private val ticket: LibraryWriteTicket?,
    private val privateSession: () -> Boolean, private val failed: (Exception) -> Unit) {
    private class Write(val action: suspend (LibraryWriteTicket?) -> Unit, val done: CompletableDeferred<Unit>, val hidden: Boolean)
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()
    private val queue = Channel<Write>(32, onUndeliveredElement = {
        it.done.completeExceptionally(IOException("Playback history writer stopped before saving"))
    })
    init { scope.launch {
        for (write in queue) {
            try {
                if (!write.hidden) write.action(ticket)
                _saveFailed.value = false; write.done.complete(Unit)
            } catch (cancelled: CancellationException) {
                write.done.completeExceptionally(cancelled); throw cancelled
            } catch (_: com.anilili.data.storage.StaleAccountScopeException) {
                write.done.complete(Unit)
            } catch (error: Exception) {
                _saveFailed.value = true; write.done.completeExceptionally(error); failed(error)
            }
        }
    }.invokeOnCompletion { queue.cancel() } }

    fun submit(action: suspend (LibraryWriteTicket?) -> Unit): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        if (queue.trySend(Write(action, done, privateSession())).isFailure) {
            val error = IOException("Playback history queue is unavailable; retry saving")
            _saveFailed.value = true; done.completeExceptionally(error); failed(error)
        }
        return done
    }

    fun close() { queue.close() }

    /** Synchronous surface disposal may still report its final clock later in the same UI turn. */
    fun closeAfterCallbacks() { scope.launch { yield(); close() } }
}
