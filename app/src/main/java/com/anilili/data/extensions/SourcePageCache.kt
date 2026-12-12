package com.anilili.data.extensions

import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val SOURCE_PAGE_CACHE_DIRECTORY = "reading-pages"

/** Coil owns publication/LRU/locked snapshots; receipts contain no source locators or headers. */
@OptIn(ExperimentalCoilApi::class)
internal class SourcePageCache(private val directory: File, maximumBytes: Long) {
    private val disk: DiskCache
    init {
        check(directory.canonicalFile == File(requireNotNull(directory.parentFile).canonicalFile, directory.name))
        disk = DiskCache.Builder().directory(directory).maxSizeBytes(maximumBytes).build()
    }

    suspend fun read(key: String): DiskCache.Snapshot? {
        require(KEY.matches(key))
        val snapshot = try { disk.openSnapshot(key) } catch (_: Exception) { null } ?: return null
        try {
            val receipt = snapshot.metadata.toFile()
            check(receipt.length() in 1..256)
            val fields = receipt.readText(Charsets.US_ASCII).split('\n')
            check(fields.size == 3 && fields[0] == "1" && KEY.matches(fields[2]))
            val content = content(snapshot.data.toFile())
            check(content.first.toString() == fields[1] && content.second == fields[2])
            return snapshot
        } catch (cancelled: kotlinx.coroutines.CancellationException) { runCatching { snapshot.close() }; throw cancelled }
        catch (_: Exception) { runCatching { snapshot.close() }; runCatching { disk.remove(key) }; return null }
    }

    suspend fun write(key: String, source: File, validate: suspend () -> Unit): DiskCache.Snapshot? {
        require(KEY.matches(key))
        check(source.length() in 1..MAX_SOURCE_IMAGE_BYTES.toLong())
        if (requireNotNull(directory.parentFile).usableSpace < source.length() + 1024 * 1024) return null
        val editor = disk.openEditor(key) ?: return null
        var committed = false
        try {
            val content = FileOutputStream(editor.data.toFile()).use { output -> content(source, output).also { output.fd.sync() } }
            FileOutputStream(editor.metadata.toFile()).use { output ->
                output.write("1\n${content.first}\n${content.second}".toByteArray(Charsets.US_ASCII)); output.fd.sync()
            }
            currentCoroutineContext().ensureActive(); validate()
            val snapshot = editor.commitAndOpenSnapshot()
            committed = true
            return snapshot
        } finally { if (!committed) runCatching { editor.abort() } }
    }

    fun remove(key: String) { require(KEY.matches(key)); disk.remove(key) }
    fun clear() = disk.clear()

    /** read/write already authenticated these immutable snapshot bytes; reuse the receipt. */
    fun revision(snapshot: DiskCache.Snapshot): String {
        val receipt = snapshot.metadata.toFile()
        check(receipt.length() in 1..256)
        val fields = receipt.readText(Charsets.US_ASCII).split('\n')
        check(fields.size == 3 && fields[0] == "1" && KEY.matches(fields[2]))
        return fields[2]
    }

    private suspend fun content(file: File, output: OutputStream? = null): Pair<Long, String> {
        val expected = file.length()
        check(expected in 1..MAX_SOURCE_IMAGE_BYTES.toLong())
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val size = input.read(buffer)
                if (size < 0) break
                check(count + size <= expected)
                output?.write(buffer, 0, size); digest.update(buffer, 0, size); count += size
            }
        }
        check(count == expected)
        return count to digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private companion object { val KEY = Regex("[0-9a-f]{64}") }
}
