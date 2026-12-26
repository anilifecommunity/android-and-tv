package com.anilili.ui.sources

import androidx.compose.runtime.*
import com.anilili.data.extensions.*
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.ExtensionSourceChoices
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal const val MOVIE_SEARCH_SOURCE_LIMIT = 4

// Offers for other package versions (or aliases) do not describe the installed search implementation.
internal fun SourceInventoryItem.movieDescriptor(): SourceDescriptor? {
    val installed = installation ?: return null
    return native?.source ?: offers.firstOrNull {
        it.source.entrySha256 == installed.entrySha256 && it.source.identity == installed.identity &&
            it.repository.trust.baseUrl == installed.baseUrl
    }?.source
}

internal fun movieSearchSources(inventory: SourcesState, profile: String, choices: ExtensionSourceChoices?,
    selection: ContentSelection): List<SourceInventoryItem> {
    if (inventory.profileId != profile || choices == null || selection.mode != ContentMode.MOVIE_TV) return emptyList()
    return inventory.items.filter { row ->
        val installed = row.installation ?: return@filter false
        if (!installed.active || installed.ownerKey != row.key || row.key in choices.disabled ||
            row.native?.let { it.profileId != profile || !it.parent.active } == true) return@filter false
        val descriptor = row.movieDescriptor() ?: return@filter row.supportsContent(selection)
        "search" in descriptor.capabilities && descriptor.contentKinds.any { it in selection.kinds }
    }.distinctBy { it.key }.sortedBy { choices.priority.indexOf(it.key).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE }
}

internal enum class MovieSearchOrder(val label: String) {
    SOURCE("Source order"), TITLE("A–Z"), SCORE("Top rated")
}

internal class MovieSearchHit(val source: SourceInventoryItem, val item: SourceMediaItem)

internal data class MovieSearchPage(
    val source: SourceInventoryItem,
    val results: SourceBrowseState = SourceBrowseState(),
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal fun movieSearchGenres(pages: List<MovieSearchPage>): List<String> =
    pages.asSequence().flatMap { it.results.items }.flatMap { it.genres }.map { it.trim() }
        .filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(128)
        .sortedWith(String.CASE_INSENSITIVE_ORDER).toList()

internal fun movieSearchHits(pages: List<MovieSearchPage>, order: MovieSearchOrder, genre: String?): List<MovieSearchHit> {
    val hits = pages.flatMap { page ->
        page.results.items.filter { item -> genre == null || item.genres.any { it.trim().equals(genre, true) } }
            .map { MovieSearchHit(page.source, it) }
    }
    return when (order) {
        MovieSearchOrder.SOURCE -> hits
        MovieSearchOrder.TITLE -> hits.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.item.title })
        MovieSearchOrder.SCORE -> hits.sortedByDescending { it.item.score }
    }
}

/** One explicit submission. Keep private item locators in memory and each source's pages independent. */
internal class MovieSearch(
    private val scope: CoroutineScope,
    val query: String,
    sources: List<SourceInventoryItem>,
    private val selection: ContentSelection,
    private val hideAdult: Boolean,
    private val load: suspend (SourceInventoryItem, Int) -> SourceMediaPage,
) {
    init {
        require(query.isNotBlank() && query.length <= 512 && selection.mode == ContentMode.MOVIE_TV)
        require(sources.size in 1..MOVIE_SEARCH_SOURCE_LIMIT && sources.distinctBy { it.key }.size == sources.size)
    }

    var pages by mutableStateOf(sources.map { MovieSearchPage(it) })
        private set
    private val slots = Semaphore(2)
    // Share the ordinary source browser's 2,000-title budget across selected providers.
    private val titleLimit = 2_000 / sources.size
    private val jobs = mutableMapOf<String, Job>()

    fun start() = pages.forEach { more(it) }

    fun more(page: MovieSearchPage) {
        if (page.loading || pages.none { it === page } || page.results.page > 0 && !page.results.more) return
        val source = page.source
        val pending = page.copy(loading = true, failed = false)
        replace(page, pending)
        jobs[source.key] = scope.launch {
            try {
                val number = page.results.page + 1
                val result = slots.withPermit { load(source, number) }
                ensureActive()
                val next = page.results.withPage(result, number, hideAdult, selection)
                val limited = if (next.items.size > titleLimit || next.items.size == titleLimit && next.more)
                    next.copy(items = next.items.take(titleLimit), more = false,
                        message = "Narrow your search to see additional results.") else next
                replace(pending, MovieSearchPage(source, limited))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Give this source its own retry without displaying private provider errors.
            } finally {
                // A cancelled request never publishes after a newer retry.
                replace(pending, page.copy(failed = true))
            }
        }
    }

    private fun replace(before: MovieSearchPage, after: MovieSearchPage) {
        if (pages.any { it === before }) pages = pages.map { if (it === before) after else it }
    }

    fun stop() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        pages = pages.map { if (it.loading) it.copy(loading = false, failed = true) else it }
    }
}
