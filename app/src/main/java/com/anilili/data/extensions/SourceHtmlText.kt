package com.anilili.data.extensions

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/** Plain text extraction only. Its result must be rendered as text, never reinserted as HTML or code. */
internal object SourceHtmlText {
    fun extract(input: ByteArray, paragraphs: Boolean): ByteArray {
        require(input.size <= 4 * 1024 * 1024) { "Source HTML byte limit" }
        val html = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(input)).toString()
        require(html.count { it == '<' } <= 20_000) { "Source HTML token limit" }
        val document = Jsoup.parse(html)
        document.select("script, style").remove()
        val text = if (!paragraphs) document.text() else buildString {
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
            .replace(Regex("\n{3,}"), "\n\n").trim()
        return text.toByteArray(Charsets.UTF_8).also { require(it.size <= 4 * 1024 * 1024) { "Source HTML text limit" } }
    }

    private val BLOCKS = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "li", "div", "section", "article", "pre")
}
