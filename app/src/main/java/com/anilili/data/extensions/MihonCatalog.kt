/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 * Adapted from the pinned predecessor's Comics bridge; see PREDECESSOR.json.
 */
package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** Called only in the approved SDK scope. Native source objects never escape into catalogue DTOs. */
internal suspend fun mihonCall(api: Source, source: NativeSourceDescription, method: SourceMethod, arguments: JsonArray): JsonElement {
    val selector = requireNotNull(source.selector as? NativeMihonSelector)
    require(api.id.toString() == selector.declaredId && api.lang == selector.language && api.name == selector.name)
    fun options() = arguments.getOrNull(0)?.extensionObject() ?: JsonObject(emptyMap())
    return when (method) {
        SourceMethod.INFO -> buildJsonObject {
            put("name", source.name); put("id", source.sourceId); put("lang", api.lang)
            put("homeSections", buildJsonArray {
                add(buildJsonObject { put("id", mihonHomeId("popular")); put("label", "Popular") })
                if (api.supportsLatest) add(buildJsonObject { put("id", mihonHomeId("latest")); put("label", "Latest") })
            })
        }
        SourceMethod.SEARCH -> {
            val query = (arguments[0] as? JsonPrimitive)?.also {
                require(it.isString && it.content.length <= 512 && Charsets.UTF_8.newEncoder().canEncode(it.content))
            }?.content ?: error("Invalid Comics query")
            val page = arguments[1].extensionInteger(1, 10_000).toInt()
            // Source implementations expect their actual defaults, including Sort/Select filters.
            mihonFilteredSearch(api, source, query, page, api.getFilterList())
        }
        SourceMethod.POPULAR, SourceMethod.HOME, SourceMethod.HOME_PAGE -> {
            val opts = options()
            val page = opts["page"]?.extensionInteger(1, 10_000)?.toInt() ?: 1
            val response = when (opts.sourceText("section", 64) ?: mihonHomeId("popular")) {
                mihonHomeId("popular") -> api.getPopularManga(page)
                mihonHomeId("latest") -> { check(api.supportsLatest) { "Comics source has no latest catalogue" }; api.getLatestUpdates(page) }
                else -> error("Comics catalogue selection changed")
            }
            mihonPage(api, source, response)
        }
        SourceMethod.DETAIL, SourceMethod.CHAPTERS -> {
            val request = MihonCatalogLocator.title(source, arguments[0].extensionString(8192))
            val updated = api.getMangaUpdate(request.manga, emptyList(), method == SourceMethod.DETAIL, true)
            currentCoroutineContext().ensureActive()
            // Details parsers commonly return a metadata-only SManga with lateinit URL/title.
            val manga = updated.manga
            manga.url = try { manga.url.takeIf(String::isNotBlank) ?: request.manga.url }
                catch (_: UninitializedPropertyAccessException) { request.manga.url }
            manga.title = try { manga.title.takeIf(String::isNotBlank) ?: request.manga.title }
                catch (_: UninitializedPropertyAccessException) { request.manga.title }
            val chapters = mihonChapters(source, updated.chapters, MihonCatalogLocator.Title(request.id, manga))
            if (method == SourceMethod.CHAPTERS) chapters else {
                JsonObject(mihonItem(api, source, manga, request.id) + ("chapters" to chapters))
            }
        }
        else -> throw SourceMethodUnavailable(method)
    }
}

private fun mihonHomeId(section: String) = extensionSha256(extensionCanonical(buildJsonArray { add("mihon-home-v1"); add(section) }))

internal suspend fun mihonFilteredSearch(api: Source, source: NativeSourceDescription, query: String, page: Int, filters: FilterList): JsonObject {
    val selector = requireNotNull(source.selector as? NativeMihonSelector)
    require(api.id.toString() == selector.declaredId && api.lang == selector.language && api.name == selector.name
        && page in 1..10_000 && query.length <= 512 && Charsets.UTF_8.newEncoder().canEncode(query))
    return mihonPage(api, source, api.getSearchManga(page, query, filters))
}

private suspend fun mihonPage(api: Source, source: NativeSourceDescription, response: MangasPage): JsonObject {
    require(response.mangas.size <= 300) { "Comics catalogue page limit" }
    return buildJsonObject {
        put("hasMore", response.hasNextPage)
        put("items", JsonArray(response.mangas.map { manga ->
            currentCoroutineContext().ensureActive(); mihonItem(api, source, manga)
        }))
    }
}

