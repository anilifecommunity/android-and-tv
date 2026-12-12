package com.anilili.data.reading

import android.content.Context
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.playback.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ReadingNovelExport(private val context: Context, private val files: ReadingChapterFiles,
    private val verify: suspend (AccountScope, ReadingDownload) -> Unit) {
    private val operation = Mutex()

    suspend fun save(account: AccountScope, chapters: List<ReadingDownload>, includeNumber: Boolean,
        progress: (Int, Int) -> Unit): PublishedFile = withContext(Dispatchers.IO) { operation.withLock {
        require(chapters.size in 1..20_000 && chapters.map { it.id }.toSet().size == chapters.size)
        val first = chapters.first()
        require(chapters.all { it.ref.kind == MediaKind.NOVEL && it.status == ReadingDownloadStatus.DONE &&
            it.ref == first.ref && it.sourceOwnerKey == first.sourceOwnerKey && it.groupId == first.groupId })
        if (first.groupId == null) require(chapters.size == 1)
        chapters.forEach { verify(account, it) }
        val location = DownloadLocations.current(context)
        val directory = File(DownloadLocations.scratchDirectory(context, location), "reading-${UUID.randomUUID()}")
        check(directory.mkdir())
        val output = File(directory, "book.epub")
        var published: PublishedFile? = null
        var accepted = false
        var opened: ReadingArchiveSession? = null
        try {
            NovelEpub.write(output, first.seriesTitle, chapters.map { EpubChapter(it.title, it.sourceOrdinal) }, includeNumber,
                verify = { currentCoroutineContext().ensureActive(); verify(account, first) },
                load = { index ->
                    val chapter = chapters[index]; verify(account, chapter)
                    opened?.closeAndJoin()
                    if (index > 0) progress(index, chapters.size)
                    val session = files.open(account, chapter).also { opened = it }
                    val descriptor = requireNotNull(session.manifest.text)
                    EpubText(session.text(), descriptor.styles, descriptor.illustrations, session).also { verify(account, chapter) }
                })
            opened?.closeAndJoin(); opened = null
            progress(chapters.size, chapters.size)
            chapters.forEach { verify(account, it) }
            val free = DownloadLocations.freeBytes(context, location)
            check(free == null || free >= output.length() + 1024 * 1024)
            val folder = epubFileStem(first.seriesTitle)
            val name = DownloadLocationFiles.uniqueFileName(context, location, folder, folder, "epub")
            currentCoroutineContext().ensureActive()
            published = DownloadLocationFiles.publish(context, output, location, folder, name, "application/epub+zip")
            currentCoroutineContext().ensureActive(); chapters.forEach { verify(account, it) }
            accepted = true
            requireNotNull(published)
        } finally {
            try {
                withContext(NonCancellable) {
                    try { opened?.closeAndJoin() }
                    finally { if (!accepted) published?.let { DownloadLocationFiles.delete(context, it.uri) } }
                }
            } finally {
                output.delete(); directory.listFiles().orEmpty().filter { it.name.startsWith("epub-") && it.name.endsWith(".part") }.forEach { it.delete() }
                directory.delete()
            }
        }
    } }
}

/** Leave room for collision suffixes and the extension on FAT/SAF destinations. */
internal fun epubFileStem(title: String): String = buildString {
    var bytes = 0; var offset = 0
    while (offset < title.length) {
        val point = title.codePointAt(offset)
        offset += Character.charCount(point)
        val safe = if (point < 32 || point == 127 || point in 0xD800..0xDFFF || point <= 0xffff && point.toChar() in "<>:\"/\\|?*") "_" else String(Character.toChars(point))
        val size = safe.toByteArray(Charsets.UTF_8).size
        if (bytes + size > 120) break
        append(safe); bytes += size
    }
}.trim().trim('.').trim().ifEmpty { "Novel" }
