package com.anilili.data.reading

import android.util.Xml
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
internal class EpubText(val text: String, val styles: List<NovelInlineStyle> = emptyList()) {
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
                    }
                    element(OPF, "spine") {
                        attribute(null, "toc", "ncx")
                        chapters.indices.forEach { element(OPF, "itemref") { attribute(null, "idref", "ch${it + 1}") } }
                    }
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
                    require(body.isNotBlank() && body.length <= MAX_CHAPTER_TEXT_BYTES && body.toByteArray(Charsets.UTF_8).size <= MAX_CHAPTER_TEXT_BYTES)
                    validateNovelStyles(body, content.styles)
                    val safeBody = xmlText(body)
                    require(safeBody.isNotBlank())
                    zip.xml("OEBPS/${chapterFile(index)}", XHTML, "html") {
                        element(XHTML, "head") { element(XHTML, "title") { text(xmlText(titles[index])) } }
                        element(XHTML, "body") {
                            element(XHTML, "h1") { text(xmlText(titles[index])) }
                            element(XHTML, "pre") {
                                attribute(null, "style", "white-space: pre-wrap; font-family: inherit")
                                var offset = 0
                                for (range in content.styles) {
                                    text(xmlText(body.substring(offset, range.start)))
                                    if (range.bold) startTag(XHTML, "strong")
                                    if (range.italic) startTag(XHTML, "em")
                                    text(xmlText(body.substring(range.start, range.end)))
                                    if (range.italic) endTag(XHTML, "em")
                                    if (range.bold) endTag(XHTML, "strong")
                                    offset = range.end
                                }
                                text(if (content.styles.isEmpty()) safeBody else xmlText(body.substring(offset)))
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive(); verify()
                }
                zip.finish(); zip.flush(); raw.fd.sync()
            } }
            currentCoroutineContext().ensureActive(); verify()
            check(!output.exists() && partial.renameTo(output))
        } finally { partial.delete() }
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
