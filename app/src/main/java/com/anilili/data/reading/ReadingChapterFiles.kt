package com.anilili.data.reading

import android.content.Context
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.storageJson
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

private const val MAX_CHAPTER_MANIFEST_BYTES = 2 * 1024 * 1024
internal const val MAX_CHAPTER_TEXT_BYTES = 4 * 1024 * 1024
private val PAGE_NAME = Regex("[0-9]{5}\\.image")

@Serializable
internal data class ReadingChapterPage(val pageId: String, val name: String, val bytes: Long, val sha256: String, val crc32: Long,
    val width: Int? = null, val height: Int? = null) {
    init {
        require(IMAGE_PAGE_ID.matches(pageId) && PAGE_NAME.matches(name))
        require(bytes in 1..MAX_SOURCE_IMAGE_BYTES.toLong() && READING_DOWNLOAD_HASH.matches(sha256) && crc32 in 0..0xffffffffL)
        require((width == null) == (height == null))
        if (width != null) requireSourceImageDimensions(width, requireNotNull(height))
    }
}

@Serializable
internal data class ReadingChapterTextResource(val bytes: Long, val sha256: String, val crc32: Long, val name: String = "chapter.txt",
    val styles: List<NovelInlineStyle> = emptyList(), val illustrations: List<NovelIllustration> = emptyList()) {
    init {
        require(name == "chapter.txt" && bytes in 0..MAX_CHAPTER_TEXT_BYTES.toLong() && READING_DOWNLOAD_HASH.matches(sha256) && crc32 in 0..0xffffffffL)
        require(styles.size <= 20_000)
        var previous = 0
        for (style in styles) { require(style.start >= previous && style.end <= bytes); previous = style.end }
        require(illustrations.size <= 2000 && illustrations.zipWithNext().all { (left, right) -> left.offset <= right.offset })
        require(illustrations.all { it.offset <= bytes })
        require(bytes > 0 || illustrations.any { it.pageId != null })
    }
}

@Serializable
internal data class ReadingChapterManifest(val id: String, val kind: MediaKind, val pages: List<ReadingChapterPage>,
    val archiveBytes: Long, val archiveSha256: String, val version: Int = 1, val text: ReadingChapterTextResource? = null) {
    init {
        require(version == 1 && READING_DOWNLOAD_HASH.matches(id) && kind in READING_DOWNLOAD_KINDS)
        validateChapterResources(kind, pages, text)
        require(archiveBytes in 1..archiveLimit(pages, text) && READING_DOWNLOAD_HASH.matches(archiveSha256))
    }
    override fun toString() = "ReadingChapterManifest"
}

private fun validateChapterResources(kind: MediaKind, pages: List<ReadingChapterPage>, text: ReadingChapterTextResource?) {
    require(if (kind == MediaKind.NOVEL) text != null else text == null && pages.isNotEmpty())
    require(pages.size <= 2000 && pages.map { it.pageId }.distinct().size == pages.size)
    require(pages.map { it.name } == pages.indices.map { pageName(it) })
    if (text != null && text.illustrations.isNotEmpty()) require(text.illustrations.mapNotNull { it.pageId } == pages.map { it.pageId })
}

private fun archiveLimit(pages: List<ReadingChapterPage>, text: ReadingChapterTextResource?) =
    pages.sumOf { it.bytes } + (text?.bytes ?: 0) + 1024L * (pages.size + if (text == null) 0 else 1) + 65557

private fun pageName(index: Int): String {
    require(index in 0 until 2000)
    return String.format(Locale.ROOT, "%05d.image", index)
}

