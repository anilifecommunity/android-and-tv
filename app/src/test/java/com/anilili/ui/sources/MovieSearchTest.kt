package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.settings.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class MovieSearchTest {
    private val all = ContentSelection(ContentMode.MOVIE_TV)
    private fun source(key: String, active: Boolean = true) = SourceInventoryItem(key, key, installation =
        InstalledExtensionSource(key, "https://example.org", "quickjs:$key", key, "1", 1, "a".repeat(64), 1, active, null))

    private fun item(id: String, kind: MediaKind = MediaKind.MOVIE, age: Boolean? = false,
        genre: String = "Action", score: Double? = null): SourceMediaItem {
        val ref = MediaSourceRef("quickjs", "fixture", "fixture", id, IdentityProvenance("test"))
        return SourceMediaItem("profile", "a".repeat(64), MediaRef(kind, ref.mediaKey(kind), emptyList(), sourceRef = ref),
            "https://example.org/$id", id, null, null, null, listOf(genre), null, age, score, null, null, null, null, emptyList())
    }

    @Test fun activeProfileAndExplicitChoicesAreRequiredBeforeSelectingProviders() {
        val a = source("a")
        val b = source("b")
        val inventory = SourcesState("profile", listOf(a, b, source("off"), source("removed", false),
            SourceInventoryItem("builtin:anime", "Anime", builtIn = "anime"), a), loading = false)
        val choices = ExtensionSourceChoices(setOf("off"), listOf("b"))
        assertEquals(listOf(b, a), movieSearchSources(inventory, "profile", choices, all))
        assertTrue(movieSearchSources(inventory, "new", choices, all).isEmpty())
        assertTrue(movieSearchSources(inventory, "profile", null, all).isEmpty())
        assertTrue(movieSearchSources(inventory, "profile", choices, ContentSelection()).isEmpty())
    }

    @Test fun onlyEnabledSearchablePackagesForThisKindAndProfileAreEligible() {
        fun native(id: String, kind: MediaKind, profile: String = "profile", search: Boolean = true): SourceInventoryItem {
            val base = "https://example.org/extensions/"
            val key = cloudStreamPackageKey(base, id)
            val descriptor = NativeSourceDescription(key, null, NativeCloudStreamSelector("fixture.$id", id, "a".repeat(64)),
                1, setOf(kind), listOf("en"), if (search) setOf("search", "detail") else setOf("detail"), "general")
            val installation = InstalledExtensionSource(descriptor.ownerKey, base, descriptor.identity, id, "1", 1,
                "b".repeat(64), 1, true, null)
            val pkg = NativeInstalledPackage(installation, descriptor, NativeParentState(key, base, id, true, 1, null, null),
                profile, 0, "c".repeat(64))
            return SourceInventoryItem(installation.ownerKey, id, installation = installation, native = pkg)
        }
        val tv = native("Series", MediaKind.TV)
        val film = native("Film", MediaKind.MOVIE)
        val inventory = SourcesState("profile", listOf(native("Unsupported", MediaKind.TV, search = false),
            native("Other", MediaKind.TV, profile = "other"), native("Anime", MediaKind.ANIME), film, tv), loading = false)
        val choices = ExtensionSourceChoices(emptySet(), emptyList())
        assertEquals(listOf(film, tv), movieSearchSources(inventory, "profile", choices, all))
        assertEquals(listOf(tv), movieSearchSources(inventory, "profile", choices, all.copy(streamingKind = MediaKind.TV)))
    }

    @Test fun visibleResultsKeepProviderOwnershipAndSupportGenreRatingAndTitleOrder() = runBlocking {
        val a = source("a")
        val b = source("b")
        val search = MovieSearch(this, "demo", listOf(a, b), all, true) { owner, _ ->
            SourceMediaPage(if (owner == a) listOf(item("Zoo"), item("anime", MediaKind.ANIME), item("hidden", age = null))
                else listOf(item("Zoo", score = 7.0), item("alpha", MediaKind.TV, genre = " Drama ", score = 8.0),
                    item("adult", age = true)), false)
        }
        search.start()
        yield()
        val matches = movieSearchHits(search.pages, MovieSearchOrder.SOURCE, "action")
        assertEquals(listOf("Action", "Drama"), movieSearchGenres(search.pages))
        assertEquals(listOf(a, b), matches.map { it.source })
        assertEquals("alpha", movieSearchHits(search.pages, MovieSearchOrder.TITLE, null).first().item.title)
        assertEquals(listOf(8.0, 7.0, null), movieSearchHits(search.pages, MovieSearchOrder.SCORE, null).map { it.item.score })
        assertEquals(1, movieSearchHits(search.pages, MovieSearchOrder.SOURCE, "drama").size)
    }

    @Test fun failedProviderRetriesOnlyItsOwnPageAndFilteredResultsCanContinue() = runBlocking {
        val calls = mutableListOf<Pair<String, Int>>()
        val search = MovieSearch(this, "demo", listOf(source("a"), source("b")), all.copy(streamingKind = MediaKind.TV), true) { owner, number ->
            calls.add(owner.key to number)
            if (owner.key == "b" && calls.size == 2) error("offline")
            if (number == 1) SourceMediaPage(listOf(item("movie")), true)
            else SourceMediaPage(listOf(item("series", MediaKind.TV)), false)
        }
        search.start()
        yield()
        val first = search.pages.first()
        assertTrue(first.results.more)
        assertTrue(first.results.items.isEmpty())
        assertTrue(search.pages.last().failed)
        search.more(search.pages.last())
        search.more(first)
        search.more(first)
        yield()
        assertEquals(listOf("a" to 1, "b" to 1, "b" to 1, "a" to 2), calls)
        assertEquals("series", search.pages.first().results.items.single().title)
        assertFalse(search.pages.last().failed)
    }

    @Test fun multipleProvidersShareOneBoundedResultWindow() = runBlocking {
        val search = MovieSearch(this, "demo", listOf(source("a"), source("b"), source("c"), source("d")), all, true) { _, page ->
            SourceMediaPage(List(300) { item("title-$page-$it") }, true)
        }
        search.start()
        yield()
        search.pages.forEach { search.more(it) }
        yield()
        assertEquals(2_000, search.pages.sumOf { it.results.items.size })
        assertTrue(search.pages.all { !it.results.more && it.results.message != null })
    }

    @Test fun cancellationStopsQueuedProvidersAndDiscardsLatePages() = runBlocking {
        val releases = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        val search = MovieSearch(this, "demo", listOf(source("a"), source("b"), source("c")), all, true) { owner, _ ->
            started.add(owner.key)
            withContext(NonCancellable) { releases.await() }
            SourceMediaPage(listOf(item("late")), false)
        }
        search.start()
        yield()
        search.stop()
        releases.complete(Unit)
        yield()
        assertEquals(listOf("a", "b"), started)
        assertTrue(search.pages.all { !it.loading && it.failed && it.results.items.isEmpty() })
    }
}
