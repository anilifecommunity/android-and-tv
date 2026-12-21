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
        filters: SourceCatalogFilterSelection? = null,
        expectedAuthority: SourceResourceAuthority? = null,
        decode: suspend (SourceCatalogOrigin, JsonElement) -> T): T {
        check(expectedMedia == null || expectedConfiguration != null) { "Private source locator needs a current configuration binding" }
        val result = sessions.callWithReceipt(owner, route, method, arguments, background = background, expectedMedia = expectedMedia, expectedProfile = expectedProfile,
            expectedConfiguration = expectedConfiguration, filters = filters, expectedAuthority = expectedAuthority)
        val decoded = decode(SourceCatalogOrigin(result.installation.baseUrl, result.source, result.profileId, result.configurationSha256, result.resources), result.value)
        sessions.requireCurrent(result)
        return decoded
    }

    suspend fun filters(owner: String, route: String, expectedProfile: String): SourceCatalogFilters {
        val result = sessions.callWithReceipt(owner, route, SourceMethod.FILTERS, expectedProfile = expectedProfile)
        try {
            val filters = requireNotNull(result.filters) { "This source does not expose supported filters" }
            sessions.requireCurrent(result)
            return filters
        } catch (failure: Throwable) { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { result.filters?.closeAndJoin() }; throw failure }
    }

    /** Explicit selected-source lookup; a URL is never promoted to a canonical title ID. */
    suspend fun selectedLink(owner: String, route: String, url: String, expectedProfile: String): SourceMediaItem? =
        read(owner, route, SourceMethod.SELECTED_LINK, buildJsonArray { add(url) }, expectedProfile = expectedProfile) { origin, value ->
            val items = decodeSourceMediaPage(origin, value).items
            require(items.size <= 1)
            items.singleOrNull()
        }

    private suspend fun filterAuthority(owner: String, filters: SourceCatalogFilterSelection?, expectedProfile: String?): SourceResourceAuthority? {
        if (filters == null) return null
        filters.snapshot.validate()
        return filters.snapshot.resources().also {
            require(it.installation.ownerKey == owner && (expectedProfile == null || expectedProfile == it.profileId))
        }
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
        continuation: SourceCatalogContinuation? = null, expectedProfile: String? = null,
        filters: SourceCatalogFilterSelection? = null): SourceMediaPage {
        require(query.length <= 512 && page in 1..10_000 && category in setOf("", "sub", "dub"))
        val applied = filterAuthority(owner, filters, expectedProfile)
        val request = SourceCatalogRequest(owner, route, SourceMethod.SEARCH, query, category, null, filters?.fingerprint)
        val offset = continuationOffset(request, page, continuation, expectedProfile)
        val result = read(owner, route, SourceMethod.SEARCH, buildJsonArray {
            add(query); add(page); add(buildJsonObject { put("category", category); offset?.let { put("offset", it) } })
        }, expectedProfile = continuation?.authority?.profileId ?: applied?.profileId ?: expectedProfile,
            expectedConfiguration = continuation?.authority?.configurationSha256 ?: applied?.configurationSha256, filters = filters) { origin, value ->
            cataloguePage(origin, value, request, page, offset)
        }
        continuation?.let { sessions.requireCurrent(it.authority) }
        filters?.snapshot?.validate()
        return result
    }

    suspend fun homeSections(owner: String, route: String, expectedProfile: String? = null): List<SourceHomeSection> =
        read(owner, route, SourceMethod.INFO, JsonArray(emptyList()), expectedProfile = expectedProfile, decode = ::decodeSourceHomeSections)

    suspend fun popular(owner: String, route: String, page: Int, category: String = "sub", section: SourceHomeSection? = null,
        expectedProfile: String? = null, continuation: SourceCatalogContinuation? = null,
        filters: SourceCatalogFilterSelection? = null): SourceMediaPage {
        require(page in 1..10_000 && category in setOf("sub", "dub"))
        require(expectedProfile == null || section == null || section.authority.profileId == expectedProfile)
        section?.let { require(it.authority.installation.ownerKey == owner); sessions.requireCurrent(it.authority) }
        val applied = filterAuthority(owner, filters, expectedProfile)
        val request = SourceCatalogRequest(owner, route, SourceMethod.POPULAR, "", category, section?.id, filters?.fingerprint)
        val offset = continuationOffset(request, page, continuation, expectedProfile)
        val result = read(owner, route, SourceMethod.POPULAR, buildJsonArray { add(buildJsonObject {
            put("page", page); put("category", category); put("dateRange", 7); section?.let { put("section", it.id) }
            offset?.let { put("offset", it) }
        }) }, expectedProfile = continuation?.authority?.profileId ?: section?.authority?.profileId ?: applied?.profileId ?: expectedProfile,
            expectedConfiguration = continuation?.authority?.configurationSha256 ?: section?.authority?.configurationSha256 ?: applied?.configurationSha256,
            filters = filters) { origin, value ->
            cataloguePage(origin, value, request, page, offset)
        }
        section?.let { sessions.requireCurrent(it.authority) }
        continuation?.let { sessions.requireCurrent(it.authority) }
        filters?.snapshot?.validate()
        return result
    }

    suspend fun detail(owner: String, route: String, item: SourceMediaItem, category: String = "sub"): SourceMediaDetail {
        require(category in setOf("sub", "dub"))
        return read(owner, route, SourceMethod.DETAIL, buildJsonArray { add(item.locator); add(buildJsonObject { put("category", category) }) }, item.ref, item.profileId, item.configurationSha256,
            expectedAuthority = item.authority) { origin, value ->
            origin.requireOwned(item.ref)
            decodeSourceMediaDetail(origin, value, item.ref)
        }
    }

    suspend fun units(owner: String, route: String, item: SourceMediaItem, category: String = "sub"): List<SourceMediaUnit> {
        require(category in setOf("sub", "dub"))
        return read(owner, route, if (item.ref.kind in setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL)) SourceMethod.CHAPTERS else SourceMethod.EPISODES,
            buildJsonArray { add(item.locator); add(buildJsonObject { put("category", category) }) }, item.ref, item.profileId, item.configurationSha256,
            expectedAuthority = item.authority) { origin, value -> decodeSourceMediaUnits(origin, item.ref, value) }
    }

    suspend fun pages(owner: String, route: String, unit: SourceMediaUnit, background: Boolean = false): List<SourcePageImage> {
        require(unit.media.kind in setOf(MediaKind.MANGA, MediaKind.COMIC))
        check(unit.configurationSha256 != null) { "Private source locator needs a current configuration binding" }
        val result = sessions.callWithReceipt(owner, route, SourceMethod.PAGES, buildJsonArray { add(unit.locator) },
            expectedMedia = unit.media, expectedProfile = unit.profileId, expectedConfiguration = unit.configurationSha256, background = background,
            expectedAuthority = unit.authority)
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
            expectedMedia = unit.media, expectedProfile = unit.profileId, expectedConfiguration = unit.configurationSha256, expectedAuthority = unit.authority)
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
            unit.media, unit.profileId, requireNotNull(unit.configurationSha256), expectedAuthority = unit.authority) { result ->
            SourceCatalogOrigin(result.installation.baseUrl, result.source).requireOwned(unit.media)
            val sources = result.nativeVideo ?: decodeSourceVideoSources(result.value)
            sessions.requireCurrent(result)
            onUpdate(SourceVideoResult(sources, result.resources))
        }
    }

    suspend fun text(owner: String, route: String, unit: SourceMediaUnit, background: Boolean = false): SourceChapterText {
        require(unit.media.kind == MediaKind.NOVEL)
        return read(owner, route, SourceMethod.TEXT, buildJsonArray { add(unit.locator) }, unit.media, unit.profileId, unit.configurationSha256, background = background,
            expectedAuthority = unit.authority) { origin, value ->
            origin.requireOwned(unit.media)
            decodeSourceChapterText(value, unit.locator).let { chapter -> SourceChapterText(chapter.text, chapter.title,
                chapter.nextChapterLocator, origin.resourceAuthority, chapter.styles, chapter.illustrations.map {
                    SourceNovelIllustration(it.offset, it.alt, it.image?.let { image -> SourcePageImage(image.url, image.headers, origin.resourceAuthority) })
                }) }
        }
    }
}
