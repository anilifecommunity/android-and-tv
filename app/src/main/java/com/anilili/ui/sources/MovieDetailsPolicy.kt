package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.orderedSourceVideoUnits
import com.anilili.data.extensions.sourceVideoNeighbours
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.VideoPosition

internal fun movieTimeLabel(positionMs: Long): String {
    val seconds = positionMs.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    fun two(value: Long) = value.toString().padStart(2, '0')
    val prefix = if (minutes < 60) minutes.toString() else "${minutes / 60}:${two(minutes % 60)}"
    return "$prefix:${two(seconds % 60)}"
}

internal fun movieUnitLabel(unit: SourceMediaUnit): String {
    if (unit.media.kind == MediaKind.MOVIE) return unit.title
    val code = listOfNotNull(unit.season?.let { "S$it" }, unit.ordinal?.let { "E$it" }).joinToString(" ")
    return listOf(code, unit.title).filter { it.isNotBlank() }.distinct().joinToString(" · ")
}

internal fun movieActionLabel(movie: Boolean, position: VideoPosition?): String = when {
    position?.completed == true -> if (movie) "Watch movie again" else "Watch again"
    position != null && position.positionMs > 0 -> "Resume at ${movieTimeLabel(position.positionMs)}"
    movie -> "Watch movie"
    else -> "Play episode"
}

/** History is ordered by last update. Avoid guessing an edition or skipping a missing episode. */
internal fun moviePrimaryUnit(units: List<SourceMediaUnit>, history: Map<String, VideoPosition>): SourceMediaUnit? {
    val available = units.filter { it.unavailable == null }
    val byId = available.associateBy { it.unitId }
    val recent = history.entries.firstOrNull { (id, mark) -> id in byId && (mark.completed || mark.positionMs > 0) }
    val last = recent?.let { byId[it.key] }
    if (last != null && !recent.value.completed) return last
    if (available.firstOrNull()?.media?.kind == MediaKind.MOVIE) return available.singleOrNull()
    if (last != null) {
        val next = sourceVideoNeighbours(units, last).second
        if (next == null && units.any { history[it.unitId]?.completed != true }) return null
        if (next != null && next.unavailable == null && history[next.unitId]?.completed != true) return next
    }
    val ordered = orderedSourceVideoUnits(units)
    val regular = ordered.filter { it.season != 0L }.ifEmpty { ordered }
    val first = regular.firstOrNull { history[it.unitId]?.completed != true } ?: regular.firstOrNull() ?: return null
    if (first.unavailable != null) return null
    val number = first.ordinal?.toBigDecimalOrNull()
    return first.takeUnless {
        ordered.any { other ->
            other !== first && other.season == first.season &&
                (if (number == null) other.ordinal == null else other.ordinal?.toBigDecimalOrNull()?.compareTo(number) == 0)
        }
    }
}

internal enum class MovieWatchFilter(val label: String) { ALL("All"), UNWATCHED("Unwatched"), STARTED("In progress"), DONE("Watched") }

internal fun filterMovieUnits(units: List<SourceMediaUnit>, history: Map<String, VideoPosition>,
    filter: MovieWatchFilter, season: Long?, query: String, reverse: Boolean): List<SourceMediaUnit> {
    val term = query.trim()
    val visible = orderedSourceVideoUnits(units).filter { unit ->
        val mark = history[unit.unitId]
        (season == null || season == unit.season) &&
            (term.isEmpty() || movieUnitLabel(unit).contains(term, ignoreCase = true)) &&
            when (filter) {
                MovieWatchFilter.ALL -> true
                MovieWatchFilter.UNWATCHED -> mark?.completed != true
                MovieWatchFilter.STARTED -> mark != null && !mark.completed && mark.positionMs > 0
                MovieWatchFilter.DONE -> mark?.completed == true
            }
    }
    return if (reverse) visible.asReversed() else visible
}
