package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.*

// This origin is an identity namespace, not an API endpoint; renaming a repository cannot rewrite it.
internal const val KOTATSU_SOURCE_ORIGIN = "https://github.com/Kotatsu-Redo/kotatsu-parsers-redo/"

internal class KotatsuSourceDescription(val metadata: KotatsuSourceMetadata,
    override val versionCode: Long, override val version: String) : SourceDescriptor {
    override val engine = "kotatsu"
    override val sourceId = metadata.sourceId
    override val identity = "$engine:$sourceId"
    override val name = metadata.title
    override val humanLanguages = listOf(metadata.locale.ifBlank { "und" })
    // Stable image kind: a source's format/label update cannot transfer canonical title identities.
    override val contentKinds = setOf(MediaKind.MANGA)
    override val capabilities = setOf("search", "detail", "chapters", "pages", "settings", "filters")
    override val visibility = if (metadata.contentType == "HENTAI") "adult" else "unknown-conservative"
    val ownerKey = metadata.ownerKey
    val format = when (metadata.contentType) {
        "COMICS" -> "COMIC"
        "MANGA", "OTHER" -> null // generic Manga sources can include webtoons and mixed formats
        else -> metadata.contentType
    }
    init {
        require(versionCode in 1..MAX_EXTENSION_INTEGER && version.matches(Regex("[a-f0-9]{10,40}"))
            && KOTATSU_SOURCE_REVISION.startsWith(version))
        require(metadata.contentType != "NOVEL") { "Novel source requires a text host" }
    }
    override fun toString() = "KotatsuSourceDescription"
}

internal fun kotatsuHomeId(order: SortOrder) = extensionSha256(extensionCanonical(buildJsonArray {
    add("kotatsu-home-v1"); add(order.name)
}))

internal suspend fun kotatsuCall(api: MangaParser, source: KotatsuSourceDescription,
    method: SourceMethod, arguments: JsonArray, filters: SourceCatalogFilterSelection? = null): JsonElement {
    require(api.source.name == source.metadata.originalName)
    val orders = api.availableSortOrders.toList().also { require(it.isNotEmpty() && it.size <= 32) }
    val homeOrders = orders.filterNot { it == SortOrder.RELEVANCE }.ifEmpty { orders }
    val query = if (method == SourceMethod.SEARCH)
        requireNotNull(buildJsonObject { put("query", arguments[0]) }.sourceText("query", 512)) else ""
    fun options() = arguments.getOrNull(if (method == SourceMethod.SEARCH) 2 else 0)?.extensionObject() ?: JsonObject(emptyMap())
    return when (method) {
        SourceMethod.SELECTED_LINK -> {
            require(arguments.size == 1)
            val match = kotatsuSelectedLink(api, arguments[0].extensionString(8192))
            buildJsonObject { put("items", buildJsonArray { match?.let { add(kotatsuItem(api, source, it)) } }) }
        }
        SourceMethod.INFO -> buildJsonObject {
            put("name", source.name); put("id", source.sourceId); put("supportsSearch", api.filterCapabilities.isSearchSupported)
            put("homeSections", buildJsonArray { homeOrders.forEach { order -> add(buildJsonObject {
                put("id", kotatsuHomeId(order)); put("label", kotatsuSortLabel(order))
            }) } })
        }
        SourceMethod.SEARCH, SourceMethod.POPULAR, SourceMethod.HOME, SourceMethod.HOME_PAGE -> {
            val opts = options()
            val page = if (method == SourceMethod.SEARCH) arguments[1].extensionInteger(1, 10_000).toInt()
                else opts["page"]?.extensionInteger(1, 10_000)?.toInt() ?: 1
            val offset = opts["offset"]?.extensionInteger(0, 3_000_000)?.toInt()
                ?: 0.also { require(page == 1) { "Comics offset continuation is required" } }
            if (query.isNotEmpty() && !api.filterCapabilities.isSearchSupported) throw SourceMethodUnavailable(SourceMethod.SEARCH)
            val applied = filters?.let { (it.snapshot as? KotatsuCatalogFilters ?: error("Compiled source filter backend changed")).resolve(api, it, query) }
            val order = applied?.first ?: if (method == SourceMethod.SEARCH && query.isNotEmpty()) orders.firstOrNull { it == SortOrder.RELEVANCE } ?: orders.first()
                else opts.sourceText("section", 64)?.let { id -> requireNotNull(homeOrders.firstOrNull { kotatsuHomeId(it) == id }) }
                    ?: homeOrders.first()
            val raw = api.getList(offset, order, applied?.second ?: MangaListFilter(query = query.takeIf { it.isNotEmpty() }))
            require(raw.size <= 300) { "Comics catalogue page limit" }
            buildJsonObject {
                put("hasMore", raw.isNotEmpty())
                put("items", JsonArray(raw.map { manga -> currentCoroutineContext().ensureActive(); kotatsuItem(api, source, manga) }))
            }
        }
        SourceMethod.DETAIL, SourceMethod.CHAPTERS -> {
            val original = KotatsuModelCodec.title(api.source, arguments[0].extensionString(8192))
            val updated = api.getDetails(original)
            currentCoroutineContext().ensureActive()
            require(updated.id == original.id && updated.url == original.url && updated.source.name == original.source.name) {
                "Comics details changed their original identity"
            }
            val chapters = kotatsuChapters(api.source, updated.chapters.orEmpty())
            if (method == SourceMethod.CHAPTERS) chapters
            else JsonObject(kotatsuItem(api, source, updated) + if (updated.chapters != null) mapOf("chapters" to chapters) else emptyMap())
        }
        else -> throw SourceMethodUnavailable(method) // actual pages retain a typed owned image chapter
    }
}

