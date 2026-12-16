package com.anilili.data.reading

import com.anilili.data.extensions.SourceImageFile
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*

/** A verified owned chapter identity; no ZIP slot stays occupied between resource reads. */
internal class ReadingChapterSource internal constructor(private val file: File, private val modified: Long,
    private val metadata: File, val manifest: ReadingChapterManifest, private val verify: suspend () -> Unit,
    private val open: suspend (ReadingChapterSource) -> ReadingArchiveSession,
    private val released: (ReadingChapterSource) -> Unit) : Closeable {
    private val canonical = file.canonicalFile
    private val metadataCanonical = metadata.canonicalFile
    private val metadataBytes = metadata.length()
    private val metadataModified = metadata.lastModified()
    private val lock = Any()
    private val jobs = mutableSetOf<Job>()
    private var closed = false
    private fun requireCurrent() = synchronized(lock) {
        check(!closed && file.canonicalFile == canonical && file.isFile && file.length() == manifest.archiveBytes && file.lastModified() == modified)
        check(metadata.canonicalFile == metadataCanonical && metadata.isFile && metadata.length() == metadataBytes && metadata.lastModified() == metadataModified)
    }
    suspend fun validate() = withContext(Dispatchers.IO) { requireCurrent(); verify(); requireCurrent() }
    private suspend fun <T> read(block: suspend (ReadingArchiveSession) -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(lock) { check(!closed); jobs.add(job) }
        var session: ReadingArchiveSession? = null
        try {
            validate()
            session = open(this@ReadingChapterSource)
            block(requireNotNull(session)).also { validate() }
        } finally {
            try { withContext(NonCancellable) { session?.closeAndJoin() } }
            finally { synchronized(lock) { jobs.remove(job) } }
        }
    }
    suspend fun page(index: Int): SourceImageFile {
        var lease: SourceImageFile? = null
        try { return read { it.page(index).also { image -> lease = image } } }
        catch (cancelled: CancellationException) { lease?.close(); throw cancelled }
        catch (_: Exception) { lease?.close(); throw IOException("Downloaded page is unavailable") }
    }
    suspend fun text(): String = try { read { it.text() } }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw IOException("Downloaded chapter text is unavailable") }
    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            jobs.toList()
        }
        released(this)
        active.forEach { it.cancel() }
    }
    suspend fun closeAndJoin() { close(); synchronized(lock) { jobs.toList() }.joinAll() }
    override fun toString() = "ReadingChapterSource"
}
