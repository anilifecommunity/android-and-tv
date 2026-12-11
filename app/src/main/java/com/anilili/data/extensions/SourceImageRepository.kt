package com.anilili.data.extensions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

internal const val MAX_SOURCE_IMAGE_BYTES = 16 * 1024 * 1024
internal const val MAX_SOURCE_STAGING_BYTES = 48L * 1024 * 1024

internal fun requireSourceImageDimensions(width: Int, height: Int) {
    require(width in 1..100_000 && height in 1..100_000 && width.toLong() * height <= 200_000_000) {
        "Unsupported source image dimensions"
    }
}

/** A private staging file stays alive only while its native image consumer holds this lease. */
internal class SourceImageFile(val file: File, val width: Int, val height: Int, private val release: () -> Unit) : Closeable {
    private val closed = AtomicBoolean(false)
    override fun close() { if (closed.compareAndSet(false, true)) try { file.delete() } finally { release() } }
    override fun toString(): String = "SourceImageFile"
}

/** No URL enters the account image loader; consumers receive only verified private image bytes. */
internal class SourceImageRepository(context: Context, conservativeMemory: Boolean,
    private val verify: suspend (SourceResourceAuthority) -> Unit,
    private val broker: () -> SourceHttpBroker = { SourceHttpBroker() }) {
    private val directory = File(requireNotNull(context.cacheDir), "source-page-staging")
    private val permits = Semaphore(if (conservativeMemory) 2 else 4)
    private val setup = Mutex()
    private var initialized = false
    private val quotaLock = Any()
    private var stagingBytes = 0L

    private fun release(file: File?, charged: Long) {
        // Keep an undeletable file charged until startup cleanup can remove it.
        if (file == null || runCatching { !file.exists() }.getOrDefault(false)) synchronized(quotaLock) { stagingBytes -= charged }
        permits.release()
    }

    suspend fun load(image: SourcePageImage): SourceImageFile {
        val authority = image.authority ?: throw IOException("Source image needs a current authority")
        return stage(validate = { verify(authority) }) { output -> broker().use { it.copyImage(image, output) } }
    }

    /** Trusted native byte producers share validation and staging; source results never grant file access. */
    internal suspend fun stage(validate: suspend () -> Unit, copy: suspend (OutputStream) -> Unit): SourceImageFile {
        validate()
        permits.acquire()
        var file: File? = null
        var charged = 0L
        fun discard() { runCatching { file?.delete() }; release(file, charged) }
        try {
            val result = withContext(Dispatchers.IO) {
                validate()
                setup.withLock {
                    if (!initialized) {
                        check(directory.isDirectory || directory.mkdirs())
                        require(directory.canonicalFile == File(requireNotNull(directory.parentFile).canonicalFile, directory.name))
                        directory.listFiles()?.filter { it.isFile && it.name.startsWith("page-") && it.name.endsWith(".image") }
                            ?.forEach { it.delete() }
                        synchronized(quotaLock) {
                            stagingBytes = directory.listFiles().orEmpty().fold(0L) { sum, entry ->
                                minOf(MAX_SOURCE_STAGING_BYTES + 1, sum + minOf(entry.length(), MAX_SOURCE_STAGING_BYTES + 1))
                            }
                        }
                        initialized = true
                    }
                    val existing = directory.listFiles().orEmpty()
                    check(existing.size < 4 && existing.sumOf { it.length() } <= MAX_SOURCE_STAGING_BYTES) { "Source image cache is full" }
                    file = File.createTempFile("page-", ".image", directory)
                }
                val target = requireNotNull(file)
                val context = currentCoroutineContext()
                target.outputStream().use { output ->
                    copy(object : OutputStream() {
                        private fun writeBounded(count: Int, write: () -> Unit) {
                            context.ensureActive()
                            synchronized(quotaLock) {
                                check(charged + count <= MAX_SOURCE_IMAGE_BYTES && stagingBytes + count <= MAX_SOURCE_STAGING_BYTES)
                                charged += count; stagingBytes += count
                                write()
                            }
                        }
                        override fun write(value: Int) = writeBounded(1) { output.write(value) }
                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            require(offset in 0..bytes.size && length >= 0 && length <= bytes.size - offset)
                            writeBounded(length) { output.write(bytes, offset, length) }
                        }
                    })
                }
                val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(target.path, dimensions)
                requireSourceImageDimensions(dimensions.outWidth, dimensions.outHeight)
                var sample = 1
                while (dimensions.outWidth / sample > 256 || dimensions.outHeight / sample > 256) sample *= 2
                val probe = BitmapFactory.decodeFile(target.path, BitmapFactory.Options().apply {
                    inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565
                }) ?: throw IOException("Unsupported source image bytes")
                probe.recycle()
                validate()
                SourceImageFile(target, dimensions.outWidth, dimensions.outHeight) { release(target, charged) }
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (cancelled: CancellationException) {
            discard(); throw cancelled
        } catch (_: OutOfMemoryError) {
            discard(); throw IOException("Source image could not be loaded")
        } catch (_: Exception) {
            discard(); throw IOException("Source image could not be loaded")
        }
    }
}
