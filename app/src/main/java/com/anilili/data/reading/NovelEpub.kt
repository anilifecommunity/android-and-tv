package com.anilili.data.reading

import android.util.Xml
import android.graphics.BitmapFactory
import com.anilili.data.model.NovelInlineStyle
import com.anilili.data.model.validateNovelStyles
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlSerializer

internal data class EpubChapter(val title: String, val number: String? = null)
/** The caller retains the owned archive until the next chapter load or write completion. */
internal class EpubText(val text: String, val styles: List<NovelInlineStyle> = emptyList(),
    val illustrations: List<NovelIllustration> = emptyList(), val archive: ReadingArchiveSession? = null) {
    override fun toString() = "EpubText"
}

internal fun epubChapterTitle(chapter: EpubChapter, includeNumber: Boolean): String {
    val number = chapter.number?.takeIf { it.length <= 64 && Regex("[0-9]+(?:\\.[0-9]+)?").matches(it) }
        ?.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString()
    if (!includeNumber || number == null) return chapter.title
    val prefix = Regex("^(?:(?:chapter|chap|ch|episode|ep|#)[\\s.:#-]*)?${Regex.escape(number)}(?:\\D|$)", RegexOption.IGNORE_CASE)
    return if (prefix.containsMatchIn(chapter.title)) chapter.title else "Chapter $number: ${chapter.title}"
}

/** Encodes owned plaintext as XHTML; provider text is never interpreted as markup. */
internal object NovelEpub {
    private const val XHTML = "http://www.w3.org/1999/xhtml"
    private const val OPF = "http://www.idpf.org/2007/opf"
    private const val DC = "http://purl.org/dc/elements/1.1/"
    private const val NCX = "http://www.daisy.org/z3986/2005/ncx/"
    private const val EPUB = "http://www.idpf.org/2007/ops"
    private const val CONTAINER = "urn:oasis:names:tc:opendocument:xmlns:container"

