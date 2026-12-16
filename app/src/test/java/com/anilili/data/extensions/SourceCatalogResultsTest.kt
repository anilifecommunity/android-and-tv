package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceCatalogResultsTest {
    @Test fun sourceAdaptationsMatchTheirPinnedReceipts() {
        val receipt = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText()).jsonObject
        val ports = receipt.getValue("catalogPorts").jsonArray + receipt.getValue("compatibilityPorts").jsonArray
        assertEquals(5, ports.size)
        ports.forEach { raw ->
            val entry = raw.jsonObject
            assertTrue(entry.getValue("upstreamBlob").jsonPrimitive.content.matches(Regex("[0-9a-f]{40}")))
            assertEquals(entry.getValue("adaptedSha256").jsonPrimitive.content,
                extensionSha256(java.io.File("../" + entry.getValue("target").jsonPrimitive.content).readBytes()))
        }
    }

    private val artifact = ExtensionArtifact("https://repository.example/extensions/code.js", 1, "a".repeat(64))
    private fun source(kinds: Set<MediaKind> = setOf(MediaKind.MANGA), visibility: String = "general") = ExtensionPackage(
        "fixture", "Fixture", "1", 1, 1, 7, 22, emptySet(), setOf("search", "detail", "chapters", "pages"), kinds,
        listOf("en"), visibility, artifact, "MIT-0", artifact, artifact, "a".repeat(40), "b".repeat(64))
    private fun origin(kinds: Set<MediaKind> = setOf(MediaKind.MANGA), base: String = "https://repository.example/extensions/",
        visibility: String = "general") = SourceCatalogOrigin(base, source(kinds, visibility), "fixture-profile")
    private fun item(id: String = "book", kind: String = "manga") = buildJsonObject {
        put("id", id); put("url", "https://catalogue.example/$id?sourceToken=private-fixture"); put("title", "Fixture title"); put("type", kind)
    }

    @Test fun animeFilmAndSpecialClassificationSurvivesDecodingAndModeFiltering() = runBlocking<Unit> {
        for (format in listOf("MOVIE", "OVA", "SPECIAL")) {
            val raw = JsonObject(item(kind = "anime") + ("format" to JsonPrimitive(format)))
            for (payload in listOf(raw, JsonObject(raw.filterKeys { it != "type" }))) {
                val title = decodeSourceMediaPage(origin(setOf(MediaKind.ANIME)), JsonArray(listOf(payload))).items.single()
                assertEquals(MediaKind.ANIME, title.ref.kind)
                assertEquals(format, title.ref.format)
                assertTrue(com.anilili.data.settings.ContentSelection().matches(title.ref))
                assertFalse(com.anilili.data.settings.ContentSelection(com.anilili.data.settings.ContentMode.MOVIE_TV).matches(title.ref))
            }
        }
    }

    @Test fun originAndKindOwnIdentityWhileTrackerClaimsAndSourceIdSpoofingStayUnverified() = runBlocking<Unit> {
        val raw = JsonObject(item() + mapOf("sourceId" to JsonPrimitive("spoof"), "anilistId" to JsonPrimitive(123), "malId" to JsonPrimitive(456)))
        suspend fun decode(origin: SourceCatalogOrigin) = decodeSourceMediaPage(origin, JsonArray(listOf(raw))).items.single()
        val first = decode(origin())
        val other = decode(origin(base = "https://other.example/extensions/"))
        assertNotEquals(first.ref.target, other.ref.target)
        assertEquals("fixture", first.ref.sourceRef!!.providerId)
        assertTrue(first.ref.aliases.isEmpty())
        assertEquals(2, first.claimedAliases.size)
        assertTrue(first.claimedAliases.none { it.verified })
        assertEquals("fixture-profile", first.profileId)
        assertFalse(first.ref.toString().contains("sourceToken"))
        assertFalse(first.toString().contains("private-fixture"))
        val newer = SourceCatalogOrigin("https://repository.example/extensions/", source().copy(version = "2", versionCode = 2, entrySha256 = "c".repeat(64)))
        assertEquals(first.ref.target, decode(newer).ref.target)
        val comic = decodeSourceMediaPage(origin(setOf(MediaKind.COMIC)), JsonArray(listOf(item(kind = "comic")))).items.single()
        assertNotEquals(first.ref.target, comic.ref.target)
    }

    @Test fun sameTitleDetailsRetainAnOmittedReadingClassificationAndRespectExplicitCorrections() = runBlocking<Unit> {
        val origin = origin()
        for (type in listOf("manhwa", "webtoon")) {
            val catalog = decodeSourceMediaPage(origin, JsonArray(listOf(item(kind = type)))).items.single()
            val chapter = buildJsonObject { put("id", "chapter-1"); put("url", "https://books.example/chapter/1") }
            val detail = decodeSourceMediaDetail(origin, JsonObject(item() + ("chapters" to JsonArray(listOf(chapter)))), catalog.ref)
            assertEquals(catalog.ref, detail.item.ref)
            assertEquals(type.uppercase(), detail.item.ref.format)
            assertEquals(catalog.ref, detail.units!!.single().media)
            val corrected = decodeSourceMediaDetail(origin, JsonObject(item() + ("format" to JsonPrimitive("MANHUA"))), catalog.ref)
            assertEquals("MANHUA", corrected.item.ref.format)
            assertEquals(catalog.ref.target, corrected.item.ref.target)
            assertNull(decodeSourceMediaDetail(origin, item()).item.ref.format)
            try { decodeSourceMediaDetail(origin, item("different"), catalog.ref); fail("Classification was transferred to another title") }
            catch (_: InvalidSourceCatalogResult) { }
        }
    }

    @Test fun omittedDetailTypeUsesOnlyTheSameOwnedTitleClassification() = runBlocking<Unit> {
        val selectedOrigin = origin(MediaKind.entries.toSet())
        for ((type, format) in listOf("anime" to "MOVIE", "movie" to null, "tv" to null,
            "manga" to "MANHWA", "comic" to "WEBTOON", "novel" to null)) {
            val raw = JsonObject(item(kind = type) + listOfNotNull(format?.let { "format" to JsonPrimitive(it) }).toMap())
            val selected = decodeSourceMediaPage(selectedOrigin, JsonArray(listOf(raw))).items.single()
            val unit = buildJsonObject { put("id", "unit-1"); put("url", "https://catalogue.example/unit-1") }
            val detail = JsonObject(raw.filterKeys { it != "type" && it != "format" } + ("episodes" to JsonArray(listOf(unit))))
            val decoded = decodeSourceMediaDetail(selectedOrigin, detail, selected.ref)
            assertEquals(selected.ref, decoded.item.ref)
            assertEquals(selected.ref, decoded.units!!.single().media)
            val invalid = listOf(
                JsonObject(detail + ("id" to JsonPrimitive("other-title"))),
                JsonObject(detail + ("type" to JsonPrimitive(if (type == "anime") "movie" else "anime"))),
                JsonObject(detail + ("type" to JsonPrimitive("unsupported"))),
                JsonObject(detail + ("type" to JsonPrimitive(123))),
            )
            for (payload in invalid) {
                try { decodeSourceMediaDetail(selectedOrigin, payload, selected.ref); fail("Invalid detail inherited selected identity") }
                catch (_: InvalidSourceCatalogResult) { }
            }
            for (foreign in listOf(origin(MediaKind.entries.toSet(), base = "https://other.example/extensions/"),
                SourceCatalogOrigin(selectedOrigin.baseUrl, source(MediaKind.entries.toSet()).copy(sourceId = "other")),
                origin(setOf(if (selected.ref.kind == MediaKind.ANIME) MediaKind.MOVIE else MediaKind.ANIME)))) {
                try { decodeSourceMediaDetail(foreign, detail, selected.ref); fail("Foreign source inherited selected identity") }
                catch (_: InvalidSourceCatalogResult) { }
            }
            try { decodeSourceMediaDetail(selectedOrigin, detail); fail("Unknown multi-kind detail classification guessed") }
            catch (_: InvalidSourceCatalogResult) { }
            try { decodeSourceMediaPage(selectedOrigin, JsonArray(listOf(detail))); fail("Search classification guessed") }
            catch (_: InvalidSourceCatalogResult) { }
        }
    }

    @Test fun pagingMetadataNullValuesAndArtworkHeadersSurviveWithoutClientFilterGuessing() = runBlocking<Unit> {
        val raw = JsonObject(item(kind = "manhwa") + mapOf("status" to JsonPrimitive("unknown"), "score" to JsonPrimitive(0),
            "cover" to JsonPrimitive("https://images.example/cover.jpg"),
            "coverHeaders" to buildJsonObject { put("Authorization", "private-source-image-fixture") }))
        val page = decodeSourceMediaPage(origin(), buildJsonObject { put("items", JsonArray(listOf(raw))); put("hasMore", true) })
        assertEquals(true, page.hasMore)
        assertEquals("MANHWA", page.items.single().ref.format)
        assertEquals("unknown", page.items.single().status)
        assertEquals(0.0, page.items.single().score!!, 0.0)
        assertEquals("private-source-image-fixture", page.items.single().cover!!.headers["Authorization"])
        assertNull(decodeSourceMediaPage(origin(), JsonArray(emptyList())).hasMore)
        val unknown = decodeSourceMediaPage(origin(visibility = "unknown"), JsonArray(listOf(item()))).items.single()
        assertNull(unknown.isAdult)
        assertNull(unknown.status)
        assertNull(unknown.score)
        val adult = decodeSourceMediaPage(origin(visibility = "adult"), JsonArray(listOf(JsonObject(item() + ("isAdult" to JsonPrimitive(false))))))
        assertEquals(true, adult.items.single().isAdult)
    }

    @Test fun movieAndTvClaimsRetainTheirNamespacesWithoutBecomingVerifiedTrackerIdentities() = runBlocking<Unit> {
        val origin = origin(setOf(MediaKind.MOVIE, MediaKind.TV))
        val claims = mapOf("tmdbId" to JsonPrimitive(123), "imdbId" to JsonPrimitive("tt1234567"))
        val movie = decodeSourceMediaPage(origin, JsonArray(listOf(JsonObject(item(kind = "movie") + claims)))).items.single()
        val tv = decodeSourceMediaPage(origin, JsonArray(listOf(JsonObject(item(kind = "tv") + claims)))).items.single()
        assertNotEquals(movie.ref.target, tv.ref.target)
        assertEquals(setOf("tmdb:movie", "imdb"), movie.claimedAliases.map { it.namespace }.toSet())
        assertEquals(setOf("tmdb:tv", "imdb"), tv.claimedAliases.map { it.namespace }.toSet())
        assertTrue((movie.claimedAliases + tv.claimedAliases).none { it.verified })
        assertNull(movie.ref.anilistAnimeIdOrNull())
        assertTrue(movie.ref.aliases.isEmpty() && tv.ref.aliases.isEmpty())
    }

    @Test fun chapterOrderFractionsSpecialsAndRawScanlatorIdentityArePreserved() = runBlocking<Unit> {
        val origin = origin()
        val media = decodeSourceMediaPage(origin, JsonArray(listOf(item()))).items.single()
        fun unit(group: String, number: String) = buildJsonObject {
            put("id", "unit"); put("title", "Extra"); put("url", "https://chapters.example/one"); put("number", number)
            put("scanlator", group); put("season", 2)
        }
        val units = decodeSourceMediaUnits(origin, media.ref, JsonArray(listOf(unit("G\u200broup", "1.50"), unit("Group", "1.50"), unit("Other", "0"), unit("Other", "0"))))
        assertEquals(listOf("1.50", "1.50", "0"), units.map { it.ordinal })
        assertEquals(listOf("Group", "Group", "Other"), units.map { it.scanlatorLabel })
        assertEquals(3, units.map { it.ref }.distinct().size)
        assertTrue(units.all { it.season == 2L && it.ref.media == media.ref.target })
        val fragmentUnits = decodeSourceMediaUnits(origin, media.ref, JsonArray(listOf(
            JsonObject(unit("Group", "1") + ("url" to JsonPrimitive("https://chapters.example/book#0"))),
            JsonObject(unit("Group", "1") + ("url" to JsonPrimitive("https://chapters.example/book#1"))))))
        assertNotEquals(fragmentUnits[0].ref, fragmentUnits[1].ref)
        assertNull(decodeSourceMediaDetail(origin, item()).units)
        assertTrue(decodeSourceMediaDetail(origin, JsonObject(item() + ("chapters" to JsonArray(emptyList())))).units!!.isEmpty())
    }

    @Test fun invalidOrAmbiguousPayloadsAreBoundedAndRedacted() = runBlocking<Unit> {
        val longTitle = JsonObject(item() + ("title" to JsonPrimitive("x".repeat(1025))))
        val unsafeCover = JsonObject(item() + ("cover" to JsonPrimitive("https://127.0.0.1/private-fixture")))
        for (raw in listOf(JsonNull, JsonArray(List(301) { item() }), JsonArray(listOf(longTitle)), JsonArray(listOf(unsafeCover)))) {
            try { decodeSourceMediaPage(origin(), raw); fail("Invalid catalogue payload accepted") }
            catch (failure: InvalidSourceCatalogResult) {
                generateSequence<Throwable>(failure) { it.cause }.forEach { assertFalse(it.toString().contains("private-fixture")) }
            }
        }
        val ambiguous = JsonObject(item().filterKeys { it != "type" })
        try { decodeSourceMediaPage(origin(setOf(MediaKind.MANGA, MediaKind.NOVEL)), JsonArray(listOf(ambiguous))); fail("Ambiguous kind guessed") }
        catch (_: InvalidSourceCatalogResult) { }
        val media = decodeSourceMediaPage(origin(), JsonArray(listOf(item()))).items.single()
        try { decodeSourceMediaDetail(origin(), item("different"), media.ref); fail("Detail silently changed media identity") }
        catch (_: InvalidSourceCatalogResult) { }
    }

    @Test fun explicitVideoUnitIdentitySurvivesRotatingLocatorsWithoutCrossingSeasonsOrEditions() = runBlocking<Unit> {
        for (kind in listOf("anime", "movie", "tv")) {
            val origin = origin(setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV))
            val media = decodeSourceMediaPage(origin, JsonArray(listOf(item(kind = kind)))).items.single()
            fun row(token: String, season: Int = 1, number: String = "1.5", group: String = "Original") = buildJsonObject {
                put("id", "episode-1"); put("url", "https://video.example/episode?token=$token")
                put("season", season); put("number", number); put("scanlator", group)
            }
            suspend fun single(row: JsonObject) = decodeSourceMediaUnits(origin, media.ref, JsonArray(listOf(row))).single()
            val first = single(row("first-private"))
            val rotated = single(row("rotated-private"))
            assertEquals(first.ref, rotated.ref); assertNotEquals(first.locator, rotated.locator)
            assertNotEquals(first.ref, single(row("first-private", season = 2)).ref)
            assertNotEquals(first.ref, single(row("first-private", number = "1.6")).ref)
            assertNotEquals(first.ref, single(row("first-private", group = "Other")).ref)
            assertFalse(first.unitId.contains("private"))
            val noIdA = single(JsonObject(row("first-private").filterKeys { it != "id" }))
            val noIdB = single(JsonObject(row("rotated-private").filterKeys { it != "id" }))
            assertNotEquals(noIdA.ref, noIdB.ref)
            assertNotEquals(noIdA.ref, single(JsonObject(row("first-private", season = 2).filterKeys { it != "id" })).ref)
        }
    }

    @Test fun ambiguousVideoIdsKeepDistinctLocatorsAndReadingIdsKeepTheirExistingStoredEncoding() = runBlocking<Unit> {
        val videoOrigin = origin(setOf(MediaKind.TV))
        val video = decodeSourceMediaPage(videoOrigin, JsonArray(listOf(item(kind = "tv")))).items.single()
        fun row(address: String) = buildJsonObject {
            put("id", "reused"); put("url", address); put("number", "1"); put("season", 1); put("scanlator", "Group")
        }
        val a = row("https://video.example/a"); val b = row("https://video.example/b")
        val first = decodeSourceMediaUnits(videoOrigin, video.ref, JsonArray(listOf(a, b, a)))
        val reversed = decodeSourceMediaUnits(videoOrigin, video.ref, JsonArray(listOf(b, a)))
        assertEquals(2, first.size); assertEquals(2, first.map { it.ref }.distinct().size)
        assertEquals(first.associate { it.locator to it.ref }, reversed.associate { it.locator to it.ref })
        val readingOrigin = origin()
        val reading = decodeSourceMediaPage(readingOrigin, JsonArray(listOf(item()))).items.single()
        val chapter = decodeSourceMediaUnits(readingOrigin, reading.ref, JsonArray(listOf(a))).single()
        val existing = "u-" + extensionSha256(extensionCanonical(JsonArray(listOf(
            JsonPrimitive("reused"), JsonPrimitive("https://video.example/a"), JsonPrimitive("Group")))))
        assertEquals(existing, chapter.unitId)
    }
}
