package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.settings.CompiledSourceChoice
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.model.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(InternalParsersApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuCatalogFiltersTest {
    private fun api(name: String = "FIXTURE") = KotatsuCatalogTest.Api(object : ParserMangaSource(name, "Fixture", "en", ContentType.MANGA, false) {}).also {
        it.filterCapabilities = MangaListFilterCapabilities(isMultipleTagsSupported = true, isTagsExclusionSupported = true,
            isSearchSupported = true, isSearchWithFiltersSupported = true, isYearSupported = true, isYearRangeSupported = true,
            isOriginalLocaleSupported = true, isAuthorSearchSupported = true)
        it.options = MangaListFilterOptions(availableTags = setOf(MangaTag("Action", "action", it.source), MangaTag("Romance", "romance", it.source)),
            availableStates = setOf(MangaState.ONGOING), availableContentRating = setOf(ContentRating.SAFE),
            availableContentTypes = setOf(ContentType.MANGA, ContentType.NOVEL), availableDemographics = setOf(Demographic.entries.first()),
            availableLocales = setOf(Locale.ENGLISH, Locale.JAPANESE))
    }
    private fun installed(api: KotatsuCatalogTest.Api) = CompiledInstalledSource("viewer",
        KotatsuSourceDescription(KotatsuSourceMetadata(api.source), 1796343643, "22e1c623c9"), CompiledSourceChoice(), 0)
    private suspend fun snapshot(api: KotatsuCatalogTest.Api): KotatsuCatalogFilters {
        val installed = installed(api)
        return KotatsuCatalogFilters.load(installed, api).also {
            it.bind(SourceResourceAuthority(installed.installation, "viewer", installed.authoritySha256, "c".repeat(64)), {}, {})
        }
    }

    @Test fun actualTypedSelectionReachesGetListWithOriginalTagsLanguagesAndRawOffset() = runBlocking<Unit> {
        val api = api(); val installed = installed(api); val options = snapshot(api)
        try {
            val selected = options.select(buildJsonObject {
                put("tags", buildJsonArray { add("action") }); put("exclude", buildJsonArray { add("romance") })
                put("locale", "en"); put("originalLocale", "ja"); put("states", buildJsonArray { add("ONGOING") })
                put("ratings", buildJsonArray { add("SAFE") }); put("types", buildJsonArray { add("MANGA") })
                put("demographics", buildJsonArray { add(Demographic.entries.first().name) })
                put("yearFrom", "1996"); put("yearTo", "2020"); put("author", "Original author"); put("order", "UPDATED")
            }, "query")
            kotatsuCall(api, installed.source, SourceMethod.SEARCH, buildJsonArray { add("query"); add(2); add(buildJsonObject { put("offset", 23) }) }, selected)
            val filter = api.seenFilter!!
            assertEquals(23, api.seenOffset); assertEquals(SortOrder.UPDATED, api.seenOrder)
            assertSame(api.options.availableTags.first(), filter.tags.single())
            assertEquals("romance", filter.tagsExclude.single().key)
            assertEquals(Locale.ENGLISH, filter.locale); assertEquals(Locale.JAPANESE, filter.originalLocale)
            assertEquals(setOf(MangaState.ONGOING), filter.states); assertEquals(setOf(ContentRating.SAFE), filter.contentRating)
            assertEquals(setOf(ContentType.MANGA), filter.types); assertEquals(setOf(Demographic.entries.first()), filter.demographics)
            assertEquals(1996, filter.yearFrom); assertEquals(2020, filter.yearTo); assertEquals("Original author", filter.author)
            assertTrue(options.schema.fields.single { it.key == "types" }.options.none { it.value == "NOVEL" })
        } finally { options.close() }
    }

    @Test fun unknownDuplicateConflictingAndUnsupportedOptionsCannotBecomeUnfilteredRequests() = runBlocking<Unit> {
        val api = api(); val options = snapshot(api)
        try {
            val invalid = listOf(buildJsonObject { put("tags", buildJsonArray { add("forged") }) },
                buildJsonObject { put("tags", buildJsonArray { add("action"); add("action") }) },
                buildJsonObject { put("tags", buildJsonArray { add("action") }); put("exclude", buildJsonArray { add("action") }) },
                buildJsonObject { put("year", "1996"); put("yearFrom", "2000") },
                buildJsonObject { put("yearFrom", "2020"); put("yearTo", "2000") },
                buildJsonObject { put("locale", "forged") }, buildJsonObject { put("year", "1e3") },
                buildJsonObject { put("types", buildJsonArray { add("NOVEL") }) }, buildJsonObject { put("unknown", "value") })
            invalid.forEach { assertTrue(runCatching { options.select(it, "") }.isFailure) }
            val selection = options.select(JsonObject(emptyMap()), "")
            api.filterCapabilities = api.filterCapabilities.copy(isAuthorSearchSupported = false)
            assertTrue(runCatching { options.resolve(api, selection, "") }.isFailure)
            assertNull(api.seenFilter)
        } finally { options.close() }
    }

    @Test fun singleTagAndQueryCombinationFlagsAreRespectedWithoutPretendingToSupportThem() = runBlocking<Unit> {
        val api = api()
        api.filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
        val options = snapshot(api)
        try {
            assertEquals(SourceSettingType.ENUM, options.schema.fields.single { it.key == "tags" }.type)
            assertTrue(options.schema.fields.none { it.key in setOf("exclude", "year", "yearFrom", "originalLocale", "author") })
            val selected = buildJsonObject { put("tags", "action") }
            assertTrue(runCatching { options.select(selected, "query") }.isFailure)
            val filter = options.resolve(api, options.select(selected, ""), "").second
            assertEquals("action", filter.tags.single().key)
            assertTrue(runCatching { options.select(buildJsonObject { put("tags", buildJsonArray { add("action") }) }, "") }.isFailure)
        } finally { options.close() }
    }

    @Test fun closedForeignOversizedAndChangedWindowsRejectEvenWhenLabelsAndValuesMatch() = runBlocking<Unit> {
        val api = api(); val options = snapshot(api); val other = snapshot(api)
        val selected = options.select(JsonObject(emptyMap()), "")
        try {
            assertNotEquals(selected.fingerprint, other.select(JsonObject(emptyMap()), "").fingerprint)
            val owner = installed(api).installation.ownerKey
            val request = SourceCatalogRequest(owner, "window", SourceMethod.SEARCH, "", "", null, selected.fingerprint)
            val cursor = SourceCatalogContinuation.after(request, options.resources(), 1, 0, 23, true)!!
            assertTrue(runCatching { cursor.requireRequest(SourceCatalogRequest(owner, "window", SourceMethod.SEARCH, "", "", null,
                other.select(JsonObject(emptyMap()), "").fingerprint), 2) }.isFailure)
            options.close()
            assertTrue(runCatching { options.resolve(api, selected, "") }.isFailure)
            assertTrue(runCatching { options.select(JsonObject(emptyMap()), "") }.isFailure)
        } finally { options.close(); other.close() }
        api.options = MangaListFilterOptions(availableTags = setOf(MangaTag("Foreign", "foreign", this@KotatsuCatalogFiltersTest.api("OTHER").source)))
        assertTrue(runCatching { snapshot(api) }.isFailure)
        api.options = MangaListFilterOptions(availableTags = (0..2000).map { MangaTag("Tag $it", "$it", api.source) }.toSet())
        assertTrue(runCatching { snapshot(api) }.isFailure)
    }
}
