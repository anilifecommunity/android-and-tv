package com.anilili.data.extensions

import org.junit.Assert.*
import org.junit.Test

class SourceHtmlTextTest {
    private fun text(html: String, paragraphs: Boolean = false) =
        SourceHtmlText.extract(html.toByteArray(Charsets.UTF_8), paragraphs).toString(Charsets.UTF_8)

    @Test fun parsesMalformedMarkupAndDiscardsNonTextNodes() {
        assertEquals("Before After", text("<p>Before</p><ScRiPt>secret()< /script><script>hidden()</script ><!-- private --><style>hidden{}</style ><p>After</p>"))
        assertEquals("safe", text("<body><script>secret()</SCRIPT ><style>private{}</STYLE ><p>safe</p></body>"))
    }

    @Test fun entitiesAreDecodedExactlyOnceAsPlainText() {
        assertEquals("&lt;script&gt; <script> &amp; 😀 �", text("&amp;lt;script&amp;gt; &lt;script&gt; &amp;amp; &#x1f600; &#x110000;"))
        assertEquals("<img src=x onerror=alert(1)>", text("&lt;img src=x onerror=alert(1)&gt;"))
    }

    @Test fun paragraphModePreservesBreaksAndDropsScripts() {
        assertEquals("Title\n\nFirst & 日.\n\nLine one\nLine two", text("<h1>Title</h1><div><p>First &amp; 日.</p><script>hidden()</script><p>Line one<br>Line two</p></div>", true))
        assertEquals("Title First Line one Line two", text("<h1>Title</h1><p>First</p><p>Line one<br>Line two</p>"))
        assertEquals("Leading\n\nParagraph\n\nTrailing", text("Leading<p>Paragraph</p>Trailing", true))
    }

    @Test fun rejectsOversizedOrMalformedInput() {
        for (input in listOf(ByteArray(4 * 1024 * 1024 + 1), "<br>".repeat(20_001).toByteArray(), byteArrayOf(0xc3.toByte()))) {
            try { SourceHtmlText.extract(input, false); fail("Expected bounded parser refusal") }
            catch (_: IllegalArgumentException) { }
            catch (_: java.nio.charset.CharacterCodingException) { }
        }
    }
}
