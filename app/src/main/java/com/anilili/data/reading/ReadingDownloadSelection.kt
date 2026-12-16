package com.anilili.data.reading

import com.anilili.data.extensions.SourceMediaUnit

/** Exact row ranges preserve fractional releases and editions; stable download IDs deduplicate aliases. */
internal class ReadingDownloadSelection(val chapters: List<SourceMediaUnit>, val ids: List<String>, val unavailable: Set<String>) {
    init { require(chapters.size <= 20_000 && ids.size == chapters.size && ids.all(com.anilili.data.model.READING_DOWNLOAD_HASH::matches)) }
    private fun available(index: Int) = chapters[index].unavailable == null && ids[index] !in unavailable
    fun availableIds(): Set<String> = chapters.indices.filter(::available).map { ids[it] }.toSet()
    fun nextIds(start: Int, count: Int): Set<String> {
        if (start !in chapters.indices || count <= 0) return emptySet()
        return chapters.indices.asSequence().drop(start).filter(::available).map { ids[it] }.distinct().take(count).toSet()
    }
    fun next(start: Int, count: Int): List<SourceMediaUnit> {
        if (start !in chapters.indices || count <= 0) return emptyList()
        val seen = mutableSetOf<String>()
        return chapters.indices.asSequence().drop(start).filter { available(it) && seen.add(ids[it]) }.take(count).map { chapters[it] }.toList()
    }
    fun range(from: Int, to: Int): List<SourceMediaUnit> {
        if (from !in chapters.indices || to !in from..chapters.lastIndex) return emptyList()
        return nextInRange(from, to).map { chapters[it] }
    }
    private fun nextInRange(from: Int, to: Int): List<Int> {
        val seen = mutableSetOf<String>()
        return (from..to).filter { available(it) && seen.add(ids[it]) }
    }
    fun replaceRange(selected: Set<String>, from: Int, to: Int): Set<String> {
        if (from !in chapters.indices || to !in from..chapters.lastIndex) return selected.toSet()
        return selected - ids.toSet() + nextInRange(from, to).map { ids[it] }
    }
    fun resume(unitId: String?, locator: String?, ordinal: String?): Int {
        val exact = chapters.indexOfFirst { unitId != null && it.unitId == unitId || locator != null && it.locator == locator }
        if (exact >= 0) return exact
        val number = ordinal?.toBigDecimalOrNull()?.takeIf { it.scale() in 0..128 && it.precision() <= 128 }
        return number?.let { target -> chapters.indexOfFirst { it.ordinal?.toBigDecimalOrNull()?.let { value -> value >= target } == true }.takeIf { it >= 0 } } ?: 0
    }
    fun chosen(selected: Set<String>): List<SourceMediaUnit> = chapters.indices.filter { ids[it] in selected && available(it) }.distinctBy { ids[it] }.map { chapters[it] }
}
