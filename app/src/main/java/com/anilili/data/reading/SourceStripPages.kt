package com.anilili.data.reading

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Visible bands of one source image share its guarded decoder and bounded tile cache. */
internal class SourceStripPages(private val open: suspend (String) -> SourceTiledPage) : AutoCloseable {
    private val lock = Mutex()
    private val closed = AtomicBoolean(false)
    private val pages = mutableMapOf<String, SourceTiledPage>()
    suspend fun acquire(key: String): SourceTiledPage = lock.withLock {
        require(IMAGE_PAGE_ID.matches(key))
        check(!closed.get()) { "Reading strip is closed" }
        pages[key]?.retainShared()?.let { return@withLock it }
        if (pages.size >= 6000) pages.entries.removeAll { it.value.isRetired() }
        check(pages.size < 6000) { "Reading strip is full" }
        val opened = open(key)
        try {
            currentCoroutineContext().ensureActive()
            check(!closed.get()) { "Reading strip is closed" }
            pages[key] = opened
            opened
        } catch (error: Throwable) { opened.close(); throw error }
    }
    override fun close() { closed.set(true) }
}