/** Private chapter bytes, separate from metadata/progress. The caller checks active profile AND account. */
internal class ReadingChapterFiles(context: Context, private val images: SourceImageRepository,
    private val verify: suspend (AccountScope) -> Unit) {
    private val root = File(context.filesDir, "reading-chapters")
    private val writes = Mutex()
    private val archiveSlots = Semaphore(2)
    private val sessions = java.util.concurrent.ConcurrentHashMap<ReadingArchiveSession, File>()
    private val sources = java.util.concurrent.ConcurrentHashMap<ReadingChapterSource, File>()

    private fun directory(account: AccountScope, record: ReadingDownload, create: Boolean = true): File {
        val owner = extensionSha256(buildJsonArray {
            add(account.profileId); add(account.binding?.accountId); add(account.binding?.remoteProfileId)
        }.toString().toByteArray(Charsets.UTF_8))
        check(root.canonicalFile == File(requireNotNull(root.parentFile).canonicalFile, root.name))
        if (create) check(root.isDirectory || root.mkdir())
        val parent = child(root, owner)
        if (create) check(parent.isDirectory || parent.mkdir())
        val result = child(parent, record.folderId)
        if (create) check(result.isDirectory || result.mkdir())
        return result
    }

    private fun child(directory: File, name: String): File = File(directory, name).also {
        check(it.canonicalFile == File(directory.canonicalFile, name))
    }

    private fun manifest(directory: File, record: ReadingDownload): ReadingChapterManifest {
        require(record.status == ReadingDownloadStatus.DONE)
        val file = child(directory, "manifest.json")
        check(file.length() in 1..MAX_CHAPTER_MANIFEST_BYTES.toLong())
        val encoded = file.inputStream().use { it.readBytesBounded(MAX_CHAPTER_MANIFEST_BYTES) }
        check(extensionSha256(encoded) == record.artifactSha256)
        return storageJson.decodeFromJsonElement<ReadingChapterManifest>(extensionJson(encoded, MAX_CHAPTER_MANIFEST_BYTES)).also {
            check(it.id == record.id && it.kind == record.ref.kind && (if (it.kind == MediaKind.NOVEL) 0 else it.pages.size) == record.pageCount && it.archiveBytes == record.bytes)
        }
    }

    /** Cheap availability checks never parse ZIPs; opening and each page read still authenticate their bytes. */
    suspend fun available(account: AccountScope, record: ReadingDownload): Boolean = try {
        guarded(account) { writes.withLock {
            val directory = directory(account, record, create = false)
            val value = manifest(directory, record)
            val archive = child(directory, "chapter.cbz")
            archive.isFile && archive.length() == value.archiveBytes
        } }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: IOException) { false }

    private suspend fun <T> guarded(account: AccountScope, block: suspend () -> T): T = try {
        withContext(Dispatchers.IO) { verify(account); block().also { verify(account) } }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw IOException("Downloaded chapter is unavailable") }

    /** A validated transient lease is copied; it is never renamed into durable storage or consumed. */
    suspend fun savePage(account: AccountScope, record: ReadingDownload, index: Int, pageId: String, image: SourceImageFile): ReadingChapterPage =
        guarded(account) { writes.withLock {
            require(record.ref.kind in READING_DOWNLOAD_KINDS && record.status != ReadingDownloadStatus.DONE)
            require(IMAGE_PAGE_ID.matches(pageId))
            val directory = directory(account, record)
            check(!child(directory, "chapter.cbz").exists() && !child(directory, "manifest.json").exists())
            val target = child(directory, pageName(index))
            val partial = child(directory, target.name + ".part")
            val receipt = child(directory, target.name + ".json")
            val receiptPart = child(directory, receipt.name + ".part")
            try {
                val copied = FileOutputStream(partial).use { output ->
                    image.file.inputStream().use { input -> copyChecked(input, output, MAX_SOURCE_IMAGE_BYTES.toLong()) }.also { output.fd.sync() }
                }
                val page = ReadingChapterPage(pageId, target.name, copied.bytes, copied.sha256, copied.crc32, image.width, image.height)
                FileOutputStream(receiptPart).use { it.write(storageJson.encodeToString(page).toByteArray(Charsets.UTF_8)); it.fd.sync() }
                verify(account)
                val existing = try { if (target.isFile) inspect(target, MAX_SOURCE_IMAGE_BYTES.toLong()) else null }
                    catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
                if (existing != copied) check(partial.renameTo(target))
                check(receiptPart.renameTo(receipt))
                page
            } finally { partial.delete(); receiptPart.delete() }
        } }

    /** Reuse only complete decodable staged bytes; mere file existence is not a resume receipt. */
    suspend fun stagedPage(account: AccountScope, record: ReadingDownload, index: Int, pageId: String): ReadingChapterPage? =
        guarded(account) { writes.withLock {
            require(IMAGE_PAGE_ID.matches(pageId))
            val directory = directory(account, record, create = false)
            val file = child(directory, pageName(index))
            val receipt = child(directory, file.name + ".json")
            if (!file.isFile || !receipt.isFile) return@withLock null
            val encoded = receipt.inputStream().use { it.readBytesBounded(8192) }
            val page = storageJson.decodeFromJsonElement<ReadingChapterPage>(extensionJson(encoded, 8192))
            check(page.name == file.name)
            if (page.pageId != pageId) return@withLock null
            val value = inspect(file, MAX_SOURCE_IMAGE_BYTES.toLong())
            check(value == page.content())
            images.stage(validate = { verify(account) }) { output ->
                file.inputStream().use { check(copyChecked(it, output, MAX_SOURCE_IMAGE_BYTES.toLong()) == value) }
            }.use { image -> check(page.width == null || page.width == image.width && page.height == image.height) }
            page
        } }

    suspend fun saveText(account: AccountScope, record: ReadingDownload, text: String, styles: List<NovelInlineStyle> = emptyList(),
        illustrations: List<NovelIllustration> = emptyList()): ReadingChapterTextResource = guarded(account) { writes.withLock {
        require(record.ref.kind == MediaKind.NOVEL && record.status != ReadingDownloadStatus.DONE)
        require((text.isNotBlank() || illustrations.any { it.pageId != null }) && text.length <= MAX_CHAPTER_TEXT_BYTES && Charsets.UTF_8.newEncoder().canEncode(text))
        validateNovelStyles(text, styles)
        validateNovelIllustrations(text, illustrations)
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_CHAPTER_TEXT_BYTES)
        val directory = directory(account, record)
        check(!child(directory, "chapter.cbz").exists() && !child(directory, "manifest.json").exists())
        val target = child(directory, "chapter.txt"); val partial = child(directory, "chapter.txt.part")
        try {
            val copied = FileOutputStream(partial).use { output ->
                bytes.inputStream().use { copyChecked(it, output, MAX_CHAPTER_TEXT_BYTES.toLong(), allowEmpty = true) }.also { output.fd.sync() }
            }
            verify(account)
            val existing = try { if (target.isFile) inspect(target, MAX_CHAPTER_TEXT_BYTES.toLong(), allowEmpty = true) else null }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            if (existing != copied) check(partial.renameTo(target))
            ReadingChapterTextResource(copied.bytes, copied.sha256, copied.crc32, styles = styles, illustrations = illustrations)
        } finally { partial.delete() }
    } }

    private suspend fun entry(account: AccountScope, directory: File, zip: ZipOutputStream, name: String, content: Content) {
        currentCoroutineContext().ensureActive(); verify(account)
        zip.putNextEntry(ZipEntry(name).apply { method = ZipEntry.STORED; size = content.bytes; compressedSize = content.bytes; crc = content.crc32 })
        child(directory, name).inputStream().use { check(copyChecked(it, zip, content.bytes, allowEmpty = content.bytes == 0L) == content) }
        zip.closeEntry()
    }

    /** Manifest is published last. Commit the returned record to the index before cleaning loose pages. */
    suspend fun publish(account: AccountScope, record: ReadingDownload, pages: List<ReadingChapterPage>, text: ReadingChapterTextResource? = null): ReadingDownload = guarded(account) {
        writes.withLock {
            require(record.status != ReadingDownloadStatus.DONE)
            validateChapterResources(record.ref.kind, pages, text)
            val directory = directory(account, record)
            val archive = child(directory, "chapter.cbz")
            val partial = child(directory, "chapter.cbz.part")
            val manifest = child(directory, "manifest.json")
            val manifestPart = child(directory, "manifest.json.part")
            try {
                if (manifest.exists()) {
                    val encoded = manifest.inputStream().use { it.readBytesBounded(MAX_CHAPTER_MANIFEST_BYTES) }
                    val value = storageJson.decodeFromJsonElement<ReadingChapterManifest>(extensionJson(encoded, MAX_CHAPTER_MANIFEST_BYTES))
                    check(value.id == record.id && value.kind == record.ref.kind && value.pages == pages && value.text == text)
                    val content = inspect(archive, value.archiveBytes)
                    check(content.bytes == value.archiveBytes && content.sha256 == value.archiveSha256)
                    return@withLock record.completed(value, encoded)
                }
                FileOutputStream(partial).use { output ->
                    ZipOutputStream(output).use { zip ->
                        pages.forEach { entry(account, directory, zip, it.name, it.content()) }
                        text?.let { entry(account, directory, zip, it.name, it.content()) }
                        zip.finish(); zip.flush(); output.fd.sync()
                    }
                }
                val content = inspect(partial, archiveLimit(pages, text))
                val value = ReadingChapterManifest(record.id, record.ref.kind, pages.toList(), content.bytes, content.sha256, text = text)
                val encoded = storageJson.encodeToString(value).toByteArray(Charsets.UTF_8)
                check(encoded.size <= MAX_CHAPTER_MANIFEST_BYTES)
                FileOutputStream(manifestPart).use { it.write(encoded); it.fd.sync() }
                verify(account)
                if (archive.exists()) check(inspect(archive, content.bytes) == content)
                else check(partial.renameTo(archive))
                check(manifestPart.renameTo(manifest))
                record.completed(value, encoded)
            } finally { partial.delete(); manifestPart.delete() }
        }
    }

    suspend fun open(account: AccountScope, record: ReadingDownload): ReadingArchiveSession {
        archiveSlots.acquire()
        var session: ReadingArchiveSession? = null
        try {
            val result = guarded(account) { writes.withLock {
                val directory = directory(account, record, create = false)
                val value = manifest(directory, record)
                val archive = child(directory, "chapter.cbz")
                // shortcut: hash the complete private archive before ZipFile; index authenticated directories if large-chapter latency warrants it.
                val modified = archive.lastModified()
                val content = inspect(archive, value.archiveBytes)
                check(content.bytes == value.archiveBytes && content.sha256 == value.archiveSha256)
                check(archive.length() == value.archiveBytes && archive.lastModified() == modified)
                val zip = ZipFile(archive)
                try {
                    zip.requireManifest(value)
                    ReadingArchiveSession(zip, archive, modified, value, images, verify = { verify(account) }, released = {
                        session?.let { sessions.remove(it) }; archiveSlots.release()
                    }).also { session = it; sessions[it] = directory }
                } catch (failure: Throwable) { zip.close(); throw failure }
            } }
            currentCoroutineContext().ensureActive()
            return result
        } catch (failure: Throwable) {
            if (session != null) session?.close() else archiveSlots.release()
            throw failure
        }
    }

    /** Authenticate once; individual reads keep their own short-lived ZIP and resource checks. */
    suspend fun source(account: AccountScope, record: ReadingDownload, verifyCurrent: suspend () -> Unit = {}): ReadingChapterSource {
        val initial = open(account, record)
        var prepared: ReadingChapterSource? = null
        try {
            val result = guarded(account) { writes.withLock {
                verifyCurrent(); initial.validate()
                val directory = directory(account, record, create = false)
                val value = manifest(directory, record)
                check(value == initial.manifest)
                val archive = child(directory, "chapter.cbz")
                val metadata = child(directory, "manifest.json")
                val modified = initial.modified
                ReadingChapterSource(archive, modified, metadata, value,
                    verify = { verify(account); verifyCurrent() },
                    open = { source -> openSource(account, record, archive, modified, value, source) },
                    released = { sources.remove(it) }).also { prepared = it; sources[it] = directory }
            } }
            result.validate(); currentCoroutineContext().ensureActive()
            return result
        } catch (failure: Throwable) { prepared?.close(); throw failure }
        finally { withContext(NonCancellable) { initial.closeAndJoin() } }
    }

    private suspend fun openSource(account: AccountScope, record: ReadingDownload, archive: File, modified: Long,
        value: ReadingChapterManifest, source: ReadingChapterSource): ReadingArchiveSession {
        archiveSlots.acquire()
        var session: ReadingArchiveSession? = null
        try {
            val result = guarded(account) { writes.withLock {
                source.validate()
                val directory = directory(account, record, create = false)
                check(archive == child(directory, "chapter.cbz") && manifest(directory, record) == value)
                val zip = ZipFile(archive)
                try {
                    zip.requireManifest(value)
                    ReadingArchiveSession(zip, archive, modified, value, images, verify = source::validate, released = {
                        session?.let { sessions.remove(it) }; archiveSlots.release()
                    }).also { session = it; sessions[it] = directory }
                } catch (failure: Throwable) { zip.close(); throw failure }
            } }
            currentCoroutineContext().ensureActive()
            return result
        } catch (failure: Throwable) {
            if (session != null) session?.close() else archiveSlots.release()
            throw failure
        }
    }

    /** A process may die after durable publication but before the metadata transaction. */
    suspend fun recoverPublished(account: AccountScope, record: ReadingDownload): ReadingDownload? {
        val candidate = guarded(account) { writes.withLock {
            val directory = directory(account, record, create = false)
            val file = child(directory, "manifest.json")
            if (!file.isFile) return@withLock null
            val encoded = file.inputStream().use { it.readBytesBounded(MAX_CHAPTER_MANIFEST_BYTES) }
            val value = storageJson.decodeFromJsonElement<ReadingChapterManifest>(extensionJson(encoded, MAX_CHAPTER_MANIFEST_BYTES))
            check(value.id == record.id && value.kind == record.ref.kind)
            record.completed(value, encoded)
        } } ?: return null
        open(account, candidate).use { }
        return candidate
    }

    /** Only after DONE commits: retain staging until the complete replacement archive authenticates. */
    suspend fun cleanupStaging(account: AccountScope, record: ReadingDownload) = guarded(account) { writes.withLock {
        val directory = directory(account, record, create = false)
        val existing = directory.listFiles().orEmpty()
        if (existing.none { it.name != "chapter.cbz" && it.name != "manifest.json" }) return@withLock
        val value = manifest(directory, record)
        val content = inspect(child(directory, "chapter.cbz"), value.archiveBytes)
        check(content.bytes == value.archiveBytes && content.sha256 == value.archiveSha256)
        verify(account)
        val names = value.pages.flatMap { listOf(it.name, it.name + ".json") } + listOfNotNull(value.text?.name)
        names.forEach { name ->
            currentCoroutineContext().ensureActive()
            val file = child(directory, name)
            check(!file.exists() || file.delete())
        }
    } }

    /** Retire every native lease before deleting only this chapter's flat, confined files. */
    suspend fun remove(account: AccountScope, record: ReadingDownload) = guarded(account) { writes.withLock {
        val directory = directory(account, record, create = false)
        if (!directory.exists()) return@withLock
        sources.entries.filter { it.value == directory }.forEach { it.key.closeAndJoin() }
        sessions.entries.filter { it.value == directory }.forEach { it.key.closeAndJoin() }
        val entries = requireNotNull(directory.listFiles())
        check(entries.size <= 4016)
        val names = Regex("([0-9]{5}\\.image(\\.json)?|chapter\\.(cbz|txt)|manifest\\.json)(\\.part)?")
        check(entries.all { names.matches(it.name) && child(directory, it.name).isFile })
        verify(account)
        entries.forEach { check(it.delete()) }
        check(directory.delete())
    } }
}

