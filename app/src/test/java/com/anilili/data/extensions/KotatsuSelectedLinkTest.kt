package com.anilili.data.extensions

import android.app.Application
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.model.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuSelectedLinkTest {
    private val source = object : ParserMangaSource("FIXTURE", "Fixture", "en", ContentType.MANGA, false) {}
    private val link = "https://books.example/title/my-title?edition=original"
    private fun api() = KotatsuCatalogTest.Api(source).also { api ->
        api.details = { error("Shared links must not create a seed and ask for its details") }
    }

    @Test fun actualCanonicalLongIdAndOpaqueLocatorComeFromCatalogueRatherThanTheUrl() = runBlocking<Unit> {
        val api = api()
        val canonical = api.manga(Long.MIN_VALUE).copy(url = "opaque:original-id", publicUrl = link)
        val offsets = mutableListOf<Int>()
        api.getListOverride = { offset, order, filter ->
            offsets += offset
            assertEquals(SortOrder.RELEVANCE, order); assertEquals("my title", filter.query)
            if (offset == 0) listOf(api.manga(1), canonical, canonical) else emptyList()
        }
        val result = requireNotNull(kotatsuSelectedLink(api, link))
        assertSame(canonical, result); assertEquals(Long.MIN_VALUE, result.id)
        assertEquals("opaque:original-id", result.url); assertEquals(listOf(0, 3), offsets)
        val decoded = KotatsuModelCodec.title(source, KotatsuModelCodec.title(source, result))
        assertEquals(Long.MIN_VALUE, decoded.id); assertEquals(canonical.url, decoded.url)
    }

    @Test fun wrongDomainsPrivateAddressesAndCredentialedLinksFailBeforeCallingTheSelectedParser() = runBlocking<Unit> {
        val api = api(); var calls = 0
        api.getListOverride = { _, _, _ -> calls++; error("Invalid link must not execute catalogue") }
        for (url in listOf("https://other.example/title/my-title", "http://books.example/title", "https://127.0.0.1/title",
            "https://user:password@books.example/title", "https://books.example:8443/title", "$link#fragment")) {
            assertTrue(url, runCatching { kotatsuSelectedLink(api, url) }.isFailure)
        }
        assertEquals(0, calls)
    }

    @Test fun rootLinksUnsupportedSearchAndNonmatchingTitlesRemainManualSearch() = runBlocking<Unit> {
        val api = api(); var calls = 0
        api.getListOverride = { _, _, _ -> calls++; emptyList() }
        assertNull(kotatsuSelectedLink(api, "https://books.example/")); assertEquals(0, calls)
        api.filterCapabilities = MangaListFilterCapabilities(isSearchSupported = false)
        assertNull(kotatsuSelectedLink(api, link)); assertEquals(0, calls)
        api.filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true)
        api.getListOverride = { _, _, _ -> calls++; listOf(api.manga().copy(title = "my title")) }
        assertNull(kotatsuSelectedLink(api, link)); assertEquals(2, calls)
    }

    @Test fun matchingLabelsOrOneIdWithConflictingPrivateLocatorsCannotSelectAUniqueTitle() = runBlocking<Unit> {
        val api = api()
        val original = api.manga(9007199254740993L).copy(publicUrl = link)
        for (conflict in listOf(original.copy(id = 7), original.copy(url = "opaque:another"))) {
            api.getListOverride = { offset, _, _ -> if (offset == 0) listOf(original, conflict) else emptyList() }
            assertNull(kotatsuSelectedLink(api, link))
        }
    }

    @Test fun exactQueryAndSourceAreRequiredAndForeignResultsAreRejected() = runBlocking<Unit> {
        val api = api()
        api.getListOverride = { _, _, _ -> listOf(api.manga().copy(publicUrl = link.replace("original", "different"))) }
        assertNull(kotatsuSelectedLink(api, link))
        val foreign = object : ParserMangaSource("OTHER", "Other", "en", ContentType.MANGA, false) {}
        api.getListOverride = { _, _, _ -> listOf(api.manga().copy(publicUrl = link, source = foreign)) }
        assertTrue(runCatching { kotatsuSelectedLink(api, link) }.isFailure)
    }

    @Test fun discoveryIsBoundedAndOffsetsCountAllRawRows() = runBlocking<Unit> {
        val api = api(); val offsets = mutableListOf<Int>()
        api.getListOverride = { offset, _, _ -> offsets += offset; List(300) { api.manga(1) } }
        assertNull(kotatsuSelectedLink(api, link)); assertEquals(listOf(0, 300), offsets)
        api.getListOverride = { _, _, _ -> List(301) { api.manga(it.toLong()) } }
        assertTrue(runCatching { kotatsuSelectedLink(api, link) }.isFailure)
    }

    @Test fun cancellationDoesNotReturnLateCatalogueMatches() = runBlocking<Unit> {
        val api = api(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        api.getListOverride = { _, _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { release.await(); listOf(api.manga().copy(publicUrl = link)) }
        }
        val call = async { kotatsuSelectedLink(api, link) }
        entered.await(); call.cancel(); release.complete(Unit); call.join()
        assertTrue(call.isCancelled)
    }
}
