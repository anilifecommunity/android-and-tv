package com.anilili.data.extensions

import android.app.Application
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.model.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuModelCodecTest {
    private val source = object : ParserMangaSource("FIXTURE", "Fixture", "en", ContentType.MANGA, false) {}
    private val other = object : ParserMangaSource("OTHER", "Fixture", "en", ContentType.MANGA, false) {}
    private fun manga(id: Long) = Manga(id, "Original", setOf("Alternate"), "/private-title?token=fixture",
        "https://books.example/title", .75f, ContentRating.SUGGESTIVE, "https://images.example/cover",
        setOf(MangaTag("Drama", "original-tag", source)), MangaState.ONGOING, setOf("Author"), source = source)
    private fun chapter(id: Long, branch: String? = "Original branch") = MangaChapter(id, "Chapter", 12.5f, 2,
        "opaque:chapter?token=fixture", "Scanlator", Long.MAX_VALUE, branch, source)

    @Test fun signedLongIdentifiersRoundTripWithoutAnyDoubleConversionOrOrdinalSubstitution() {
        for (id in listOf(Long.MIN_VALUE, -9007199254740993L, 0L, 9007199254740993L, Long.MAX_VALUE)) {
            val original = manga(id)
            val encoded = KotatsuModelCodec.title(source, original)
            assertTrue(Json.parseToJsonElement(encoded).jsonObject.getValue("id").jsonPrimitive.isString)
            assertEquals(original, KotatsuModelCodec.title(source, encoded))
            val unit = chapter(id)
            assertEquals(unit, KotatsuModelCodec.chapter(source, KotatsuModelCodec.chapter(source, unit)))
        }
    }

    @Test fun sourceAndModelTypeAreCheckedBeforePrivateLocatorsReachAParser() {
        val encoded = KotatsuModelCodec.title(source, manga(7))
        assertTrue(runCatching { KotatsuModelCodec.title(other, encoded) }.isFailure)
        assertTrue(runCatching { KotatsuModelCodec.chapter(source, encoded) }.isFailure)
        assertTrue(runCatching { KotatsuModelCodec.title(source, manga(7).copy(source = other)) }.isFailure)
        assertTrue(runCatching { KotatsuModelCodec.title(source, manga(7).copy(tags = setOf(MangaTag("Other", "x", other)))) }.isFailure)
        for (invalid in listOf(JsonPrimitive(9007199254740993L), JsonPrimitive("01"), JsonPrimitive("9223372036854775808"))) {
            val row = Json.parseToJsonElement(encoded).jsonObject
            assertTrue(runCatching { KotatsuModelCodec.title(source, JsonObject(row + ("id" to invalid)).toString()) }.isFailure)
        }
    }

    @Test fun branchAndPrivateRequestDataSurviveWithoutBecomingIdentity() {
        val a = chapter(91, "Team A"); val b = chapter(92, "Team B")
        assertEquals("Team A", KotatsuModelCodec.chapter(source, KotatsuModelCodec.chapter(source, a)).branch)
        assertEquals("Team B", KotatsuModelCodec.chapter(source, KotatsuModelCodec.chapter(source, b)).branch)
        val page = MangaPage(Long.MIN_VALUE, "opaque:expiring-image", null, source)
        val key = KotatsuModelCodec.pageKey(source, a, page)
        assertEquals(key, KotatsuModelCodec.pageKey(source, a, page.copy(url = "different:expiry")))
        assertNotEquals(key, KotatsuModelCodec.pageKey(source, b, page))
        assertFalse(key.contains("token")); assertFalse(key.contains("expiring"))
    }

    @Test fun malformedUnboundedAndNonfiniteRequestModelsFailClosed() {
        assertTrue(runCatching { KotatsuModelCodec.title(source, manga(7).copy(title = "x".repeat(9000))) }.isFailure)
        assertTrue(runCatching { KotatsuModelCodec.title(source, manga(7).copy(rating = Float.NaN)) }.isFailure)
        assertTrue(runCatching { KotatsuModelCodec.chapter(source, chapter(7).copy(number = Float.POSITIVE_INFINITY)) }.isFailure)
        val encoded = KotatsuModelCodec.title(source, manga(7))
        assertTrue(runCatching { KotatsuModelCodec.title(source, encoded.dropLast(1) + ",\"id\":\"8\"}") }.isFailure)
    }
}
