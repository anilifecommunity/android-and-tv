package com.anilili.data.reading

import com.anilili.data.extensions.SourceImageFile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Single-fetch native adaptation of the pinned page queue; only one adjacent file is retained. */
internal class SourcePagePrefetch(private val count: Int, private val fetch: suspend (Int) -> SourceImageFile,
    private val verify: suspend (Int) -> Unit) {
    private val gate = Mutex()
    private var cached: Pair<Int, SourceImageFile>? = null

    private fun drop() { val old = cached; cached = null; old?.second?.close() }

    suspend fun load(index: Int): SourceImageFile = gate.withLock {
        require(index in 0 until count)
        currentCoroutineContext().ensureActive()
        val old = cached
        cached = null
        val file = if (old != null && old.first == index) old.second else { old?.second?.close(); fetch(index) }
        try {
            verify(index)
            currentCoroutineContext().ensureActive()
            file
        } catch (error: Throwable) { file.close(); throw error }
    }

    suspend fun prefetch(index: Int) = gate.withLock {
        currentCoroutineContext().ensureActive()
        if (index !in 0 until count) { drop(); return@withLock }
        if (cached?.first == index) return@withLock
        drop()
        val file = fetch(index)
        try {
            verify(index)
            currentCoroutineContext().ensureActive()
            cached = index to file
        } catch (error: Throwable) { file.close(); throw error }
    }

    suspend fun clear() = withContext(NonCancellable + Dispatchers.IO) { gate.withLock { drop() } }
}
