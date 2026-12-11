package com.anilili.data.reading

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Cache eviction must not recycle a bitmap still held by the native view's current frame. */
internal class SourceBitmapLease private constructor(private val shared: Shared) : AutoCloseable {
    private class Shared(val bitmap: Bitmap) { val references = AtomicInteger(1) }
    private val closed = AtomicBoolean(false)
    val bitmap: Bitmap get() { check(!closed.get()) { "Source bitmap lease is closed" }; return shared.bitmap }
    val bytes: Int get() = bitmap.allocationByteCount

    fun acquire(): SourceBitmapLease {
        check(!closed.get()) { "Source bitmap lease is closed" }
        while (true) {
            val count = shared.references.get()
            check(count > 0) { "Source bitmap is released" }
            if (shared.references.compareAndSet(count, count + 1)) return SourceBitmapLease(shared)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true) && shared.references.decrementAndGet() == 0) shared.bitmap.recycle()
    }

    override fun toString() = "SourceBitmapLease"

    companion object {
        fun own(bitmap: Bitmap): SourceBitmapLease {
            require(!bitmap.isRecycled && bitmap.byteCount > 0)
            return SourceBitmapLease(Shared(bitmap))
        }
    }
}