private fun kotatsuItem(api: MangaParser, source: KotatsuSourceDescription, manga: Manga): JsonObject = buildJsonObject {
    require(manga.source.name == source.metadata.originalName)
    put("id", manga.id.toString()); put("url", KotatsuModelCodec.title(api.source, manga)); put("title", manga.title)
    put("type", "manga"); source.format?.let { put("format", it) }
    (manga.largeCoverUrl ?: manga.coverUrl)?.takeIf { it.isNotBlank() }?.let { cover ->
        put("cover", cover)
        val headers = api.getRequestHeaders()
        put("coverHeaders", buildJsonObject { headers.names().forEach { put(it, headers.values(it).joinToString(", ")) } })
    }
    manga.description?.let { put("description", it) }
    if (manga.authors.isNotEmpty()) put("author", manga.authors.joinToString(", "))
    put("genres", JsonArray(manga.tags.map { JsonPrimitive(it.title) }))
    manga.state?.let { put("status", it.name) }
    if (manga.hasRating) put("score", manga.rating.toDouble() * 100)
    when {
        source.visibility == "adult" || manga.contentRating == ContentRating.ADULT -> put("isAdult", true)
        manga.contentRating != null -> put("isAdult", false)
        else -> Unit
    }
}

private suspend fun kotatsuChapters(source: ParserMangaSource, chapters: List<MangaChapter>): JsonArray {
    require(chapters.size <= 20_000 && chapters.map { it.id }.distinct().size == chapters.size) { "Invalid Comics chapter identities" }
    val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
    return JsonArray(chapters.map { chapter ->
        currentCoroutineContext().ensureActive()
        val title = chapter.title?.takeIf { it.isNotBlank() } ?: listOfNotNull(
            chapter.volumeString()?.let { "Vol. $it" }, chapter.numberString()?.let { "Chapter $it" }).joinToString(" · ").ifEmpty { "Chapter" }
        buildJsonObject {
            put("id", chapter.id.toString()); put("url", KotatsuModelCodec.chapter(source, chapter)); put("title", title)
            if (chapter.number > 0 && chapter.number.isFinite()) put("number", BigDecimal(chapter.number.toString()).stripTrailingZeros().toPlainString())
            listOfNotNull(chapter.scanlator?.takeIf { it.isNotBlank() }, chapter.branch?.takeIf { it.isNotBlank() })
                .distinct().takeIf { it.isNotEmpty() }?.let { put("scanlator", it.joinToString(" · ")) }
            if (chapter.uploadDate > 0) put("date", date.format(Date(chapter.uploadDate)))
        }
    })
}

private fun kotatsuSortLabel(order: SortOrder) = when (order) {
    SortOrder.UPDATED -> "Latest updates"; SortOrder.UPDATED_ASC -> "Oldest updates"
    SortOrder.POPULARITY -> "Popular"; SortOrder.POPULARITY_ASC -> "Least popular"
    SortOrder.RATING -> "Top rated"; SortOrder.RATING_ASC -> "Lowest rated"
    SortOrder.NEWEST -> "Newest"; SortOrder.NEWEST_ASC -> "Oldest"
    SortOrder.ALPHABETICAL -> "Title A–Z"; SortOrder.ALPHABETICAL_DESC -> "Title Z–A"
    SortOrder.ADDED -> "Recently added"; SortOrder.ADDED_ASC -> "Earliest added"; SortOrder.RELEVANCE -> "Relevance"
    SortOrder.POPULARITY_HOUR -> "Popular this hour"; SortOrder.POPULARITY_TODAY -> "Popular today"
    SortOrder.POPULARITY_WEEK -> "Popular this week"; SortOrder.POPULARITY_MONTH -> "Popular this month"
    SortOrder.POPULARITY_YEAR -> "Popular this year"
}
