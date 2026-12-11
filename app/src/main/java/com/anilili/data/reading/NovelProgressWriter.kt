package com.anilili.data.reading

import com.anilili.data.model.MediaRef
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal data class NovelProgressMark(val profileId: String, val media: MediaRef, val unitId: String, val revision: String,
    val offset: Int, val permille: Int, val stamp: Pair<String?, Long>)

/** Coalesce one chapter's scroll ticks; await flush before admitting the next chapter's ticks. */
internal class NovelProgressWriter(scope: CoroutineScope, accept: (NovelProgressMark) -> Boolean,
    save: suspend (NovelProgressMark) -> Unit, failed: () -> Unit) {
    private class Write(val mark: NovelProgressMark, val completion: CompletableDeferred<Unit>? = null)
    private val queue = Channel<Write>(Channel.CONFLATED)
    private var pending: NovelProgressMark? = null
    private var barrier: Deferred<Unit>? = null
    private var lastNanos: Long? = null

    init { scope.launch {
        try {
            for (write in queue) {
                try {
                    if (accept(write.mark)) save(write.mark)
                    write.completion?.complete(Unit)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { write.completion?.completeExceptionally(error); failed() }
            }
        } finally { queue.cancel() }
    } }

    fun position(mark: NovelProgressMark) {
        pending = mark
        val now = System.nanoTime()
        if (lastNanos == null || now - lastNanos!! >= 1_000_000_000L) {
            lastNanos = now; queue.trySend(Write(mark))
        }
    }

    fun flush(): Deferred<Unit>? {
        pending?.let {
            val done = CompletableDeferred<Unit>()
            barrier = done
            if (queue.trySend(Write(it, done)).isFailure) done.completeExceptionally(IllegalStateException("Reader progress writer is closed"))
        }
        pending = null; lastNanos = null
        return barrier
    }
}
