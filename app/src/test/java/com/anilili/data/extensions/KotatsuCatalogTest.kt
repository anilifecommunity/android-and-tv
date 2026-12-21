package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.model.MediaKind
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.*
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.model.search.MangaSearchQuery
import org.koitharu.kotatsu.parsers.model.search.MangaSearchQueryCapabilities
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(InternalParsersApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuCatalogTest {
    private fun provider(type: ContentType = ContentType.MANGA, name: String = "FIXTURE") =
        object : ParserMangaSource(name, "Fixture", "en", type, false) {}
    internal class Api(override val source: ParserMangaSource) : MangaParser {
        override var availableSortOrders = setOf(SortOrder.POPULARITY, SortOrder.UPDATED, SortOrder.RELEVANCE)
        override val searchQueryCapabilities: MangaSearchQueryCapabilities get() = error("Legacy query must not run")
        override var filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
        override val config = object : MangaSourceConfig { override fun <T> get(key: ConfigKey<T>) = key.defaultValue }
        override val authorizationProvider: MangaParserAuthProvider? = null
        override val configKeyDomain = ConfigKey.Domain("books.example")
        override val domain = "books.example"
        var seenOffset = -1; var seenOrder: SortOrder? = null; var seenQuery: String? = null
        var rows = listOf(manga())
        var getListOverride: (suspend (Int, SortOrder, MangaListFilter) -> List<Manga>)? = null
        var pagesOverride: (suspend (MangaChapter) -> List<MangaPage>)? = null
        var pageUrlOverride: (suspend (MangaPage) -> String)? = null
        var interceptorOverride: ((Interceptor.Chain) -> Response)? = null
        var headers = Headers.Builder().build()
        var options = MangaListFilterOptions()
        var seenFilter: MangaListFilter? = null
        var details: ((Manga) -> Manga) = { it.copy(description = "Fresh details", chapters = listOf(
            MangaChapter(Long.MIN_VALUE, null, 12.5f, 2, "opaque:chapter", "Team", 0, "English", source))) }
        fun manga(id: Long = 9007199254740993L) = Manga(id, "Original", emptySet(), "/original", "https://books.example/original",
            .75f, ContentRating.SAFE, null, emptySet(), MangaState.ONGOING, setOf("Author"), source = source)
        override suspend fun getList(query: MangaSearchQuery): List<Manga> = error("Legacy query must not run")
        override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
            seenOffset = offset; seenOrder = order; seenQuery = filter.query
            seenFilter = filter
            return getListOverride?.invoke(offset, order, filter) ?: rows
        }
        override suspend fun getDetails(manga: Manga) = details(manga)
        override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = pagesOverride?.invoke(chapter) ?: error("Catalogue must not fetch pages")
        override suspend fun getPageUrl(page: MangaPage): String = pageUrlOverride?.invoke(page) ?: error("Catalogue must not resolve images")
        override suspend fun getFilterOptions() = options
        override suspend fun getFavicons(): Favicons = error("No favicon request")
        override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) { keys += configKeyDomain }
        override suspend fun getRelatedManga(seed: Manga): List<Manga> = error("Related catalogue is demand-owned")
        override fun getRequestHeaders() = headers
        override fun intercept(chain: Interceptor.Chain): Response = interceptorOverride?.invoke(chain) ?: chain.proceed(chain.request())
    }
    private fun description(api: Api) = KotatsuSourceDescription(KotatsuSourceMetadata(api.source), 1796343643, "22e1c623c9")
    private fun origin(source: SourceDescriptor) = SourceCatalogOrigin(KOTATSU_SOURCE_ORIGIN, source)

    @Test fun actualSortSectionsAndRawOffsetsDoNotUsePageSizeGuesses() = runBlocking<Unit> {
        val api = Api(provider()); val source = description(api)
        val info = kotatsuCall(api, source, SourceMethod.INFO, JsonArray(emptyList())).jsonObject
        val sections = info.getValue("homeSections").jsonArray
        assertEquals(2, sections.size)
        assertEquals(kotatsuHomeId(SortOrder.UPDATED), sections[1].jsonObject.getValue("id").jsonPrimitive.content)
        val page = kotatsuCall(api, source, SourceMethod.POPULAR, buildJsonArray { add(buildJsonObject {
            put("page", 2); put("offset", 23); put("section", kotatsuHomeId(SortOrder.UPDATED))
        }) })
        assertEquals(23, api.seenOffset); assertEquals(SortOrder.UPDATED, api.seenOrder)
        assertEquals(true, decodeSourceMediaPage(origin(source), page).hasMore)
        kotatsuCall(api, source, SourceMethod.SEARCH, buildJsonArray { add("query"); add(2); add(buildJsonObject { put("offset", 47) }) })
        assertEquals(47, api.seenOffset); assertEquals(SortOrder.RELEVANCE, api.seenOrder); assertEquals("query", api.seenQuery)
        api.rows = emptyList()
        val empty = kotatsuCall(api, source, SourceMethod.SEARCH, buildJsonArray { add(""); add(1) })
        assertEquals(false, decodeSourceMediaPage(origin(source), empty).hasMore)
        assertTrue(runCatching { kotatsuCall(api, source, SourceMethod.POPULAR, buildJsonArray { add(buildJsonObject { put("page", 2) }) }) }.isFailure)
        api.rows = List(301) { api.manga(it.toLong()) }
        assertTrue(runCatching { kotatsuCall(api, source, SourceMethod.SEARCH, buildJsonArray { add(""); add(1) }) }.isFailure)
        api.filterCapabilities = MangaListFilterCapabilities(isSearchSupported = false)
        assertTrue(runCatching { kotatsuCall(api, source, SourceMethod.SEARCH, buildJsonArray { add("query"); add(1) }) }.exceptionOrNull() is SourceMethodUnavailable)
    }

    @Test fun detailsAndChapterBranchesKeepOriginalLongIdsAndRejectIdentityMutation() = runBlocking<Unit> {
        val api = Api(provider()); val source = description(api)
        val raw = kotatsuCall(api, source, SourceMethod.POPULAR, JsonArray(emptyList()))
        val item = decodeSourceMediaPage(origin(source), raw).items.single()
        assertEquals("9007199254740993", KotatsuModelCodec.title(api.source, item.locator).id.toString())
        val details = decodeSourceMediaDetail(origin(source), kotatsuCall(api, source, SourceMethod.DETAIL,
            buildJsonArray { add(item.locator) }), item.ref)
        assertEquals(item.ref.target, details.item.ref.target)
        assertEquals("75.0", details.item.score.toString())
        assertNull(details.contentClassification) // source score/adult flags never manufacture age certification
        val unit = details.units!!.single()
        assertEquals("12.5", unit.ordinal); assertEquals("Team · English", unit.scanlator)
        assertEquals(Long.MIN_VALUE, KotatsuModelCodec.chapter(api.source, unit.locator).id)
        for (changed in listOf<(Manga) -> Manga>({ it.copy(id = 7) }, { it.copy(url = "/other") }, { it.copy(source = provider(name = "OTHER")) })) {
            api.details = changed
            assertTrue(runCatching { kotatsuCall(api, source, SourceMethod.DETAIL, buildJsonArray { add(item.locator) }) }.isFailure)
        }
    }

    @Test fun classificationChangesDoNotRekeyTitlesAndMixedComicsRemainInAll() = runBlocking<Unit> {
        val source = provider(); val api = Api(source); val generic = description(api)
        val before = decodeSourceMediaPage(origin(generic), kotatsuCall(api, generic, SourceMethod.POPULAR, JsonArray(emptyList()))).items.single()
        assertNull(before.ref.format); assertTrue(ContentSelection(ContentMode.COMICS).matches(before.ref))
        val changed = Api(provider(ContentType.COMICS)); val comic = description(changed)
        val after = decodeSourceMediaPage(origin(comic), kotatsuCall(changed, comic, SourceMethod.POPULAR, JsonArray(emptyList()))).items.single()
        assertEquals(before.ref.target, after.ref.target); assertEquals("COMIC", after.ref.format)
        assertEquals(setOf(MediaKind.MANGA), comic.contentKinds)
        val adultApi = Api(provider(ContentType.HENTAI)); val adult = description(adultApi)
        assertTrue(decodeSourceMediaPage(origin(adult), kotatsuCall(adultApi, adult, SourceMethod.POPULAR, JsonArray(emptyList()))).items.single().isAdult == true)
        assertTrue(runCatching { description(Api(provider(ContentType.NOVEL))) }.isFailure)
    }
}
