package com.anilili.data.extensions

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SourceReadingResultsTest {
    @Test fun pinnedReadingAdaptationMatchesItsPublishedAttribution() {
        val entry = Json.parseToJsonElement(File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("readingPorts").jsonArray.single().jsonObject
        assertEquals("5a50bd0c7699cf6fe6d246800f132d84a4947791b68e906fbbc85f9e16c1f1c9", entry.getValue("originalSha256").jsonPrimitive.content)
        assertEquals(entry.getValue("adaptedSha256").jsonPrimitive.content,
            extensionSha256(File("../" + entry.getValue("target").jsonPrimitive.content).readBytes()))
    }

    @Test fun pageOrderDuplicatesAndPerPageHeadersRemainIntact() = runBlocking<Unit> {
        val pages = decodeSourcePages(Json.parseToJsonElement("""[
          {"url":"https://pages.example/image.jpg","headers":{"Referer":"https://books.example/","Authorization":"source-only-fixture"}},
          {"url":"https://pages.example/image.jpg","headers":{"Referer":"https://another.example/"}}
        ]"""))
        assertEquals(2, pages.size)
        assertEquals(pages[0].url, pages[1].url)
        assertNotEquals(pages[0].headers, pages[1].headers)
        assertEquals("source-only-fixture", pages[0].headers["Authorization"])
        assertFalse(pages[0].toString().contains("source-only-fixture"))
    }

    @Test fun malformedUnsafeAndOversizedPageListsFailInsteadOfSilentlyDroppingPages() = runBlocking<Unit> {
        for (url in listOf("file:///private/image", "content://media/image", "javascript:alert(1)", "http://pages.example/p", "https://localhost/p",
            "https://127.0.0.1/p", "https://user:secret@pages.example/p", "https://pages.example/p#part")) {
            assertRejected { decodeSourcePages(JsonArray(listOf(buildJsonObject { put("url", url) }))) }
        }
        for (headers in listOf(buildJsonObject { put("Host", "internal.example") }, buildJsonObject { put("X-Test", "a\r\nb") })) {
            assertRejected { decodeSourcePages(JsonArray(listOf(buildJsonObject { put("url", "https://pages.example/p"); put("headers", headers) }))) }
        }
        assertRejected { decodeSourcePages(JsonArray(List(2001) { buildJsonObject { put("url", "https://pages.example/p") } })) }
        assertRejected { decodeSourcePages(JsonArray(listOf(JsonPrimitive("https://pages.example/p")))) }
    }

    @Test fun textIsVerbatimWhileLegacyHtmlUsesTheExistingStructuralParserOnce() = runBlocking<Unit> {
        val literal = "<script>example code</script> &amp; text"
        val plain = decodeSourceChapterText(buildJsonObject { put("text", literal); put("html", "ignored") })
        assertEquals(literal, plain.text)
        val html = decodeSourceChapterText(buildJsonObject {
            put("html", "<style>private-style</style><script>private-script</script ><p>One &amp;lt;tag&amp;gt;</p><p>Two</p>")
            put("title", "Chapter one"); put("nextUrl", "https://books.example/book.html#2"); put("folder", "/private/never-authorized")
        })
        assertEquals("One &lt;tag&gt;\n\nTwo", html.text)
        assertEquals("Chapter one", html.title)
        assertEquals("Legacy &lt;literal&gt;", decodeSourceChapterText(JsonPrimitive("<p>Legacy &amp;lt;literal&amp;gt;</p><script>private</script>")).text)
        assertEquals("https://books.example/book.html#2", html.nextChapterLocator)
        assertFalse(html.toString().contains("One"))
    }

    @Test fun invalidChapterFieldsNeverBecomeSuccessfulEmptyContent() = runBlocking<Unit> {
        for (value in listOf(JsonNull, JsonArray(emptyList()), buildJsonObject { }, buildJsonObject { put("text", 42) },
            buildJsonObject { put("text", "x".repeat(4 * 1024 * 1024 + 1)) },
            buildJsonObject { put("text", "text"); put("nextUrl", "https://127.0.0.1/private") })) {
            assertRejected { decodeSourceChapterText(value) }
        }
        assertEquals("", decodeSourceChapterText(buildJsonObject { put("text", "") }).text)
    }

    @Test fun validationErrorsDoNotExposeHeaderCredentialsOrText() = runBlocking<Unit> {
        try {
            decodeSourcePages(JsonArray(listOf(buildJsonObject {
                put("url", "https://pages.example/p"); put("headers", buildJsonObject { put("Authorization", "private-source-fixture\r\nvalue") })
            })))
            fail("Invalid header accepted")
        } catch (failure: InvalidSourceReadingResult) {
            assertFalse(failure.toString().contains("private-source-fixture"))
            // Coroutine stack recovery may wrap the same redacted exception.
            generateSequence<Throwable>(failure) { it.cause }.forEach {
                assertTrue(it is InvalidSourceReadingResult)
                assertFalse(it.toString().contains("private-source-fixture"))
            }
        }
    }

    private suspend fun assertRejected(block: suspend () -> Any?) {
        try { block(); fail("Invalid source result accepted") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }
}
