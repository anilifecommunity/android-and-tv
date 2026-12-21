package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import kotlinx.serialization.json.*
import kotlinx.coroutines.ensureActive

/** Typed native consumers reuse the exact verified invocation, without another package/CAS load. */
internal class SourceCatalogRepository(private val sessions: SourceSessionController) {
    private suspend fun <T> read(owner: String, route: String, method: SourceMethod, arguments: JsonArray,
        expectedMedia: MediaRef? = null, expectedProfile: String? = null, expectedConfiguration: String? = null,
        background: Boolean = false,
        decode: suspend (SourceCatalogOrigin, JsonElement) -> T): T {
        check(expectedMedia == null || expectedConfiguration != null) { "Private source locator needs a current configuration binding" }
        val result = sessions.callWithReceipt(owner, route, method, arguments, background = background, expectedMedia = expectedMedia, expectedProfile = expectedProfile, expectedConfiguration = expectedConfiguration)
        val decoded = decode(SourceCatalogOrigin(result.installation.baseUrl, result.source, result.profileId, result.configurationSha256, result.resources), result.value)
        sessions.requireCurrent(result)
        return decoded
    }

    private suspend fun continuationOffset(request: SourceCatalogRequest, page: Int,
        continuation: SourceCatalogContinuation?, expectedProfile: String?): Int? {
        if (continuation == null) return if (page == 1) 0 else null // legacy page-based callers
        continuation.requireRequest(request, page)
        require(expectedProfile == null || continuation.authority.profileId == expectedProfile)
        sessions.requireCurrent(continuation.authority)
        return continuation.rawOffset
    }

    private suspend fun cataloguePage(origin: SourceCatalogOrigin, value: JsonElement, request: SourceCatalogRequest,
        page: Int, offset: Int?): SourceMediaPage {
        val decoded = decodeSourceMediaPage(origin, value)
        val next = offset?.let { SourceCatalogContinuation.after(request, requireNotNull(origin.resourceAuthority),
            page, it, decoded.items.size, decoded.hasMore) }
        return SourceMediaPage(decoded.items, decoded.hasMore, next)
    }

    suspend fun search(owner: String, route: String, query: String, page: Int, category: String = "",
        continuation: SourceCatalogContinuation? = null, expectedProfile: String? = null): SourceMediaPage {
        require(query.length <= 512 && page in 1..10_000 && category in setOf("", "sub", "dub"))
        val request = SourceCatalogRequest(owner, route, SourceMethod.SEARCH, query, category, null)
        val offset = continuationOffset(request, page, continuation, expectedProfile)
        val result = read(owner, route, SourceMethod.SEARCH, buildJsonArray {
            add(query); add(page); add(buildJsonObject { put("category", category); offset?.let { put("offset", it) } })
        }, expectedProfile = continuation?.authority?.profileId ?: expectedProfile,
            expectedConfiguration = continuation?.authority?.configurationSha256) { origin, value ->
            cataloguePage(origin, value, request, page, offset)
        }
        continuation?.let { sessions.requireCurrent(it.authority) }
        return result
    }

    suspend fun homeSections(owner: String, route: String, expectedProfile: String? = null): List<SourceHomeSection> =
        read(owner, route, SourceMethod.INFO, JsonArray(emptyList()), expectedProfile = expectedProfile, decode = ::decodeSourceHomeSections)

    suspend fun popular(owner: String, route: String, page: Int, category: String = "sub", section: SourceHomeSection? = null,
        expectedProfile: String? = null, continuation: SourceCatalogContinuation? = null): SourceMediaPage {
        require(page in 1..10_000 && category in setOf("sub", "dub"))
        require(expectedProfile == null || section == null || section.authority.profileId == expectedProfile)
        section?.let { require(it.authority.installation.ownerKey == owner); sessions.requireCurrent(it.authority) }
        val request = SourceCatalogRequest(owner, route, SourceMethod.POPULAR, "", category, section?.id)
        val offset = continuationOffset(request, page, continuation, expectedProfile)
        val result = read(owner, route, SourceMethod.POPULAR, buildJsonArray { add(buildJsonObject {
            put("page", page); put("category", category); put("dateRange", 7); section?.let { put("section", it.id) }
            offset?.let { put("offset", it) }
        }) }, expectedProfile = continuation?.authority?.profileId ?: section?.authority?.profileId ?: expectedProfile,
            expectedConfiguration = continuation?.authority?.configurationSha256 ?: section?.authority?.configurationSha256) { origin, value ->
            cataloguePage(origin, value, request, page, offset)
        }
        section?.let { sessions.requireCurrent(it.authority) }
        continuation?.let { sessions.requireCurrent(it.authority) }
        return result
    }

