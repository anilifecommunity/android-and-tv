package com.anilili.data.extensions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

internal const val MAX_SOURCE_IMAGE_BYTES = 16 * 1024 * 1024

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

    suspend fun load(image: SourcePageImage): SourceImageFile {
        val authority = image.authority ?: throw IOException("Source image needs a current authority")
        verify(authority)
        permits.acquire()
        var file: File? = null
        try {
            val result = withContext(Dispatchers.IO) {
                verify(authority)
                setup.withLock {
                    if (!initialized) {
                        check(directory.isDirectory || directory.mkdirs())
                        require(directory.canonicalFile == File(requireNotNull(directory.parentFile).canonicalFile, directory.name))
                        directory.listFiles()?.filter { it.isFile && it.name.startsWith("page-") && it.name.endsWith(".image") }
                            ?.forEach { it.delete() }
                        initialized = true
                    }
                    val existing = directory.listFiles().orEmpty()
                    check(existing.size < 4 && existing.sumOf { it.length() } <= 48L * 1024 * 1024) { "Source image cache is full" }
                    file = File.createTempFile("page-", ".image", directory)
                }
                val target = requireNotNull(file)
                broker().use { http -> target.outputStream().use { output -> http.copyImage(image, output) } }
                val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(target.path, dimensions)
                requireSourceImageDimensions(dimensions.outWidth, dimensions.outHeight)
                var sample = 1
                while (dimensions.outWidth / sample > 256 || dimensions.outHeight / sample > 256) sample *= 2
                val probe = BitmapFactory.decodeFile(target.path, BitmapFactory.Options().apply {
                    inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565
                }) ?: throw IOException("Unsupported source image bytes")
                probe.recycle()
                verify(authority)
                SourceImageFile(target, dimensions.outWidth, dimensions.outHeight, permits::release)
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (cancelled: CancellationException) {
            file?.delete(); permits.release(); throw cancelled
        } catch (_: OutOfMemoryError) {
            file?.delete(); permits.release(); throw IOException("Source image could not be loaded")
        } catch (_: Exception) {
            file?.delete(); permits.release(); throw IOException("Source image could not be loaded")
        }
    }
}
