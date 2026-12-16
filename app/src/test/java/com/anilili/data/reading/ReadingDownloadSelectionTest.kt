package com.anilili.data.reading

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import org.junit.Assert.*
import org.junit.Test

class ReadingDownloadSelectionTest {
    private val source = MediaSourceRef("quickjs", "repository", "source", "title", IdentityProvenance("fixture"))
    private val ref = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
    private fun chapter(index: Int, number: String = "$index", group: String = "Group", missing: String? = null) =
        SourceMediaUnit("profile", "a".repeat(64), ref, "unit-$index-$group", "https://source.example/$index", "Chapter $index", number,
            null, group, null, null, null, null, missing)
    private fun id(index: Int) = index.toString(16).padStart(64, '0')
    private val chapters = List(20) { chapter(it + 1) }
    private val ids = chapters.indices.map(::id)
    private fun selection(blocked: Set<String> = emptySet()) = ReadingDownloadSelection(chapters, ids, blocked)

    @Test fun nextIncludesTheUnfinishedResumeRowAndFillsCountAfterSkippedDownloads() {
        assertEquals(chapters.subList(3, 13), selection().next(3, 10))
        assertEquals(chapters.subList(2, 5), selection().next(2, 3))
        assertEquals(listOf(chapters[4], chapters[6], chapters[7], chapters[8]), selection(setOf(ids[3], ids[5])).next(3, 4))
        assertEquals(chapters.subList(18, 20), selection().next(18, 10))
        assertTrue(selection().next(-1, 10).isEmpty()); assertTrue(selection().next(0, 0).isEmpty())
    }
    @Test fun inclusiveRangesKeepFractionalEditionsAndProviderRowsDistinct() {
        assertEquals(listOf(chapters[3], chapters[5], chapters[6], chapters[7]), selection(setOf(ids[4])).range(3, 7))
        for ((from, to) in listOf(-1 to 3, 7 to 3, 3 to 20)) assertTrue(selection().range(from, to).isEmpty())
        val releases = listOf(chapter(1, "1.5", "Alpha"), chapter(1, "1.5", "Beta"), chapter(2, "2.1", "Alpha"))
        val keys = releases.map { readingDownloadId("b".repeat(64), it) }
        val choices = ReadingDownloadSelection(releases, keys, emptySet())
        assertEquals(releases, choices.range(0, 2)); assertEquals(3, choices.chosen(keys.toSet()).size)
    }
    @Test fun aliasesDeduplicateByTheBoundLocatorWithoutConsumingRequestedCount() {
        val aliased = ids.toMutableList().apply { this[4] = this[3] }
        val choices = ReadingDownloadSelection(chapters, aliased, emptySet())
        assertEquals(listOf(chapters[3], chapters[5], chapters[6]), choices.next(3, 3))
        assertEquals(19, choices.chosen(ids.toSet()).size)
        assertEquals(choices.next(3, 3).map { aliased[chapters.indexOf(it)] }.toSet(), choices.nextIds(3, 3))
    }
    @Test fun replacingOneGroupsRangeKeepsHiddenGroupSelectionsAndInvalidRangesKeepEverything() {
        val other = id(99)
        val existing = setOf(ids[0], ids[2], other)
        assertEquals(setOf(ids[1], ids[2], ids[3], other), selection().replaceRange(existing, 1, 3))
        assertEquals(existing, selection().replaceRange(existing, 4, 2))
        assertEquals(setOf(ids[0], ids[2], other), existing)
        val blocked = ReadingDownloadSelection(chapters, ids, setOf(ids[2]))
        assertEquals(setOf(ids[1], ids[3], other), blocked.replaceRange(existing, 1, 3))
    }
    @Test fun resumeUsesExactIdentityThenTheFirstAvailableOrdinalInAnotherGroup() {
        val choices = ReadingDownloadSelection(listOf(chapters[0], chapters[2], chapters[4], chapters[6]), listOf(ids[0], ids[2], ids[4], ids[6]), emptySet())
        assertEquals(2, choices.resume("unit-4", "https://source.example/4", "4"))
        assertEquals(1, choices.resume(chapters[2].unitId, null, "99"))
        assertEquals(1, choices.resume(null, chapters[2].locator, null))
        assertEquals(0, choices.resume(null, null, "1e2147483647"))
        assertEquals(0, ReadingDownloadSelection(emptyList(), emptyList(), emptySet()).resume(null, null, null))
    }
    @Test fun unqueueableRowsNeverBecomeSelectedAndBoundariesRejectMismatchedIds() {
        val missing = listOf(chapter(1, missing = "Unavailable"), chapter(2))
        val choices = ReadingDownloadSelection(missing, ids.take(2), emptySet())
        assertEquals(listOf(missing[1]), choices.next(0, 2)); assertEquals(setOf(ids[1]), choices.availableIds())
        try { ReadingDownloadSelection(chapters, ids.drop(1), emptySet()); fail("Misaligned choices accepted") } catch (_: IllegalArgumentException) { }
    }
}
