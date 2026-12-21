package com.anilili.data.extensions

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.SortOrder

/** Selected source only. Search text is a hint; only actual catalogue identity can leave here. */
internal suspend fun kotatsuSelectedLink(api: MangaParser, input: String): Manga? {
    val link = input.toHttpUrl().also(::requireSourceUrl)
    val domain = (api.domain.toHttpUrlOrNull() ?: "https://${api.domain}".toHttpUrl()).also(::requireSourceUrl)
    require(link.host == domain.host && link.port == domain.port) { "This link belongs to another source domain" }
    if (!api.filterCapabilities.isSearchSupported) return null
    val query = link.pathSegments.lastOrNull { it.isNotBlank() }
        ?.replace(Regex("[-_]+"), " ")?.replace(Regex("\\s+"), " ")?.trim()?.take(512)
        ?.takeIf { it.isNotEmpty() && Charsets.UTF_8.newEncoder().canEncode(it) } ?: return null
    val orders = api.availableSortOrders.also { require(it.isNotEmpty() && it.size <= 32) }
    val order = orders.firstOrNull { it == SortOrder.RELEVANCE } ?: orders.first()
    val matches = linkedMapOf<Pair<Long, String>, Manga>()
    var offset = 0
    repeat(2) {
        currentCoroutineContext().ensureActive()
        val rows = api.getList(offset, order, MangaListFilter(query = query))
        require(rows.size <= 300) { "Comics shared-link catalogue limit" }
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            require(row.source.name == api.source.name) { "Shared-link result belongs to another source" }
            if (row.publicUrl.toHttpUrlOrNull() == link) matches[row.id to row.url] = row
        }
        if (rows.isEmpty()) return matches.values.singleOrNull()
        offset += rows.size // raw results, including duplicates and nonmatching rows
    }
    return matches.values.singleOrNull()
}
