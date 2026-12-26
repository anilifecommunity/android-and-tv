package com.anilili.ui.sources

import com.anilili.data.library.SourceLibraryEntry
import com.anilili.data.library.SourceLibraryPage
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.VideoPosition
import kotlinx.coroutines.yield
import java.util.PriorityQueue

internal enum class MovieLibraryOrder(val label: String) {
    UPDATED("Recently updated"),
    WATCHED("Last watched"),
    TITLE("Title A–Z"),
    REVERSE_TITLE("Title Z–A"),
}

internal class MovieLibraryWindow(val page: SourceLibraryPage, val more: Boolean)

/**
 * The store pages by last update. For an explicit alternate order, scan the filtered pages,
 * retaining only the next window and one lookahead. The source identity breaks title/date ties.
 * Never reorder series groups or custom lists, which have their own member order.
 */
internal suspend fun sortedMovieLibraryWindow(
    order: MovieLibraryOrder,
    after: SourceLibraryEntry?,
    limit: Int = 100,
    read: suspend (Int) -> SourceLibraryPage,
): MovieLibraryWindow {
    require(limit in 1..1000)
    val byTitle = compareBy<SourceLibraryEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
    val comparator = when (order) {
        MovieLibraryOrder.WATCHED -> compareByDescending<SourceLibraryEntry> { it.watchedAt }.then(byTitle)
        MovieLibraryOrder.TITLE -> byTitle
        MovieLibraryOrder.REVERSE_TITLE -> byTitle.reversed()
        MovieLibraryOrder.UPDATED -> error("Use the original page order for recently updated titles")
    }.thenBy { it.ref.kind }.thenBy { it.ref.mediaKey }
    val window = PriorityQueue(limit + 1, comparator.reversed())
    var cursor = 0
    do {
        yield()
        val page = read(cursor)
        for (entry in page.entries) {
            if (after != null && comparator.compare(entry, after) <= 0) continue
            window.offer(entry)
            if (window.size > limit + 1) window.poll()
        }
        cursor = page.nextOffset ?: break
    } while (true)
    val more = window.size > limit
    if (more) window.poll()
    return MovieLibraryWindow(SourceLibraryPage(window.sortedWith(comparator), null), more)
}

internal fun movieLibraryPlayLabel(kind: MediaKind, position: VideoPosition?): String {
    val episode = kind == MediaKind.TV
    return when {
        position?.completed == true -> if (episode) "Replay last episode" else "Watch again"
        position == null || position.positionMs <= 0 -> if (episode) "Play last episode" else "Play movie"
        else -> {
            val start = movieTimeLabel(position.positionMs)
            val duration = position.durationMs.takeIf { it > 0 }?.let { " / ${movieTimeLabel(it)}" }.orEmpty()
            if (episode) "Resume episode · $start$duration" else "Resume movie · $start$duration"
        }
    }
}
