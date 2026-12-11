package com.anilili.data.reading

import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.extensions.*
import com.anilili.data.model.ReadingDownload
import com.anilili.data.model.READING_DOWNLOAD_HASH
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.storageJson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
internal data class ReadingDownloadJob(val route: String, val locator: String, val configurationSha256: String, val scanlator: String? = null) {
    init {
        require(route.length in 1..128 && route.none { it < ' ' })
        require(locator.length in 1..8192 && Charsets.UTF_8.newEncoder().canEncode(locator))
        require(READING_DOWNLOAD_HASH.matches(configurationSha256))
        require(scanlator == null || scanlator.length <= 1024 && Charsets.UTF_8.newEncoder().canEncode(scanlator))
    }
    fun unit(account: AccountScope, record: ReadingDownload) = SourceMediaUnit(account.profileId, configurationSha256, record.ref,
        record.unitId, locator, record.title, record.sourceOrdinal, null, scanlator, null, null, null, null, null).also {
        check(readingDownloadId(record.sourceOwnerKey, it) == record.id)
    }
    override fun toString() = "ReadingDownloadJob"
}

/** Secret locators live outside the portable/index schema and use the existing profile token key. */
internal class ReadingDownloadJobs(private val context: Context, private val verify: suspend (AccountScope) -> Unit) {
    private val mutex = Mutex()
    private val root = File(context.filesDir, "reading-download-jobs")
    private fun file(account: AccountScope, record: ReadingDownload): File {
        val key = extensionSha256(buildJsonArray {
            add(account.profileId); add(account.binding?.accountId); add(account.binding?.remoteProfileId); add(record.id); add(record.folderId)
        }.toString().toByteArray(Charsets.UTF_8))
        check(root.canonicalFile == File(requireNotNull(root.parentFile).canonicalFile, root.name))
        check(root.isDirectory || root.mkdir())
        return File(root, "$key.job").also { check(it.canonicalFile == File(root.canonicalFile, it.name)) }
    }
    private fun cipher(file: File) = SecureTokenStore(context, "reading-job:${file.name}")
    private suspend fun <T> guarded(account: AccountScope, block: suspend () -> T): T = try {
        withContext(Dispatchers.IO) { mutex.withLock { verify(account); block().also { verify(account) } } }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw IOException("Download source information is unavailable") }

    suspend fun save(account: AccountScope, record: ReadingDownload, job: ReadingDownloadJob) = guarded(account) {
        job.unit(account, record)
        val file = file(account, record)
        val partial = File(root, file.name + ".part")
        check(partial.canonicalFile == File(root.canonicalFile, partial.name))
        try {
            val text = storageJson.encodeToString(job)
            check(text.toByteArray(Charsets.UTF_8).size <= 32768)
            val encrypted = cipher(file).encrypt(text).toByteArray(Charsets.UTF_8)
            FileOutputStream(partial).use { it.write(encrypted); it.fd.sync() }
            verify(account)
            check(partial.renameTo(file))
        } finally { partial.delete() }
    }

    suspend fun load(account: AccountScope, record: ReadingDownload): ReadingDownloadJob = guarded(account) {
        val file = file(account, record)
        check(file.length() in 1..65536)
        val encrypted = file.inputStream().use { input ->
            val bytes = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer); if (count < 0) break
                check(count <= 65536 - bytes.size()); bytes.write(buffer, 0, count)
            }
            bytes.toString(Charsets.UTF_8.name())
        }
        val text = cipher(file).decrypt(encrypted)
        storageJson.decodeFromJsonElement<ReadingDownloadJob>(extensionJson(text.toByteArray(Charsets.UTF_8), 32768)).also { it.unit(account, record) }
    }

    suspend fun remove(account: AccountScope, record: ReadingDownload) = guarded(account) {
        val file = file(account, record)
        check(!file.exists() || file.delete())
    }
}