internal class ReadingArchiveSession internal constructor(private val zip: ZipFile, private val file: File, val modified: Long,
    val manifest: ReadingChapterManifest, private val images: SourceImageRepository, private val verify: suspend () -> Unit,
    private val released: () -> Unit) : Closeable {
    private val lock = Any()
    private val reads = Mutex()
    private val jobs = mutableSetOf<Job>()
    private var closed = false
    private var handleClosed = false
    private fun closeHandle() {
        if (!handleClosed) { handleClosed = true; try { zip.close() } finally { released() } }
    }
    private fun requireCurrent() = synchronized(lock) {
        check(!closed && file.isFile && file.length() == manifest.archiveBytes && file.lastModified() == modified)
    }

    suspend fun validate() { requireCurrent(); verify(); requireCurrent() }

    private suspend fun <T> read(block: suspend () -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(lock) { check(!closed); jobs.add(job) }
        try { reads.withLock { block() } }
        finally { synchronized(lock) { jobs.remove(job); if (closed && jobs.isEmpty()) closeHandle() } }
    }

    suspend fun page(index: Int): SourceImageFile {
        var lease: SourceImageFile? = null
        try {
            return read {
                val page = manifest.pages.getOrNull(index) ?: throw IOException("Downloaded page is unavailable")
                images.stage(validate = ::validate) { output ->
                    zip.getInputStream(zip.getEntry(page.name)).use { check(copyChecked(it, output, page.bytes) == page.content()) }
                }.also { lease = it; check(page.width == null || page.width == it.width && page.height == it.height) }
            }
        } catch (cancelled: CancellationException) { lease?.close(); throw cancelled }
        catch (_: Exception) { lease?.close(); throw IOException("Downloaded page is unavailable") }
    }

    suspend fun text(): String = try {
        withContext(Dispatchers.IO) { read {
            validate()
            val text = requireNotNull(manifest.text)
            val output = java.io.ByteArrayOutputStream()
            zip.getInputStream(zip.getEntry(text.name)).use { check(copyChecked(it, output, text.bytes, allowEmpty = text.bytes == 0L) == text.content()) }
            validate()
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(output.toByteArray())).toString().also {
                    validateNovelStyles(it, text.styles); validateNovelIllustrations(it, text.illustrations)
                }
        } }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw IOException("Downloaded chapter text is unavailable") }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            if (jobs.isEmpty()) closeHandle()
            jobs.toList()
        }
        active.forEach { it.cancel() }
    }
    suspend fun closeAndJoin() { close(); synchronized(lock) { jobs.toList() }.joinAll() }
    override fun toString() = "ReadingArchiveSession"
}