    suspend fun detail(owner: String, route: String, item: SourceMediaItem, category: String = "sub"): SourceMediaDetail {
        require(category in setOf("sub", "dub"))
        return read(owner, route, SourceMethod.DETAIL, buildJsonArray { add(item.locator); add(buildJsonObject { put("category", category) }) }, item.ref, item.profileId, item.configurationSha256) { origin, value ->
            origin.requireOwned(item.ref)
            decodeSourceMediaDetail(origin, value, item.ref)
        }
    }

    suspend fun units(owner: String, route: String, item: SourceMediaItem, category: String = "sub"): List<SourceMediaUnit> {
        require(category in setOf("sub", "dub"))
        return read(owner, route, if (item.ref.kind in setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL)) SourceMethod.CHAPTERS else SourceMethod.EPISODES,
            buildJsonArray { add(item.locator); add(buildJsonObject { put("category", category) }) }, item.ref, item.profileId, item.configurationSha256) { origin, value -> decodeSourceMediaUnits(origin, item.ref, value) }
    }

    suspend fun pages(owner: String, route: String, unit: SourceMediaUnit, background: Boolean = false): List<SourcePageImage> {
        require(unit.media.kind in setOf(MediaKind.MANGA, MediaKind.COMIC))
        check(unit.configurationSha256 != null) { "Private source locator needs a current configuration binding" }
        val result = sessions.callWithReceipt(owner, route, SourceMethod.PAGES, buildJsonArray { add(unit.locator) },
            expectedMedia = unit.media, expectedProfile = unit.profileId, expectedConfiguration = unit.configurationSha256, background = background)
        try {
            SourceCatalogOrigin(result.installation.baseUrl, result.source).requireOwned(unit.media)
            val pages = result.nativeImages?.images() ?: decodeSourcePages(result.value).map { SourcePageImage(it.url, it.headers, result.resources) }
            sessions.requireCurrent(result); kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return pages
        } catch (failure: Throwable) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { result.nativeImages?.closeAndJoin() }; throw failure
        }
    }

    suspend fun streams(owner: String, route: String, unit: SourceMediaUnit, category: String = "sub"): SourceVideoResult {
        require(unit.media.kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) && unit.unavailable == null && category in setOf("sub", "dub"))
        check(unit.configurationSha256 != null) { "Private source locator needs a current configuration binding" }
        val result = sessions.callWithReceipt(owner, route, SourceMethod.STREAMS,
            buildJsonArray { add(unit.locator); add(buildJsonObject { put("category", category) }) },
            expectedMedia = unit.media, expectedProfile = unit.profileId, expectedConfiguration = unit.configurationSha256)
        SourceCatalogOrigin(result.installation.baseUrl, result.source).requireOwned(unit.media)
        val sources = result.nativeVideo ?: decodeSourceVideoSources(result.value)
        sessions.requireCurrent(result)
        return SourceVideoResult(sources, result.resources)
    }

    suspend fun observeStreams(owner: String, route: String, unit: SourceMediaUnit, category: String = "sub",
        onUpdate: suspend (SourceVideoResult) -> Unit) {
        require(unit.media.kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) && unit.unavailable == null && category in setOf("sub", "dub"))
        sessions.observeVideoWithReceipt(owner, route,
            buildJsonArray { add(unit.locator); add(buildJsonObject { put("category", category) }) },
            unit.media, unit.profileId, requireNotNull(unit.configurationSha256)) { result ->
            SourceCatalogOrigin(result.installation.baseUrl, result.source).requireOwned(unit.media)
            val sources = result.nativeVideo ?: decodeSourceVideoSources(result.value)
            sessions.requireCurrent(result)
            onUpdate(SourceVideoResult(sources, result.resources))
        }
    }

    suspend fun text(owner: String, route: String, unit: SourceMediaUnit, background: Boolean = false): SourceChapterText {
        require(unit.media.kind == MediaKind.NOVEL)
        return read(owner, route, SourceMethod.TEXT, buildJsonArray { add(unit.locator) }, unit.media, unit.profileId, unit.configurationSha256, background = background) { origin, value ->
            origin.requireOwned(unit.media)
            decodeSourceChapterText(value, unit.locator).let { chapter -> SourceChapterText(chapter.text, chapter.title,
                chapter.nextChapterLocator, origin.resourceAuthority, chapter.styles, chapter.illustrations.map {
                    SourceNovelIllustration(it.offset, it.alt, it.image?.let { image -> SourcePageImage(image.url, image.headers, origin.resourceAuthority) })
                }) }
        }
    }
}
