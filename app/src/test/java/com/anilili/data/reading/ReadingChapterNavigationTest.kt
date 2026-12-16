package com.anilili.data.reading

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class ReadingChapterNavigationTest {
    @Test fun pinnedNavigationAndTestsMatchTheirAttribution() {
        val ports = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("chapterNavigationPorts").jsonArray.map { it.jsonObject }
        assertEquals(listOf("0ee0dfc8c1aecd086c6b25f4db9e30b461ab1bb5c38e742857894202f64e8e29",
            "ed1426fc3177f28f061e23ce81ebdaef323e821acff1fad2022f7b2d1f99e848"),
            ports.map { it.getValue("originalSha256").jsonPrimitive.content })
        ports.forEach { port -> assertEquals(port.getValue("adaptedSha256").jsonPrimitive.content,
            com.anilili.data.extensions.extensionSha256(java.io.File("../" + port.getValue("target").jsonPrimitive.content).readBytes())) }
    }
    private fun chapter(number: String?, group: String? = null): SourceMediaUnit {
        val origin = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val media = MediaRef(MediaKind.MANGA, origin.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = origin)
        return SourceMediaUnit("default", "a".repeat(64), media, "chapter", "private", "Chapter", number, null,
            group, null, null, null, null, null)
    }
    private val mixed = listOf(chapter("1", "Alpha"), chapter("1", "Beta"), chapter("2", "Alpha"),
        chapter("2", "Beta"), chapter("3", "Alpha"), chapter("3", "Beta"))

    @Test fun nextAndPreviousStayWithEachScanlationGroup() {
        assertEquals(2, adjacentReadingChapter(mixed, 0, 1)); assertEquals(4, adjacentReadingChapter(mixed, 2, 1))
        assertEquals(2, adjacentReadingChapter(mixed, 4, -1)); assertEquals(0, adjacentReadingChapter(mixed, 2, -1))
        assertEquals(3, adjacentReadingChapter(mixed, 1, 1)); assertEquals(1, adjacentReadingChapter(mixed, 3, -1))
    }

    @Test fun stoppedGroupHandsOverOnlyToAFurtherChapterNumber() {
        val short = listOf(chapter("1", "Alpha"), chapter("1", "Beta"), chapter("2", "Alpha"), chapter("3", "Beta"))
        assertEquals(3, adjacentReadingChapter(short, 2, 1))
        val ended = listOf(chapter("1", "Alpha"), chapter("2", "Alpha"), chapter("2", "Beta"))
        assertNull(adjacentReadingChapter(ended, 1, 1))
        val start = listOf(chapter("1", "Beta"), chapter("1", "Alpha"), chapter("2", "Alpha"))
        assertNull(adjacentReadingChapter(start, 1, -1))
    }

    @Test fun endsSingleGroupsAndMissingGroupsKeepTheirBehavior() {
        val plain = listOf(chapter("1", "Alpha"), chapter("2", "Alpha"), chapter("3", "Alpha"))
        assertEquals(2, adjacentReadingChapter(plain, 1, 1)); assertEquals(0, adjacentReadingChapter(plain, 1, -1))
        assertNull(adjacentReadingChapter(plain, 2, 1)); assertNull(adjacentReadingChapter(plain, 0, -1))
        assertEquals(1, adjacentReadingChapter(listOf(chapter("1"), chapter("2"), chapter("3")), 0, 1))
        val junk = listOf(chapter("1", "Alpha"), chapter("1", "\u200b"), chapter("2", "Alpha"),
            chapter("2"), chapter("3", "Alpha"), chapter("3", ""))
        assertEquals(3, adjacentReadingChapter(junk, 1, 1)); assertEquals(5, adjacentReadingChapter(junk, 3, 1))
        assertEquals(1, adjacentReadingChapter(listOf(chapter(null, "A"), chapter(null, "B")), 0, 1))
    }

    @Test fun labelsCountChapterNumbersAndRetainExactFractions() {
        assertEquals("2", readingChapterNumber(mixed, 2)); assertEquals("3", readingChapterNumber(mixed, 5))
        assertEquals("3", readingChapterCount(mixed))
        val half = listOf(chapter("10", "Alpha"), chapter("10.5", "Alpha"))
        assertEquals("10.5", readingChapterNumber(half, 1)); assertEquals("10.5", readingChapterCount(half))
        val precise = listOf(chapter("9007199254740991.25"), chapter("9007199254740991.75", "B"))
        assertEquals(1, adjacentReadingChapter(precise, 0, 1))
        assertEquals("9007199254740991.75", readingChapterCount(precise))
        val unnumbered = listOf(chapter(null), chapter(null))
        assertEquals("2", readingChapterNumber(unnumbered, 1)); assertEquals("2", readingChapterCount(unnumbered))
        assertEquals("10", readingChapterNumber(unnumbered, 9))
    }

    @Test fun malformedIndicesAndStepsHaveNoNeighbor() {
        assertNull(adjacentReadingChapter(mixed, -1, 1)); assertNull(adjacentReadingChapter(mixed, 99, 1))
        assertNull(adjacentReadingChapter(mixed, 0, 0)); assertNull(adjacentReadingChapter(mixed, 0, Int.MAX_VALUE))
        assertNull(adjacentReadingChapter(emptyList(), 0, 1)); assertEquals("0", readingChapterCount(emptyList()))
    }

    @Test fun descendingNumberedSourcesBecomeAscendingWithoutMergingGroupsOrExtras() {
        val reverse = listOf(chapter("10.5", "Alpha"), chapter("2", "Beta"), chapter("2", "Alpha"), chapter("1", "Alpha"))
        assertEquals(listOf(reverse[3], reverse[1], reverse[2], reverse[0]), ascendingReadingChapters(reverse))
        val extra = listOf(chapter("2"), chapter(null), chapter("1"))
        assertEquals(extra, ascendingReadingChapters(extra))
    }
}
