package com.anilili.data.reading

import com.anilili.data.model.MediaRef
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.StaleAccountScopeException
import com.anilili.data.storage.SourceHistoryWrite
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/** Weak inventory, retaining only explicitly closing actors whose final accepted save is unresolved. */
internal class ReadingProgressWriters {
    private val writers = mutableListOf<WeakReference<ReadingProgressWriter<*>>>()
    private val closing = mutableSetOf<ReadingProgressWriter<*>>()
    @Synchronized internal fun retain(writer: ReadingProgressWriter<*>) { closing += writer }
    @Synchronized internal fun release(writer: ReadingProgressWriter<*>) { closing -= writer }
    internal val hasRetained: Boolean
        @Synchronized get() = closing.isNotEmpty()
    @Synchronized fun register(writer: ReadingProgressWriter<*>) {
        writers.removeAll { it.get() == null }
        writers += WeakReference(writer)
    }
    @Synchronized private fun snapshot(): List<ReadingProgressWriter<*>> {
        writers.removeAll { it.get() == null }
        return (writers.mapNotNull { it.get() } + closing).distinct()
    }
    /** Called from the same Main dispatcher as position/flush; enqueue every barrier before awaiting. */
    suspend fun flushAll() { snapshot().mapNotNull { it.flush() }.awaitAll() }

    companion object { val process = ReadingProgressWriters() }
}

internal data class NovelProgressMark(val profileId: String, val media: MediaRef, val unitId: String, val revision: String,
    val offset: Int, val permille: Int, val stamp: Pair<String?, Long>, val account: AccountScope? = null, val imageAnchor: String? = null,
    val privateSession: Boolean = false, val history: SourceHistoryWrite? = null,
    val origin: com.anilili.data.storage.PhysicalProgressOrigin? = null)

internal data class ImageProgressMark(val profileId: String, val media: MediaRef, val unitId: String, val page: Int,
    val total: Int, val pageId: String, val fraction: Double, val stamp: Pair<String?, Long>, val account: AccountScope,
    val privateSession: Boolean = false, val history: SourceHistoryWrite? = null,
    val origin: com.anilili.data.storage.PhysicalProgressOrigin? = null)

/** Coalesce one chapter's scroll ticks; await flush before admitting the next chapter's ticks. */
internal class ReadingProgressWriter<T : Any>(private val scope: CoroutineScope, accept: (T) -> Boolean,
    save: suspend (T) -> Unit, failed: () -> Unit, private val inventory: ReadingProgressWriters = ReadingProgressWriters.process) {
    private class Write<T>(val mark: T, val completion: CompletableDeferred<Unit>? = null)
    private val queue = Channel<Write<T>>(Channel.CONFLATED, onUndeliveredElement = {
        it.completion?.completeExceptionally(CancellationException("Reader progress writer is closed"))
    })
    private var pending: T? = null
    private var barrier: Deferred<Unit>? = null
    private var lastNanos: Long? = null
    private var closing = false
    val canDiscardPending: Boolean get() = barrier?.isCompleted != false
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()

    init { inventory.register(this); scope.launch {
        for (write in queue) {
            try {
                if (accept(write.mark)) save(write.mark)
                _saveFailed.value = false
                write.completion?.complete(Unit)
                finishClose()
            } catch (cancelled: CancellationException) { write.completion?.completeExceptionally(cancelled); throw cancelled }
            catch (error: Error) { write.completion?.completeExceptionally(error); throw error }
            catch (_: StaleAccountScopeException) { _saveFailed.value = false; write.completion?.complete(Unit); finishClose() }
            catch (error: Exception) {
                if (write.completion != null && barrier === write.completion && pending == null) pending = write.mark
                _saveFailed.value = true; write.completion?.completeExceptionally(error); failed()
            }
        }
    }.invokeOnCompletion { queue.cancel() } }

    fun position(mark: T) {
        if (closing) return
        pending = mark
        if (barrier?.isCompleted == false) return
        val now = System.nanoTime()
        if (lastNanos == null || now - lastNanos!! >= 1_000_000_000L) {
            lastNanos = now; queue.trySend(Write(mark))
        }
    }

    fun flush(): Deferred<Unit>? {
        val mark = pending ?: return barrier
        pending = null; lastNanos = null
        val previous = barrier
        val done = CompletableDeferred<Unit>()
        barrier = done
        if (!scope.isActive) {
            pending = mark; _saveFailed.value = true
            done.completeExceptionally(IllegalStateException("Reader progress writer is closed"))
            return done
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                previous?.join()
                if (queue.trySend(Write(mark, done)).isFailure) {
                    if (barrier === done && pending == null) pending = mark
                    _saveFailed.value = true
                    done.completeExceptionally(IllegalStateException("Reader progress writer is closed"))
                }
            } catch (cancelled: CancellationException) { done.completeExceptionally(cancelled); throw cancelled }
        }
        return done
    }

    /** Explicit leave-without-saving after a final flush has failed; committed positions stay intact. */
    fun discardPending() {
        check(barrier?.isCompleted != false)
        pending = null; barrier = null; lastNanos = null
        _saveFailed.value = false
        finishClose()
    }

    /** Closing the UI stops admission, but its independent actor drains or retains the final save. */
    fun close(): Deferred<Unit>? {
        closing = true
        inventory.retain(this)
        val final = flush()
        finishClose()
        return final
    }

    private fun finishClose() {
        if (closing && pending == null && barrier?.isCompleted != false && !_saveFailed.value) {
            queue.close()
            inventory.release(this)
        }
    }
}
