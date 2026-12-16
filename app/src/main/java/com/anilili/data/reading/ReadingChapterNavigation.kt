package com.anilili.data.reading

import com.anilili.data.extensions.SourceMediaUnit
import java.math.BigDecimal

internal fun ascendingReadingChapters(chapters: List<SourceMediaUnit>): List<SourceMediaUnit> =
    if (chapters.all { it.ordinal != null }) chapters.sortedBy { it.ordinal!!.toBigDecimal() }
    else chapters // Unnumbered extras keep their source's order instead of acquiring invented numbers.

/** Pinned predecessor chapter navigation; callers supply chapters in ascending source order. */
internal fun adjacentReadingChapter(chapters: List<SourceMediaUnit>, from: Int, step: Int): Int? {
    if (from !in chapters.indices || (step != -1 && step != 1)) return null
    fun group(index: Int) = chapters[index].scanlatorLabel.orEmpty().trim()
    val current = chapters[from]
    val currentGroup = group(from)
    var index = from + step
    while (index in chapters.indices) {
        if (group(index) == currentGroup) return index
        index += step
    }
    val number = current.ordinal?.toBigDecimalOrNull()
    if (number != null) {
        index = from + step
        while (index in chapters.indices) {
            val other = chapters[index].ordinal?.toBigDecimalOrNull()
            if (other != null && (if (step > 0) other > number else other < number)) return index
            index += step
        }
        return null
    }
    return (from + step).takeIf { it in chapters.indices }
}

internal fun readingChapterNumber(chapters: List<SourceMediaUnit>, index: Int): String =
    chapters.getOrNull(index)?.ordinal?.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: (index + 1L).toString()

internal fun readingChapterCount(chapters: List<SourceMediaUnit>): String {
    var highest = BigDecimal.ZERO
    var numbered = false
    for (chapter in chapters) chapter.ordinal?.toBigDecimalOrNull()?.let {
        numbered = true
        if (it > highest) highest = it
    }
    return if (numbered) highest.stripTrailingZeros().toPlainString() else chapters.size.toString()
}