private data class Content(val bytes: Long, val sha256: String, val crc32: Long)
private fun ReadingDownload.completed(manifest: ReadingChapterManifest, encoded: ByteArray) = copy(status = ReadingDownloadStatus.DONE,
    pageCount = if (ref.kind == MediaKind.NOVEL) 0 else manifest.pages.size, pagesDone = if (ref.kind == MediaKind.NOVEL) 0 else manifest.pages.size, bytes = manifest.archiveBytes,
    artifactSha256 = extensionSha256(encoded), failure = null)
private fun ReadingChapterPage.content() = Content(bytes, sha256, crc32)
private fun ReadingChapterTextResource.content() = Content(bytes, sha256, crc32)
private fun ZipFile.requireManifest(value: ReadingChapterManifest) {
    val entries = entries(); var index = 0
    while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        check(index < value.pages.size + if (value.text == null) 0 else 1)
        val page = value.pages.getOrNull(index)
        val content = page?.content() ?: requireNotNull(value.text).content()
        val name = page?.name ?: requireNotNull(value.text).name
        index++
        check(!entry.isDirectory && entry.name == name && entry.method == ZipEntry.STORED &&
            entry.size == content.bytes && entry.compressedSize == content.bytes && entry.crc == content.crc32)
    }
    check(index == value.pages.size + if (value.text == null) 0 else 1)
}
private suspend fun inspect(file: File, limit: Long, allowEmpty: Boolean = false): Content = file.inputStream().use { copyChecked(it, null, limit, allowEmpty) }
private suspend fun copyChecked(input: InputStream, output: OutputStream?, limit: Long, allowEmpty: Boolean = false): Content {
    val digest = MessageDigest.getInstance("SHA-256"); val crc = CRC32()
    val buffer = ByteArray(64 * 1024); var bytes = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = input.read(buffer)
        if (count < 0) break
        check(count <= limit - bytes)
        bytes += count; digest.update(buffer, 0, count); crc.update(buffer, 0, count)
        output?.write(buffer, 0, count)
    }
    check(bytes > 0 || allowEmpty)
    return Content(bytes, digest.digest().joinToString("") { "%02x".format(it) }, crc.value)
}

private fun InputStream.readBytesBounded(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        check(count <= limit - output.size()); output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
