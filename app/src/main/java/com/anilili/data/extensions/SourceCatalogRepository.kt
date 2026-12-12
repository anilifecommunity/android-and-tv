package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import kotlinx.serialization.json.*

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

    suspend fun search(owner: String, route: String, query: String, page: Int, category: String = ""): SourceMediaPage {
        require(query.length <= 512 && page in 1..10_000 && category in setOf("", "sub", "dub"))
        return read(owner, route, SourceMethod.SEARCH, buildJsonArray {
            add(query); add(page); add(buildJsonObject { put("category", category) })
        }, decode = ::decodeSourceMediaPage)
    }

    suspend fun popular(owner: String, route: String, page: Int, category: String = "sub"): SourceMediaPage {
        require(page in 1..10_000 && category in setOf("sub", "dub"))
        return read(owner, route, SourceMethod.POPULAR, buildJsonArray { add(buildJsonObject { put("page", page); put("category", category); put("dateRange", 7) }) }, decode = ::decodeSourceMediaPage)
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
        return read(owner, route, SourceMethod.PAGES, buildJsonArray { add(unit.locator) }, unit.media, unit.profileId, unit.configurationSha256, background = background) { origin, value ->
            origin.requireOwned(unit.media); decodeSourcePages(value).map { SourcePageImage(it.url, it.headers, origin.resourceAuthority) }
        }
    }

    suspend fun streams(owner: String, route: String, unit: SourceMediaUnit, category: String = "sub"): SourceVideoResult {
        require(unit.media.kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) && unit.unavailable == null && category in setOf("sub", "dub"))
        return read(owner, route, SourceMethod.STREAMS, buildJsonArray { add(unit.locator); add(buildJsonObject { put("category", category) }) },
            unit.media, unit.profileId, unit.configurationSha256) { origin, value ->
            origin.requireOwned(unit.media)
            SourceVideoResult(decodeSourceVideoSources(value), requireNotNull(origin.resourceAuthority))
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
