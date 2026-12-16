package com.anilili.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.InterruptedIOException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal open class ExportDeferred(reason: String) : CancellationException(reason)
internal class ExportDeferredForPlayback : ExportDeferred("Export yielded to playback")
internal class ExportDeferredForTransfers : ExportDeferred("Transfer handles did not drain")

/** Network handles take one permit; heavy preparation takes all permits without limiting segment concurrency. */
@OptIn(UnstableApi::class)
internal class EpisodeSavePipeline(private val drainTimeoutMillis: Long = 30_000L) {
    private val transfers = Semaphore(Int.MAX_VALUE, true)

    private fun acquireTransfer() {
        try {
            transfers.acquire()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Download interrupted while preparing an export").apply { initCause(error) }
        }
    }

    fun <T> download(block: () -> T): T {
        acquireTransfer()
        return try {
            block()
        } finally {
            transfers.release()
        }
    }

    fun source(upstream: DataSource): DataSource = object : DataSource by upstream {
        private var acquired = false

        override fun open(dataSpec: DataSpec): Long {
            check(!acquired)
            acquireTransfer()
            acquired = true
            return try {
                upstream.open(dataSpec)
            } catch (error: Throwable) {
                try {
                    upstream.close()
                } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                } finally {
                    release()
                }
                throw error
            }
        }

        override fun close() {
            try {
                upstream.close()
            } finally {
                release()
            }
        }

        private fun release() {
            if (acquired) {
                acquired = false
                transfers.release()
            }
        }
    }

    suspend fun <T> save(
        playing: StateFlow<Boolean>,
        pauseDownloads: suspend () -> Unit,
        resumeDownloads: suspend () -> Unit,
        prepare: suspend () -> Unit,
        allowOverlap: () -> Boolean,
        publish: suspend () -> T,
    ): T {
        if (playing.value) throw ExportDeferredForPlayback()
        val fenced = AtomicBoolean(false)
        var resumed = false
        suspend fun reopen() {
            if (fenced.compareAndSet(true, false)) transfers.release(Int.MAX_VALUE)
            if (!resumed) {
                resumed = true
                withContext(NonCancellable) { resumeDownloads() }
            }
        }
        try {
            coroutineScope {
                val preparation = async(start = CoroutineStart.LAZY) {
                    val drained = withTimeoutOrNull(drainTimeoutMillis) {
                        pauseDownloads()
                        runInterruptible(Dispatchers.IO) {
                            transfers.acquire(Int.MAX_VALUE)
                            fenced.set(true)
                        }
                        true
                    } ?: false
                    if (!drained) throw ExportDeferredForTransfers()
                    prepare()
                }
                val playback = launch(start = CoroutineStart.UNDISPATCHED) {
                    playing.first { it }
                    preparation.cancel(ExportDeferredForPlayback())
                }
                try {
                    preparation.await()
                } finally {
                    playback.cancelAndJoin()
                }
            }
            if (allowOverlap()) reopen()
            return publish()
        } finally {
            reopen()
        }
    }
}

internal fun exportSpaceNeeded(bytes: Long, copies: Int = 1): Long {
    require(copies > 0)
    val size = bytes.coerceAtLeast(0)
    val headroom = DownloadStorage.HEADROOM_BYTES
    return if (size > (Long.MAX_VALUE - headroom) / copies) Long.MAX_VALUE else size * copies + headroom
}

internal fun mayOverlapExportPublication(
    conservativeMemory: Boolean,
    lowMemory: Boolean,
    playing: Boolean,
    fileBytes: Long,
    cacheFreeBytes: Long,
    destinationFreeBytes: Long?,
): Boolean = !conservativeMemory && !lowMemory && !playing && fileBytes > 0 &&
    cacheFreeBytes >= exportSpaceNeeded(fileBytes, copies = 2) &&
    destinationFreeBytes != null && destinationFreeBytes >= exportSpaceNeeded(fileBytes, copies = 2)
