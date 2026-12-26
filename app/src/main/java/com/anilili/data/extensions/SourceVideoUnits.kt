package com.anilili.data.extensions

import com.anilili.data.model.MediaKind

/** Number only explicit source seasons/episodes; unnumbered extras retain their source order. */
internal fun orderedSourceVideoUnits(units: List<SourceMediaUnit>): List<SourceMediaUnit> {
    if (units.any { it.media.kind !in setOf(MediaKind.ANIME, MediaKind.TV) }) return units
    return units.groupBy { it.season }.entries.sortedWith(compareBy(nullsLast()) { it.key }).flatMap { (_, season) ->
        if (season.all { it.ordinal != null }) season.sortedBy { it.ordinal!!.toBigDecimal() } else season
    }
}

/** A conflicting next position needs an explicit choice; editions and unknown seasons never silently merge. */
internal fun sourceVideoNeighbours(units: List<SourceMediaUnit>, current: SourceMediaUnit): Pair<SourceMediaUnit?, SourceMediaUnit?> {
    if (current.media.kind !in setOf(MediaKind.ANIME, MediaKind.TV) || current.ordinal == null || current !in units) return null to null
    val eligible = units.filter { it.media.target == current.media.target && it.profileId == current.profileId &&
        it.configurationSha256 == current.configurationSha256 && it.scanlator == current.scanlator && it.ordinal != null &&
        (it.season == null) == (current.season == null) }
    fun compare(a: SourceMediaUnit, b: SourceMediaUnit): Int = compareValues(a.season, b.season).takeIf { it != 0 }
        ?: a.ordinal!!.toBigDecimal().compareTo(b.ordinal!!.toBigDecimal())
    fun adjacent(step: Int): SourceMediaUnit? {
        val candidates = eligible.filter { if (step > 0) compare(it, current) > 0 else compare(it, current) < 0 }
        val next = if (step > 0) candidates.minWithOrNull(::compare) else candidates.maxWithOrNull(::compare)
        // Stop at an unavailable TV episode instead of offering a dead button or skipping ahead.
        if (current.media.kind == MediaKind.TV && next?.unavailable != null) return null
        return next?.takeIf { chosen -> eligible.filter { compare(it, chosen) == 0 }.distinctBy { it.ref }.size == 1 }
    }
    return adjacent(-1) to adjacent(1)
}
