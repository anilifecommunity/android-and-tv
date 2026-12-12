package com.anilili.data.extensions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import com.anilili.data.model.NovelInlineStyle
import com.anilili.data.model.validateNovelStyles
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Validated reference only; the consumer must use guarded connections, never an account-bearing image client. */
internal class SourcePageImage(val url: String, val headers: Headers, val authority: SourceResourceAuthority? = null) {
    override fun toString(): String = "SourcePageImage"
}

/** Typed text/styles only. A source's folder/path field never grants native filesystem access. */
internal class SourceChapterText(val text: String, val title: String?, val nextChapterLocator: String?, val authority: SourceResourceAuthority? = null,
    val styles: List<NovelInlineStyle> = emptyList()) {
    init { validateNovelStyles(text, styles) }
    override fun toString(): String = "SourceChapterText"
}

internal class InvalidSourceReadingResult : IllegalArgumentException("Source returned invalid reading content")

private suspend fun <T> decodeReadingOutput(block: () -> T): T = withContext(Dispatchers.Default) {
    try { block() } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) {
        // Header/parser exception messages may contain source credentials or chapter content.
        throw InvalidSourceReadingResult()
    }
}

/** The pinned reading-provider contract, decoded off main without dropping malformed or duplicate pages. */
internal suspend fun decodeSourcePages(value: JsonElement): List<SourcePageImage> = decodeReadingOutput {
    // shortcut: a chapter is bounded to 2,000 page references; add paged chapter results for larger sources.
    val pages = value.extensionArray(2000)
    pages.map { raw ->
        val page = raw as? JsonObject ?: error("Invalid source page")
        val url = documentLocator(page.getValue("url"), allowFragment = false)
        val headers = page["headers"]?.takeUnless { it == JsonNull }?.let { it as? JsonObject ?: error("Invalid source page headers") }
            ?: JsonObject(emptyMap())
        SourcePageImage(url, sourceRequestHeaders(headers))
    }
}

internal suspend fun decodeSourceChapterText(value: JsonElement): SourceChapterText = decodeReadingOutput {
    val chapter = if (value is JsonPrimitive && value.isString) buildJsonObject { put("html", value) }
        else value as? JsonObject ?: error("Invalid source chapter text")
    fun text(field: String): String? = chapter[field]?.takeUnless { it == JsonNull }?.let {
        val primitive = it as? JsonPrimitive ?: error("Invalid source chapter field")
        require(primitive.isString) { "Invalid source chapter field" }
        primitive.content.also { raw ->
            require(Charsets.UTF_8.newEncoder().canEncode(raw) && raw.length <= 4 * 1024 * 1024
                && raw.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "Source chapter byte limit" }
        }
    }
    val content = text("text")?.let { SourceStyledText(it, emptyList()) } ?: text("html")?.let {
        SourceHtmlText.styled(it.toByteArray(Charsets.UTF_8))
    } ?: error("Source chapter text is missing")
    val title = text("title")?.also { require(it.codePointCount(0, it.length) <= 512) }
    val next = text("nextUrl")?.takeIf { it.isNotEmpty() }?.let { documentLocator(JsonPrimitive(it), allowFragment = true) }
    SourceChapterText(content.text, title, next, styles = content.styles)
}

private fun documentLocator(value: JsonElement, allowFragment: Boolean): String {
    val text = value.extensionString(8192)
    require(text.none { it <= ' ' || it == '\\' || it == '\u007f' }) { "Invalid source document locator" }
    val url = text.toHttpUrl()
    require(allowFragment || url.fragment == null) { "Source image fragments are unsupported" }
    requireSourceUrl(url.newBuilder().fragment(null).build())
    return url.toString()
}
