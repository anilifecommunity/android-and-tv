package com.anilili.data.extensions

import kotlinx.serialization.json.*
import org.koitharu.kotatsu.parsers.model.*

/**
 * Private request models only. Canonical IDs are decimal Long strings, never JS numbers or URLs.
 * Title locators retain lookup metadata; fresh getDetails supplies description and chapters.
 */
internal object KotatsuModelCodec {
    fun title(source: ParserMangaSource, manga: Manga): String {
        require(manga.source.name == source.name && manga.tags.all { it.source.name == source.name })
        require(manga.rating.isFinite())
        return encode(buildJsonObject {
            put("kind", "kotatsu-title-v1"); put("source", source.name); put("id", manga.id.toString())
            put("title", manga.title); put("url", manga.url); put("publicUrl", manga.publicUrl)
            put("rating", manga.rating); put("contentRating", manga.contentRating?.name)
            put("coverUrl", manga.coverUrl); put("largeCoverUrl", manga.largeCoverUrl); put("state", manga.state?.name)
            put("altTitles", JsonArray(manga.altTitles.map(::JsonPrimitive)))
            put("authors", JsonArray(manga.authors.map(::JsonPrimitive)))
            put("tags", buildJsonArray { manga.tags.forEach { tag -> add(buildJsonObject {
                put("title", tag.title); put("key", tag.key)
            }) } })
        }).also { title(source, it) } // enforce the same bounds before a locator leaves the adapter
    }

    fun title(source: ParserMangaSource, locator: String): Manga {
        val row = decode(source, locator, "kotatsu-title-v1")
        row.fields("kind", "source", "id", "title", "url", "publicUrl", "rating", "contentRating", "coverUrl",
            "largeCoverUrl", "state", "altTitles", "authors", "tags")
        val rating = row.getValue("rating").jsonPrimitive.also { require(!it.isString) }.floatOrNull
            ?.also { require(it.isFinite()) } ?: error("Invalid Comics rating")
        val tags = row.getValue("tags").extensionArray(64).map { raw ->
            val tag = raw.extensionObject(); tag.fields("title", "key")
            MangaTag(requireNotNull(tag.sourceText("title", 256)), requireNotNull(tag.sourceText("key", 1024)), source)
        }.toSet()
        return Manga(id = long(row, "id"), title = text(row, "title", 1024),
            altTitles = strings(row, "altTitles"),
            url = text(row, "url", 4096), publicUrl = text(row, "publicUrl", 4096), rating = rating,
            contentRating = row.sourceText("contentRating", 32)?.let(ContentRating::valueOf),
            coverUrl = row.sourceText("coverUrl", 4096), largeCoverUrl = row.sourceText("largeCoverUrl", 4096),
            state = row.sourceText("state", 32)?.let(MangaState::valueOf), tags = tags,
            authors = strings(row, "authors"), source = source)
    }

    fun chapter(source: ParserMangaSource, chapter: MangaChapter): String {
        require(chapter.source.name == source.name && chapter.number.isFinite())
        return encode(buildJsonObject {
            put("kind", "kotatsu-chapter-v1"); put("source", source.name); put("id", chapter.id.toString())
            put("title", chapter.title); put("number", chapter.number); put("volume", chapter.volume)
            put("url", chapter.url); put("scanlator", chapter.scanlator); put("branch", chapter.branch)
            put("uploadDate", chapter.uploadDate.toString())
        }).also { chapter(source, it) }
    }

    fun chapter(source: ParserMangaSource, locator: String): MangaChapter {
        val row = decode(source, locator, "kotatsu-chapter-v1")
        row.fields("kind", "source", "id", "title", "number", "volume", "url", "scanlator", "branch", "uploadDate")
        val number = row.getValue("number").jsonPrimitive.also { require(!it.isString) }.floatOrNull
            ?.also { require(it.isFinite()) } ?: error("Invalid Comics chapter number")
        val volume = row.getValue("volume").jsonPrimitive.also { require(!it.isString) }.intOrNull
            ?: error("Invalid Comics volume")
        return MangaChapter(long(row, "id"), row.sourceText("title", 1024), number, volume,
            text(row, "url", 4096), row.sourceText("scanlator", 1024), long(row, "uploadDate"),
            row.sourceText("branch", 1024), source)
    }

    fun pageKey(source: ParserMangaSource, chapter: MangaChapter, page: MangaPage): String {
        require(chapter.source.name == source.name && page.source.name == source.name)
        val namespace = KotatsuSourceMetadata(source).sourceId
        return "kotatsu-page:$namespace:${chapter.id}:${page.id}"
    }

    private fun long(row: JsonObject, key: String): Long {
        val raw = row.getValue(key).extensionString(20)
        val value = requireNotNull(raw.toLongOrNull()) { "Invalid Comics identifier" }
        require(value.toString() == raw) { "Noncanonical Comics identifier" }
        return value
    }

    private fun strings(row: JsonObject, key: String) = row.getValue(key).extensionArray(64).map { value ->
        requireNotNull(buildJsonObject { put("value", value) }.sourceText("value", 1024))
    }.toSet()

    private fun text(row: JsonObject, key: String, max: Int) = row.getValue(key).extensionString(max).also {
        require(it.isNotBlank() && it.none { c -> c < ' ' || c == '\u007f' })
    }

    private fun encode(value: JsonObject) = value.toString().also {
        require(it.toByteArray(Charsets.UTF_8).size <= 8192) { "Comics private locator limit" }
    }

    private fun decode(source: ParserMangaSource, locator: String, kind: String): JsonObject =
        extensionJson(locator.toByteArray(Charsets.UTF_8), 8192).also {
            require(it.getValue("kind").extensionString(32) == kind && it.getValue("source").extensionString(512) == source.name) {
                "Comics request belongs to another source"
            }
        }
}