private fun mihonItem(api: Source, source: NativeSourceDescription, manga: SManga,
    identity: String = MihonModelCodec.mangaIdentity(manga)): JsonObject = buildJsonObject {
    put("id", identity); put("url", MihonCatalogLocator.title(source, manga, identity)); put("title", manga.title)
    put("type", if (MediaKind.MANGA in source.contentKinds) "manga" else "comic")
    manga.thumbnail_url?.takeIf(String::isNotBlank)?.let { cover ->
        put("cover", cover)
        (api as? HttpSource)?.headers?.let { headers -> put("coverHeaders", buildJsonObject {
            for (name in headers.names()) put(name, headers.values(name).joinToString(", "))
        }) }
    }
    manga.description?.let { put("description", it) }; manga.author?.let { put("author", it) }; manga.artist?.let { put("artist", it) }
    manga.getGenres()?.let { put("genres", JsonArray(it.map(::JsonPrimitive))) }
    when (manga.status) {
        SManga.ONGOING -> "ONGOING"
        SManga.COMPLETED, SManga.PUBLISHING_FINISHED -> "FINISHED"
        SManga.LICENSED -> "LICENSED"
        SManga.CANCELLED -> "CANCELLED"
        SManga.ON_HIATUS -> "HIATUS"
        else -> null
    }?.let { put("status", it) }
}

private suspend fun mihonChapters(source: NativeSourceDescription, chapters: List<SChapter>, parent: MihonCatalogLocator.Title): JsonArray {
    require(chapters.size <= 20_000) { "Comics chapter limit" }
    val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
    return JsonArray(chapters.map { chapter ->
        currentCoroutineContext().ensureActive()
        require(chapter.chapter_number.isFinite()) { "Invalid Comics chapter number" }
        buildJsonObject {
            put("id", MihonModelCodec.chapterIdentity(chapter)); put("url", MihonCatalogLocator.chapter(source, chapter, parent)); put("title", chapter.name)
            if (chapter.chapter_number >= 0) put("number", BigDecimal(chapter.chapter_number.toString()).stripTrailingZeros().toPlainString())
            chapter.scanlator?.let { put("scanlator", it) }
            if (chapter.date_upload > 0) put("date", date.format(Date(chapter.date_upload)))
        }
    })
}

/** Canonical identity stays separate when a detail response changes its request URL or memo. */
internal object MihonCatalogLocator {
    class Title(val id: String, val manga: SManga) { override fun toString() = "MihonTitleRequest" }
    class Chapter(val id: String, val chapter: SChapter, val parent: Title?) { override fun toString() = "MihonChapterRequest" }
    fun title(source: NativeSourceDescription, manga: SManga, id: String = MihonModelCodec.mangaIdentity(manga)): String =
        encode("mihon-title-v1", source, id, MihonModelCodec.manga(manga))
    fun title(source: NativeSourceDescription, value: String): Title {
        val row = decode("mihon-title-v1", source, value)
        return Title(row.getValue("id").extensionString(64, EXTENSION_HASH), MihonModelCodec.manga(row.getValue("model").toString()))
    }
    fun chapter(source: NativeSourceDescription, chapter: SChapter, parent: Title? = null): String =
        encode("mihon-chapter-v1", source, MihonModelCodec.chapterIdentity(chapter), MihonModelCodec.chapter(chapter),
            parent?.let { extensionJson(title(source, it.manga, it.id).toByteArray(Charsets.UTF_8), 8192) })
    fun chapter(source: NativeSourceDescription, value: String): SChapter = chapterRequest(source, value).chapter
    fun chapterRequest(source: NativeSourceDescription, value: String): Chapter {
        val row = decode("mihon-chapter-v1", source, value)
        val chapter = MihonModelCodec.chapter(row.getValue("model").toString())
        val id = row.getValue("id").extensionString(64, EXTENSION_HASH)
        require(MihonModelCodec.chapterIdentity(chapter) == id)
        return Chapter(id, chapter, row["parent"]?.let { title(source, it.toString()) })
    }
    private fun encode(kind: String, source: NativeSourceDescription, id: String, model: String, parent: JsonObject? = null): String {
        require(source.engine == "mihon" && EXTENSION_HASH.matches(id))
        return buildJsonObject {
            put("kind", kind); put("source", source.sourceId); put("id", id)
            put("model", extensionJson(model.toByteArray(Charsets.UTF_8), 8192))
            parent?.let { put("parent", it) }
        }.toString().also { require(it.length <= 8192 && it.toByteArray(Charsets.UTF_8).size <= 8192) { "Comics private locator limit" } }
    }
    private fun decode(kind: String, source: NativeSourceDescription, value: String): JsonObject {
        require(source.engine == "mihon" && value.length <= 8192)
        return extensionJson(value.toByteArray(Charsets.UTF_8), 8192).also { row ->
            if (kind == "mihon-chapter-v1" && "parent" in row) row.fields("kind", "source", "id", "model", "parent")
            else row.fields("kind", "source", "id", "model")
            require(row["kind"] == JsonPrimitive(kind) && row["source"] == JsonPrimitive(source.sourceId))
            row.getValue("id").extensionString(64, EXTENSION_HASH)
        }
    }
}