    suspend fun write(output: File, title: String, chapters: List<EpubChapter>, includeNumber: Boolean,
        verify: suspend () -> Unit, load: suspend (Int) -> EpubText) = withContext(Dispatchers.IO) {
        require(chapters.size in 1..20_000 && title.length in 1..1024 && chapters.all { it.title.length in 1..1024 })
        check(!output.exists())
        val identifier = "urn:uuid:${UUID.randomUUID()}"
        val modified = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val titles = chapters.map { xmlText(epubChapterTitle(it, includeNumber)) }
        require(xmlText(title).isNotBlank() && titles.all { it.isNotBlank() })
        val partial = File.createTempFile("epub-", ".part", requireNotNull(output.parentFile))
        val imageItems = mutableListOf<Pair<String, String>>()
        val imageBuffer = ByteArray(64 * 1024)
        try {
            verify()
            FileOutputStream(partial).use { raw -> ZipOutputStream(raw).use { zip ->
                val mimetype = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zip.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED; size = mimetype.size.toLong(); compressedSize = size
                    crc = CRC32().apply { update(mimetype) }.value
                })
                zip.write(mimetype); zip.closeEntry()
                zip.xml("META-INF/container.xml", CONTAINER, "container") {
                    attribute(null, "version", "1.0")
                    element(CONTAINER, "rootfiles") { element(CONTAINER, "rootfile") {
                        attribute(null, "full-path", "OEBPS/content.opf"); attribute(null, "media-type", "application/oebps-package+xml")
                    } }
                }
                zip.xml("OEBPS/nav.xhtml", XHTML, "html") {
                    setPrefix("epub", EPUB)
                    element(XHTML, "head") { element(XHTML, "title") { text(xmlText(title)) } }
                    element(XHTML, "body") { element(XHTML, "nav") {
                        attribute(EPUB, "type", "toc"); attribute(null, "id", "toc")
                        element(XHTML, "h1") { text("Contents") }
                        element(XHTML, "ol") { titles.forEachIndexed { index, name ->
                            element(XHTML, "li") { element(XHTML, "a") { attribute(null, "href", chapterFile(index)); text(xmlText(name)) } }
                        } }
                    } }
                }
                zip.xml("OEBPS/toc.ncx", NCX, "ncx") {
                    attribute(null, "version", "2005-1")
                    element(NCX, "head") {
                        listOf("dtb:uid" to identifier, "dtb:depth" to "1", "dtb:totalPageCount" to "0", "dtb:maxPageNumber" to "0").forEach { (key, value) ->
                            element(NCX, "meta") { attribute(null, "name", key); attribute(null, "content", value) }
                        }
                    }
                    element(NCX, "docTitle") { element(NCX, "text") { text(xmlText(title)) } }
                    element(NCX, "navMap") { titles.forEachIndexed { index, name -> element(NCX, "navPoint") {
                        attribute(null, "id", "ch${index + 1}"); attribute(null, "playOrder", "${index + 1}")
                        element(NCX, "navLabel") { element(NCX, "text") { text(xmlText(name)) } }
                        element(NCX, "content") { attribute(null, "src", chapterFile(index)) }
                    } } }
                }
                for (index in chapters.indices) {
                    currentCoroutineContext().ensureActive(); verify()
                    val content = load(index)
                    val body = content.text
                    require(body.length <= MAX_CHAPTER_TEXT_BYTES && Charsets.UTF_8.newEncoder().canEncode(body) &&
                        body.toByteArray(Charsets.UTF_8).size <= MAX_CHAPTER_TEXT_BYTES)
                    validateNovelStyles(body, content.styles)
                    validateNovelIllustrations(body, content.illustrations)
                    val safeBody = xmlText(body)
                    require(safeBody.isNotBlank() || content.illustrations.any { it.pageId != null })
                    require(content.illustrations.mapNotNull { it.pageId } == content.archive?.manifest?.pages.orEmpty().map { it.pageId })
                    val imagePaths = mutableMapOf<String, String>()
                    var pageIndex = 0
                    for (illustration in content.illustrations) {
                        val pageId = illustration.pageId ?: continue
                        // shortcut: keep at most 20,000 image descriptors; spool metadata for larger exports.
                        require(imageItems.size < 20_000) { "Select fewer chapters for this export" }
                        currentCoroutineContext().ensureActive(); verify()
                        val archive = requireNotNull(content.archive)
                        val resource = requireNotNull(archive.manifest.pages.getOrNull(pageIndex++))
                        require(resource.pageId == pageId)
                        archive.page(pageIndex - 1).use { image ->
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            image.file.inputStream().buffered().use { BitmapFactory.decodeStream(it, null, bounds) }
                            check(bounds.outWidth == image.width && bounds.outHeight == image.height && image.file.length() == resource.bytes)
                            val type = bounds.outMimeType
                            val extension = when (type) {
                                "image/png" -> "png"
                                "image/jpeg" -> "jpg"
                                "image/gif" -> "gif"
                                "image/webp" -> "webp"
                                else -> error("Unsupported illustration format")
                            }
                            val path = "images/ch${index + 1}-$pageIndex.$extension"
                            zip.putNextEntry(ZipEntry("OEBPS/$path").apply {
                                method = ZipEntry.STORED; size = resource.bytes; compressedSize = size; crc = resource.crc32
                            })
                            var copied = 0L
                            image.file.inputStream().use { input ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val count = input.read(imageBuffer)
                                    if (count < 0) break
                                    check(count <= resource.bytes - copied)
                                    zip.write(imageBuffer, 0, count); copied += count
                                }
                            }
                            check(copied == resource.bytes)
                            zip.closeEntry()
                            imagePaths[pageId] = path
                            imageItems.add(path to requireNotNull(type))
                        }
                        archive.validate(); verify()
                    }
                    zip.xml("OEBPS/${chapterFile(index)}", XHTML, "html") {
                        element(XHTML, "head") { element(XHTML, "title") { text(xmlText(titles[index])) } }
                        element(XHTML, "body") {
                            element(XHTML, "h1") { text(xmlText(titles[index])) }
                            element(XHTML, "pre") {
                                attribute(null, "style", "white-space: pre-wrap; font-family: inherit")
                                var offset = 0
                                for (illustration in content.illustrations) {
                                    styledText(body, content.styles, offset, illustration.offset)
                                    val path = illustration.pageId?.let(imagePaths::get)
                                    if (path == null) {
                                        text("[Illustration unavailable]")
                                        if (illustration.alt.isNotBlank()) text(" ${xmlText(illustration.alt)}")
                                    } else element(XHTML, "img") {
                                        attribute(null, "src", path); attribute(null, "alt", xmlText(illustration.alt).ifBlank { "Illustration" })
                                        attribute(null, "style", "max-width: 100%; height: auto")
                                    }
                                    offset = illustration.offset
                                }
                                styledText(body, content.styles, offset, body.length)
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive(); verify()
                }
                zip.xml("OEBPS/content.opf", OPF, "package") {
                    attribute(null, "version", "3.0"); attribute(null, "unique-identifier", "book-id")
                    setPrefix("dc", DC)
                    element(OPF, "metadata") {
                        element(DC, "identifier") { attribute(null, "id", "book-id"); text(identifier) }
                        element(DC, "title") { text(xmlText(title)) }
                        element(DC, "language") { text("und") }
                        element(OPF, "meta") { attribute(null, "property", "dcterms:modified"); text(modified) }
                    }
                    element(OPF, "manifest") {
                        item("nav", "nav.xhtml", "application/xhtml+xml", "nav")
                        item("ncx", "toc.ncx", "application/x-dtbncx+xml")
                        chapters.indices.forEach { item("ch${it + 1}", chapterFile(it), "application/xhtml+xml") }
                        imageItems.forEachIndexed { index, (path, type) -> item("img${index + 1}", path, type) }
                    }
                    element(OPF, "spine") {
                        attribute(null, "toc", "ncx")
                        chapters.indices.forEach { element(OPF, "itemref") { attribute(null, "idref", "ch${it + 1}") } }
                    }
                }
                zip.finish(); zip.flush(); raw.fd.sync()
            } }
            currentCoroutineContext().ensureActive(); verify()
            check(!output.exists() && partial.renameTo(output))
        } finally { partial.delete() }
    }

