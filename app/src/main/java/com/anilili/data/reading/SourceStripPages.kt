package com.anilili.data.reading

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Visible bands of one source image share its guarded decoder and bounded tile cache. */
internal class SourceStripPages(private val open: suspend (Int) -> SourceTiledPage) : AutoCloseable {
    private val lock = Mutex()
    private val closed = AtomicBoolean(false)
    private val pages = mutableMapOf<Int, SourceTiledPage>()
    suspend fun acquire(index: Int): SourceTiledPage = lock.withLock {
        require(index in 0 until 2000)
        check(!closed.get()) { "Reading strip is closed" }
        pages[index]?.retainShared()?.let { return@withLock it }
        val opened = open(index)
        try {
            currentCoroutineContext().ensureActive()
            check(!closed.get()) { "Reading strip is closed" }
            pages[index] = opened
            opened
        } catch (error: Throwable) { opened.close(); throw error }
    }
    override fun close() { closed.set(true) }
}
