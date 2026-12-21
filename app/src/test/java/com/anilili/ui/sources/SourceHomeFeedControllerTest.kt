package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.settings.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SourceHomeFeedControllerTest {
    private val source = NativeSourceDescription("a".repeat(64), null,
        NativeMihonSelector("fixture.Entry", "fixture.Home", "Fixture", "123", "en"), 1,
        setOf(MediaKind.MANGA), listOf("en"), setOf("search"), "general", nativeVersionName = "1.0")
    private val installation = InstalledExtensionSource(source.ownerKey, "https://repository.example/repo.json", source.identity,
        source.name, "1", 1, "c".repeat(64), 1, true, null)
    private fun section(id: String = "f".repeat(64), profile: String = "viewer") =
        SourceHomeSection(id, "Popular", SourceResourceAuthority(installation, profile, "d".repeat(64), "e".repeat(64)))
    private fun item(id: String, adult: Boolean? = false, format: String? = null, profile: String = "viewer"): SourceMediaItem {
        val ref = MediaSourceRef("quickjs", "fixture", "fixture", id, IdentityProvenance("test"))
        val media = MediaRef(MediaKind.MANGA, ref.mediaKey(MediaKind.MANGA), emptyList(), format = format, sourceRef = ref)
        return SourceMediaItem(profile, "e".repeat(64), media, "https://source.example/$id", id,
            null, null, null, emptyList(), null, adult, null, null, null, null, null, emptyList())
    }
    private class Feed(
        hideAdult: Boolean = true,
        selection: ContentSelection = ContentSelection(ContentMode.COMICS),
        sections: suspend () -> List<SourceHomeSection> = { emptyList() },
        continuations: MutableList<SourceCatalogContinuation?>? = null,
        fetch: suspend (SourceHomeSection?, Int) -> SourceMediaPage,
    ) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = SourceHomeFeedController(scope, "viewer", selection, hideAdult, sections,
            { section, page, continuation -> continuations?.add(continuation); fetch(section, page) })
        val row get() = controller.state.value.rows.single()
        override fun close() { controller.close(); scope.cancel() }
    }

    @Test fun filteredDuplicateRowsDoNotChangeRawContinuationAndFailedPagesRetryItUnchanged() {
        val authority = section().authority
        val request = SourceCatalogRequest(installation.ownerKey, "home", SourceMethod.POPULAR, "", "sub", null)
        val cursor = requireNotNull(SourceCatalogContinuation.after(request, authority, 1, 0, 3, true))
        val received = mutableListOf<SourceCatalogContinuation?>()
        var fail = true
        Feed(continuations = received) { _, page ->
            if (page == 1) SourceMediaPage(listOf(item("a"), item("a"), item("hidden", adult = true)), true, cursor)
            else {
                if (fail) { fail = false; error("offline") }
                SourceMediaPage(listOf(item("b")), false)
            }
        }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            assertEquals(1, feed.row.content.items.size)
            assertSame(cursor, feed.row.content.continuation)
            feed.controller.request("popular", append = true)
            assertSame(cursor, feed.row.content.continuation)
            feed.controller.request("popular", append = true, retry = true)
            assertEquals(listOf("a", "b"), feed.row.content.items.map { it.title })
            assertFalse(feed.row.content.more); assertNull(feed.row.content.continuation)
            assertNull(received[0]); assertSame(cursor, received[1]); assertSame(cursor, received[2])
        }
    }

    @Test fun onlyVisibleDemandExecutesAndRepeatedRecompositionCannotDuplicateARequest() {
        val answer = CompletableDeferred<SourceMediaPage>()
        var discoveries = 0
        var calls = 0
        val first = section()
        Feed(sections = { discoveries++; listOf(first, section("0".repeat(64))) }) { _, _ ->
            calls++; answer.await()
        }.use { feed ->
            repeat(4) { feed.controller.request(first.id) }
            assertEquals(0, discoveries); assertEquals(0, calls)
            feed.controller.setActive(true)
            assertEquals(1, discoveries); assertEquals(0, calls)
            repeat(30) { feed.controller.request(first.id) }
            assertEquals(1, calls)
            answer.complete(SourceMediaPage(listOf(item("a")), false))
            assertEquals(1, feed.controller.state.value.rows.first().content.page)
            repeat(30) { feed.controller.request(first.id, append = true) }
            assertEquals(1, calls)
            assertEquals(0, feed.controller.state.value.rows.last().content.page)
        }
    }

    @Test fun duplicateOnlyPagesStopEvenWhenSourceClaimsMoreAndLatestMetadataStillEvictsHiddenTitles() {
        val pages = mutableListOf<Int>()
        Feed { _, page -> pages += page; SourceMediaPage(listOf(item("a", adult = page > 1)), true) }.use { feed ->
            feed.controller.setActive(true)
            feed.controller.request("popular")
            assertEquals(listOf("a"), feed.row.content.items.map { it.title })
            feed.controller.request("popular", append = true)
            assertTrue(feed.row.content.items.isEmpty())
            assertFalse(feed.row.content.more)
            feed.controller.request("popular", append = true)
            assertEquals(listOf(1, 2), pages)
        }
    }

    @Test fun rawFilteredPagesAdvanceUntilAVisibleTitleArrives() {
        Feed(selection = ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHWA)) { _, page ->
            SourceMediaPage(listOf(item("$page", format = if (page == 2) "MANHWA" else null)), page < 2)
        }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            assertTrue(feed.row.content.items.isEmpty()); assertTrue(feed.row.content.more)
            feed.controller.request("popular", append = true)
            assertEquals(listOf("2"), feed.row.content.items.map { it.title })
            assertEquals(2, feed.row.content.page); assertFalse(feed.row.content.more)
        }
    }

    @Test fun pageFailureKeepsCardsAndCursorAndRequiresAnExplicitRetryOfTheSamePage() {
        val requests = mutableListOf<Int>()
        var fail = true
        Feed { _, page ->
            requests += page
            if (page == 2 && fail) { fail = false; error("offline") }
            SourceMediaPage(listOf(item("$page")), true)
        }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            feed.controller.request("popular", append = true)
            assertEquals(1, feed.row.content.page)
            assertEquals(listOf("1"), feed.row.content.items.map { it.title })
            assertNotNull(feed.row.failure); assertTrue(feed.row.content.more)
            repeat(5) { feed.controller.request("popular", append = true) }
            assertEquals(listOf(1, 2), requests)
            feed.controller.request("popular", append = true, retry = true)
            assertEquals(listOf(1, 2, 2), requests)
            assertEquals(listOf("1", "2"), feed.row.content.items.map { it.title }); assertNull(feed.row.failure)
        }
    }

    @Test fun retiredNonCancellableResultsCannotPublishOrClearTheNewRequest() {
        val old = CompletableDeferred<SourceMediaPage>()
        var calls = 0
        Feed { _, _ ->
            if (++calls == 1) withContext(NonCancellable) { old.await() }
            else SourceMediaPage(listOf(item("new")), false)
        }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            feed.controller.setActive(false)
            assertFalse(feed.row.loading)
            feed.controller.setActive(true); feed.controller.request("popular")
            old.complete(SourceMediaPage(listOf(item("old")), true))
            assertEquals(listOf("new"), feed.row.content.items.map { it.title })
            assertFalse(feed.row.loading); assertFalse(feed.row.content.more)
        }
    }

    @Test fun wrongProfileIsRejectedAtDiscoveryAndAtPagePublication() {
        Feed(sections = { listOf(section(profile = "other")) }) { _, _ -> error("must not execute") }.use { feed ->
            feed.controller.setActive(true)
            assertTrue(feed.controller.state.value.rows.isEmpty())
            assertNotNull(feed.controller.state.value.failure)
        }
        Feed { _, _ -> SourceMediaPage(listOf(item("foreign", profile = "other")), true) }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            assertTrue(feed.row.content.items.isEmpty()); assertEquals(0, feed.row.content.page)
            assertNotNull(feed.row.failure)
        }
    }

    @Test fun hiddenRawIdentityBudgetAlsoBoundsMemoryAndRequests() {
        Feed { _, _ -> SourceMediaPage(List(2000) { item("$it", adult = true) }, true) }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            assertTrue(feed.row.content.items.isEmpty()); assertFalse(feed.row.content.more)
            assertEquals(2000, feed.row.seen.size)
            assertTrue(feed.row.content.message!!.contains("Narrow"))
        }
    }

    @Test fun heroAndRailShareDemandAndOffscreenQueuedRowsCannotExecute() {
        val answer = CompletableDeferred<SourceMediaPage>()
        val first = section()
        val second = section("0".repeat(64))
        val calls = mutableListOf<String?>()
        Feed(sections = { listOf(first, second) }) { selected, _ ->
            calls += selected?.id
            answer.await()
        }.use { feed ->
            feed.controller.setActive(true)
            val hero = feed.controller.retainRow(first.id)
            val rail = feed.controller.retainRow(first.id)
            val offscreen = feed.controller.retainRow(second.id)
            offscreen.close(); hero.close()
            assertTrue(feed.controller.state.value.rows.first().loading)
            answer.complete(SourceMediaPage(listOf(item("a")), false))
            assertEquals(listOf(first.id), calls)
            assertEquals(0, feed.controller.state.value.rows.last().content.page)
            rail.close(); rail.close()
            assertEquals(1, feed.controller.state.value.rows.first().content.page)
        }
    }

    @Test fun inactiveRowsKeepTheirLoadedPagesWithoutRefetchingWhenShownAgain() {
        var calls = 0
        Feed { _, _ -> calls++; SourceMediaPage(listOf(item("a")), true) }.use { feed ->
            feed.controller.setActive(true); feed.controller.request("popular")
            feed.controller.setActive(false); feed.controller.setActive(true); feed.controller.request("popular")
            assertEquals(1, calls); assertEquals(listOf("a"), feed.row.content.items.map { it.title })
            feed.controller.refresh(); feed.controller.request("popular")
            assertEquals(2, calls)
        }
    }
}