    private fun XmlSerializer.styledText(body: String, styles: List<NovelInlineStyle>, start: Int, end: Int) {
        if (start == end) return
        val found = styles.binarySearchBy(start) { it.end }
        var index = if (found >= 0) found + 1 else -found - 1
        var offset = start
        while (index < styles.size && styles[index].start < end) {
            val range = styles[index++]
            val from = maxOf(start, range.start); val to = minOf(end, range.end)
            text(xmlText(body.substring(offset, from)))
            if (range.bold) startTag(XHTML, "strong")
            if (range.italic) startTag(XHTML, "em")
            text(xmlText(body.substring(from, to)))
            if (range.italic) endTag(XHTML, "em")
            if (range.bold) endTag(XHTML, "strong")
            offset = to
        }
        text(xmlText(body.substring(offset, end)))
    }

    private fun chapterFile(index: Int) = "ch${(index + 1).toString().padStart(3, '0')}.xhtml"
    private fun ZipOutputStream.xml(path: String, namespace: String, root: String, block: XmlSerializer.() -> Unit) {
        putNextEntry(ZipEntry(path))
        val serializer = Xml.newSerializer().apply { setOutput(this@xml, "UTF-8"); startDocument("UTF-8", null); setPrefix("", namespace); startTag(namespace, root) }
        serializer.block(); serializer.endTag(namespace, root); serializer.endDocument(); serializer.flush(); closeEntry()
    }
    private inline fun XmlSerializer.element(namespace: String, name: String, block: XmlSerializer.() -> Unit) {
        startTag(namespace, name); block(); endTag(namespace, name)
    }
    private fun XmlSerializer.item(id: String, href: String, type: String, properties: String? = null) = element(OPF, "item") {
        attribute(null, "id", id); attribute(null, "href", href); attribute(null, "media-type", type)
        if (properties != null) attribute(null, "properties", properties)
    }
    private fun xmlText(value: String): String = buildString(value.length) {
        var offset = 0
        while (offset < value.length) {
            val point = value.codePointAt(offset)
            if (point == 9 || point == 10 || point == 13 || point in 0x20..0xD7FF || point in 0xE000..0xFFFD || point in 0x10000..0x10FFFF) appendCodePoint(point)
            offset += Character.charCount(point)
        }
    }
}
