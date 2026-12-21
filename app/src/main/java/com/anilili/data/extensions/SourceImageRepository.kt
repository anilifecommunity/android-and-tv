package com.anilili.data.extensions

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import com.anilili.data.reading.sourcePageIds
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal const val MAX_SOURCE_IMAGE_BYTES = 16 * 1024 * 1024
internal const val MAX_SOURCE_STAGING_BYTES = 48L * 1024 * 1024

internal fun requireSourceImageDimensions(width: Int, height: Int) {
    require(width in 1..100_000 && height in 1..100_000 && width.toLong() * height <= 200_000_000) {
        "Unsupported source image dimensions"
    }
}

/** Keep a transient file or cache snapshot alive through native decoder disposal. */
internal class SourceImageFile(val file: File, val width: Int, val height: Int, private val deleteOnClose: Boolean = true,
    val contentSha256: String? = null, private val release: () -> Unit) : Closeable {
    init { require(contentSha256 == null || contentSha256.matches(Regex("[0-9a-f]{64}"))) }
    private val closed = AtomicBoolean(false)
    override fun close() { if (closed.compareAndSet(false, true)) try { if (deleteOnClose) file.delete() } finally { release() } }
    override fun toString(): String = "SourceImageFile"
}

/** No URL enters the account image loader; consumers receive only verified private image bytes. */
@OptIn(ExperimentalCoilApi::class)
internal class SourceImageRepository(context: Context, conservativeMemory: Boolean,
    private val verify: suspend (SourceResourceAuthority) -> Unit,
    private val nativeContext: suspend (SourceResourceAuthority) -> NativePlaybackContext? = { null },
    private val nativeBroker: (NativePlaybackContext) -> SourceHttpBroker = { SourceHttpBroker(privateContext = it) },
    private val managedArtwork: suspend (SourcePageImage, OutputStream) -> Boolean = { _, _ -> false },
    private val broker: () -> SourceHttpBroker = { SourceHttpBroker() }) {
    private val directory = File(requireNotNull(context.cacheDir), "source-page-staging")
    private val permits = Semaphore(if (conservativeMemory) 2 else 4)
    private val setup = Mutex()
    private var initialized = false
    private val quotaLock = Any()
    private var stagingBytes = 0L
    private val pageCache by lazy { SourcePageCache(File(context.cacheDir, SOURCE_PAGE_CACHE_DIRECTORY),
        (if (conservativeMemory) 32L else 64L) * 1024 * 1024) }

    fun clearCache() = pageCache.clear()

    private fun release(file: File?, charged: Long) {
        // Keep an undeletable file charged until startup cleanup can remove it.
        if (file == null || runCatching { !file.exists() }.getOrDefault(false)) synchronized(quotaLock) { stagingBytes -= charged }
        permits.release()
    }

    private fun initializeStagingLocked() {
        if (initialized) return
        check(directory.isDirectory || directory.mkdirs())
        require(directory.canonicalFile == File(requireNotNull(directory.parentFile).canonicalFile, directory.name))
        directory.listFiles()?.filter { it.isFile && it.name.startsWith("page-") && it.name.endsWith(".image") }?.forEach { it.delete() }
        synchronized(quotaLock) {
            stagingBytes = directory.listFiles().orEmpty().fold(0L) { sum, entry ->
                minOf(MAX_SOURCE_STAGING_BYTES + 1, sum + minOf(entry.length(), MAX_SOURCE_STAGING_BYTES + 1))
            }
        }
        initialized = true
    }

    suspend fun load(image: SourcePageImage, allowBrowser: Boolean = false): SourceImageFile {
        var handedOff: SourceImageFile? = null
        try {
            return withContext(Dispatchers.IO) {
                val authority = image.authority ?: throw IOException("Source image needs a current authority")
                suspend fun validate() { verify(authority); image.native?.chapter?.validate() }
                validate()
                val key = sourcePageCacheKey(image, authority)
                val cache = runCatching { pageCache }.getOrNull()
                val hit = cache?.let { cached(it, key, ::validate) }
                if (hit != null) { handedOff = hit; return@withContext hit }
                val fresh = stage(validate = ::validate) { output ->
                    val native = image.native
                    if (native != null) {
                        val compiled = native.chapter as? KotatsuImageChapter
                        if (allowBrowser && compiled != null) compiled.copyInteractive(native.index, output)
                        else native.chapter.copy(native.index, output)
                    } else if (!managedArtwork(image, output)) {
                        val owner = nativeContext(authority)
                        try { (if (owner == null) broker() else nativeBroker(owner)).use { it.copyImage(image, output) } }
                        finally { owner?.close() }
                    }
                }
                var snapshot: DiskCache.Snapshot? = null
                var transferred = false
                try {
                    snapshot = try { cache?.write(key, fresh.file, ::validate) }
                        catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
                    validate(); currentCoroutineContext().ensureActive()
                    val pinned = snapshot
                    val result = if (pinned == null) fresh else SourceImageFile(pinned.data.toFile(), fresh.width, fresh.height,
                        deleteOnClose = false, contentSha256 = fresh.contentSha256) {
                        try { runCatching { pinned.close() } } finally { fresh.close() }
                    }
                    handedOff = result; transferred = true; result
                } finally { if (!transferred) { runCatching { snapshot?.close() }; fresh.close() } }
            }.also { image.native?.chapter?.validate(); currentCoroutineContext().ensureActive() }
        } catch (required: SourceBrowserActionRequired) { handedOff?.close(); throw required }
        catch (cancelled: CancellationException) { handedOff?.close(); throw cancelled }
        catch (_: OutOfMemoryError) { handedOff?.close(); throw IOException("Source image could not be loaded") }
        catch (_: Exception) { handedOff?.close(); throw IOException("Source image could not be loaded") }
    }

    private suspend fun cached(cache: SourcePageCache, key: String, validate: suspend () -> Unit): SourceImageFile? {
        permits.acquire()
        var snapshot: DiskCache.Snapshot? = null
        var charged = 0L
        var transferred = false
        try {
            validate()
            snapshot = cache.read(key) ?: return null
            val target = snapshot.data.toFile()
            val dimensions = try { probe(target) }
                catch (_: Exception) { snapshot.close(); snapshot = null; runCatching { cache.remove(key) }; return null }
            val bytes = target.length()
            setup.withLock { initializeStagingLocked() }
            synchronized(quotaLock) {
                check(bytes in 1..MAX_SOURCE_IMAGE_BYTES.toLong() && stagingBytes + bytes <= MAX_SOURCE_STAGING_BYTES)
                stagingBytes += bytes; charged = bytes
            }
            validate(); currentCoroutineContext().ensureActive()
            val pinned = requireNotNull(snapshot)
            val result = SourceImageFile(target, dimensions.first, dimensions.second, deleteOnClose = false,
                contentSha256 = cache.revision(pinned)) {
                try { runCatching { pinned.close() } } finally { release(null, bytes) }
            }
            transferred = true
            return result
        } finally { if (!transferred) { runCatching { snapshot?.close() }; release(null, charged) } }
    }

    private fun probe(target: File): Pair<Int, Int> {
        val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(target.path, dimensions)
        requireSourceImageDimensions(dimensions.outWidth, dimensions.outHeight)
        var sample = 1
        while (dimensions.outWidth / sample > 256 || dimensions.outHeight / sample > 256) sample *= 2
        val probe = BitmapFactory.decodeFile(target.path, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565
        }) ?: throw IOException("Unsupported source image bytes")
        probe.recycle()
        return dimensions.outWidth to dimensions.outHeight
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
                    initializeStagingLocked()
                    val existing = directory.listFiles().orEmpty()
                    check(existing.size < 4 && existing.sumOf { it.length() } <= MAX_SOURCE_STAGING_BYTES) { "Source image cache is full" }
                    file = File.createTempFile("page-", ".image", directory)
                }
                val target = requireNotNull(file)
                val context = currentCoroutineContext()
                val digest = MessageDigest.getInstance("SHA-256")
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
                        override fun write(value: Int) = writeBounded(1) { output.write(value); digest.update(value.toByte()) }
                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            require(offset in 0..bytes.size && length >= 0 && length <= bytes.size - offset)
                            writeBounded(length) { output.write(bytes, offset, length); digest.update(bytes, offset, length) }
                        }
                    })
                }
                val dimensions = probe(target)
                validate()
                val revision = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                SourceImageFile(target, dimensions.first, dimensions.second, contentSha256 = revision) { release(target, charged) }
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

internal fun sourcePageCacheKey(image: SourcePageImage, authority: SourceResourceAuthority): String = extensionSha256(buildJsonArray {
    add(authority.profileId); add(authority.installation.ownerKey); add(authority.installation.entrySha256); add(authority.installation.lifecycle)
    add(authority.authoritySha256); add(authority.configurationSha256); add(sourcePageIds(listOf(image)).single())
    image.native?.let { add(it.chapter.generation) }
}.toString().toByteArray(Charsets.UTF_8))
