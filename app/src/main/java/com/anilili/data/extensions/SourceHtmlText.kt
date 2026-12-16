package com.anilili.data.extensions

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import com.anilili.data.model.NovelInlineStyle
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/** Plain text extraction only. Its result must be rendered as text, never reinserted as HTML or code. */
internal object SourceHtmlText {
    private fun parse(input: ByteArray): org.jsoup.nodes.Document {
        require(input.size <= 4 * 1024 * 1024) { "Source HTML byte limit" }
        val html = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(input)).toString()
        require(html.count { it == '<' } <= 20_000) { "Source HTML token limit" }
        val document = Jsoup.parse(html)
        document.select("script, style").remove()
        return document
    }

    private fun text(document: org.jsoup.nodes.Document, paragraphs: Boolean): String = (if (!paragraphs) document.text() else buildString {
            NodeTraversor.traverse(object : NodeVisitor {
                override fun head(node: Node, depth: Int) {
                    if (node is TextNode) append(node.wholeText)
                    if (node is Element && node.normalName() == "br") append('\n')
                    if (node is Element && node.normalName() in BLOCKS) append("\n\n")
                }
                override fun tail(node: Node, depth: Int) {
                    if (node is Element && node.normalName() in BLOCKS) append("\n\n")
                }
            }, document.body())
        }.lines().joinToString("\n") { it.replace(Regex("[\\t\\u000B\\f\\r ]+"), " ").trim() }
            .replace(Regex("\n{3,}"), "\n\n").trim()).also {
                require(it.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "Source HTML text limit" }
            }

    fun extract(input: ByteArray, paragraphs: Boolean): ByteArray = text(parse(input), paragraphs).toByteArray(Charsets.UTF_8)

    fun styled(input: ByteArray): SourceStyledText {
        val document = parse(input)
        val plain = text(document, true)
        val masks = ByteArray(plain.length)
        val images = mutableListOf<SourceHtmlImage>()
        var offset = 0; var bold = 0; var italic = 0; var inert = 0; var whitespace: Byte? = null
        NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                if (node is Element) {
                    if (node.normalName() in BOLD) bold++
                    if (node.normalName() in ITALIC) italic++
                    if (node.normalName() in INERT) inert++
                    if (node.normalName() == "img" && inert == 0) {
                        require(images.size < 2000) { "Source chapter image limit" }
                        val locator = node.attr("src").takeIf { it.isNotEmpty() && it.length <= 8192 && it.toByteArray(Charsets.UTF_8).size <= 8192 }
                        val alt = node.attr("alt").let { it.substring(0, it.offsetByCodePoints(0, minOf(512, it.codePointCount(0, it.length)))) }
                        images.add(SourceHtmlImage(offset, locator, alt))
                    }
                }
                if (node !is TextNode) return
                val mask = ((if (bold > 0) 1 else 0) or (if (italic > 0) 2 else 0)).toByte()
                for (char in node.wholeText) {
                    if (char.isWhitespace()) { if (whitespace == null) whitespace = mask; continue }
                    while (offset < plain.length && plain[offset].isWhitespace()) {
                        if (plain[offset] != '\n') masks[offset] = whitespace ?: 0
                        offset++
                    }
                    check(offset < plain.length && plain[offset] == char)
                    masks[offset++] = mask; whitespace = null
                }
            }
            override fun tail(node: Node, depth: Int) {
                if (node is Element) {
                    if (node.normalName() in BOLD) bold--
                    if (node.normalName() in ITALIC) italic--
                    if (node.normalName() in INERT) inert--
                }
            }
        }, document.body())
        check(offset == plain.length)
        val styles = buildList {
            var index = 0
            while (index < masks.size) {
                val mask = masks[index].toInt()
                if (mask == 0) { index++; continue }
                val start = index++
                while (index < masks.size && masks[index].toInt() == mask) index++
                require(size < 20_000)
                add(NovelInlineStyle(start, index, mask and 1 != 0, mask and 2 != 0))
            }
        }
        return SourceStyledText(plain, styles, images)
    }

    private val BLOCKS = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "li", "div", "section", "article", "pre")
    private val BOLD = setOf("b", "strong")
    private val ITALIC = setOf("i", "em")
    private val INERT = setOf("template", "noscript")
}

internal class SourceStyledText(val text: String, val styles: List<NovelInlineStyle>, val images: List<SourceHtmlImage> = emptyList()) {
    override fun toString() = "SourceStyledText"
}

internal class SourceHtmlImage(val offset: Int, val locator: String?, val alt: String) {
    override fun toString() = "SourceHtmlImage"
}
