package com.anilili.data.reading

import com.anilili.data.model.MediaRef
import com.anilili.data.storage.AccountScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal data class NovelProgressMark(val profileId: String, val media: MediaRef, val unitId: String, val revision: String,
    val offset: Int, val permille: Int, val stamp: Pair<String?, Long>, val account: AccountScope? = null)

internal data class ImageProgressMark(val profileId: String, val media: MediaRef, val unitId: String, val page: Int,
    val total: Int, val pageId: String, val fraction: Double, val stamp: Pair<String?, Long>, val account: AccountScope)

/** Coalesce one chapter's scroll ticks; await flush before admitting the next chapter's ticks. */
internal class ReadingProgressWriter<T : Any>(scope: CoroutineScope, accept: (T) -> Boolean,
    save: suspend (T) -> Unit, failed: () -> Unit) {
    private class Write<T>(val mark: T, val completion: CompletableDeferred<Unit>? = null)
    private val queue = Channel<Write<T>>(Channel.CONFLATED)
    private var pending: T? = null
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

    fun position(mark: T) {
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
