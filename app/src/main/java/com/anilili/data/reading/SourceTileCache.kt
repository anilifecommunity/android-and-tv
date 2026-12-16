package com.anilili.data.reading

import android.graphics.Bitmap
import android.util.LruCache
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One page's decoder is serialized; frames retain separate leases across eviction and shutdown. */
internal class SourceTileCache(private val maximumBytes: Int, private val decode: suspend (SourceTileBounds) -> Bitmap?) {
    init { require(maximumBytes >= 4) }
    private val closed = AtomicBoolean(false)
    private val mutex = Mutex()
    private val tiles = object : LruCache<SourceTileBounds, SourceBitmapLease>(maximumBytes) {
        override fun sizeOf(key: SourceTileBounds, value: SourceBitmapLease) = value.bytes
        override fun entryRemoved(evicted: Boolean, key: SourceTileBounds, oldValue: SourceBitmapLease, newValue: SourceBitmapLease?) {
            oldValue.close()
        }
    }
    val cachedBytes: Int get() = tiles.size()

    suspend fun acquire(spec: SourceTileBounds): SourceBitmapLease? = mutex.withLock {
        check(!closed.get()) { "Source tile cache is closed" }
        tiles.get(spec)?.let { return@withLock it.acquire() }
        val bitmap = decode(spec) ?: return@withLock null
        val owner = try { SourceBitmapLease.own(bitmap) }
        catch (error: Throwable) { bitmap.recycle(); throw error }
        var cached = false
        try {
            currentCoroutineContext().ensureActive()
            check(!closed.get()) { "Source tile cache is closed" }
            if (owner.bytes > maximumBytes) return@withLock null
            val frame = owner.acquire()
            try { tiles.put(spec, owner); cached = true; frame }
            catch (error: Throwable) { frame.close(); throw error }
        } finally { if (!cached) owner.close() }
    }

    suspend fun snapshot(specs: List<SourceTileBounds>): List<Pair<SourceTileBounds, SourceBitmapLease>> = mutex.withLock {
        check(!closed.get()) { "Source tile cache is closed" }
        val leases = mutableListOf<Pair<SourceTileBounds, SourceBitmapLease>>()
        try {
            specs.distinct().forEach { spec -> tiles.get(spec)?.let { leases += spec to it.acquire() } }
            leases
        } catch (error: Throwable) { leases.forEach { it.second.close() }; throw error }
    }

    suspend fun close() {
        closed.set(true)
        withContext(NonCancellable + Dispatchers.IO) { mutex.withLock { tiles.evictAll() } }
    }
}
