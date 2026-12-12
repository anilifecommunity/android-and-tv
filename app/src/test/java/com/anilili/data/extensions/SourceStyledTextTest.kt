package com.anilili.data.extensions

import com.anilili.data.model.NovelInlineStyle
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceStyledTextTest {
    private fun styled(html: String) = SourceHtmlText.styled(html.toByteArray(Charsets.UTF_8))
    private fun List<NovelInlineStyle>.at(offset: Int) = singleOrNull { offset in it.start until it.end }

    @Test fun nestedFormattingUsesDomAncestryAndKeepsExistingCanonicalText() {
        val html = "<p> <b>A <b>B</b> C</b> <em>D <strong>E</strong> F</em><br>G &amp;lt; X</p><script>private()</script><style>secret</style>"
        val result = styled(html)
        assertEquals("A B C D E F\nG &lt; X", result.text)
        assertEquals(SourceHtmlText.extract(html.toByteArray(), true).toString(Charsets.UTF_8), result.text)
        for (letter in "ABC") assertEquals(true, result.styles.at(result.text.indexOf(letter))?.bold)
        for (letter in "DEF") assertEquals(true, result.styles.at(result.text.indexOf(letter))?.italic)
        assertEquals(true, result.styles.at(result.text.indexOf('E'))?.bold)
        assertNull(result.styles.at(result.text.indexOf('G')))
        assertFalse(result.toString().contains("private")); assertFalse(result.toString().contains(result.text))
    }

    @Test fun htmlRepairWhitespaceEntitiesAndSupplementaryCharactersNeverMovePlainAnchors() {
        for (html in listOf("<b> A<b>B</b>C", "<div> \r\n<p><i>中文 📚 &nbsp; café</i></p><p>end</p></div>",
            "<p>before<iframe>plain only</iframe><img src='file:///private' onerror='bad()'>after</p>", "<script>only code</script>")) {
            val result = styled(html)
            assertEquals(SourceHtmlText.extract(html.toByteArray(), true).toString(Charsets.UTF_8), result.text)
            com.anilili.data.model.validateNovelStyles(result.text, result.styles)
        }
        val repaired = styled("<b>A<b>B</b>C")
        assertTrue(repaired.styles.single().bold); assertEquals(3, repaired.styles.single().end)
    }

    @Test fun explicitTextAlwaysStaysLiteralAndHtmlCannotSupplyExecutableStyles() = runBlocking<Unit> {
        val literal = "<b>literal</b> &amp;"
        val text = decodeSourceChapterText(buildJsonObject { put("text", literal); put("html", "<i>ignored</i>") })
        assertEquals(literal, text.text); assertTrue(text.styles.isEmpty())
        val html = decodeSourceChapterText(JsonPrimitive("<p style='font-size:999px' onclick='secret()'><strong>Safe</strong></p>"))
        assertEquals("Safe", html.text); assertEquals(listOf(NovelInlineStyle(0, 4, bold = true)), html.styles)
        assertEquals("SourceChapterText", html.toString())
    }

    @Test fun predecessorEntityAndParagraphVectorsUseTheExistingNativeNormalization() {
        val result = styled("<p>Rock &amp; Roll &mdash; it&#39;s &#x2019;90s &ndash; forever</p><p>One<br>Two</p>")
        assertEquals("Rock & Roll \u2014 it's \u201990s \u2013 forever\n\nOne\nTwo", result.text)
        val malformed = "<p>Before &#99999999; after &unrecognised;</p>"
        assertEquals(SourceHtmlText.extract(malformed.toByteArray(), true).toString(Charsets.UTF_8), styled(malformed).text)
    }

    @Test fun hostileInputStillUsesExistingByteAndTokenLimits() {
        for (bytes in listOf("<b>".repeat(20_001).toByteArray(), ByteArray(4 * 1024 * 1024 + 1), byteArrayOf(0xc3.toByte()))) {
            try { SourceHtmlText.styled(bytes); fail("Unbounded or malformed HTML accepted") }
            catch (_: IllegalArgumentException) { }
            catch (_: java.nio.charset.CharacterCodingException) { }
        }
    }
}
