package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.CompiledSourceChoice
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SourceInventoryTest {
    private val first = "https://first-fixture.example/extensions/"
    private val second = "https://second-fixture.example/extensions/"

    @Test fun compiledCatalogueKeepsDefaultRemovedUnavailableLanguageAndAdultStatesWithoutInventingOffers() {
        val catalogue = KotatsuBundledInventory.decode(File("src/main/assets/extensions/kotatsu-sources.json").readBytes())
        val descriptions = catalogue.sources.map { KotatsuSourceDescription(it, catalogue.version, catalogue.revision) }
        val installed = descriptions.first { !it.metadata.broken && it.visibility != "adult" && it.humanLanguages == listOf("en") }
        val removed = descriptions.first { !it.metadata.broken && it.visibility != "adult" && it.humanLanguages == listOf("ko") }
        val unavailable = descriptions.first { it.metadata.broken && it.visibility != "adult" }
        val adult = descriptions.first { !it.metadata.broken && it.visibility == "adult" }
        val entries = listOf(CompiledSourceInventory("viewer", installed, CompiledSourceChoice()),
            CompiledSourceInventory("viewer", removed, CompiledSourceChoice(false, 2)),
            CompiledSourceInventory("viewer", unavailable, CompiledSourceChoice()),
            CompiledSourceInventory("viewer", adult, CompiledSourceChoice()))
        val rows = sourceInventory(emptyList(), emptyList(), emptyMap(), true, compiled = entries).filter { it.compiled != null }
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.offers.isEmpty() && it.native == null && it.supportsContent(ContentSelection(ContentMode.COMICS)) })
        assertTrue(rows.none { it.supportsContent(ContentSelection()) || it.matches(SourceCategory.STREAMING, "", false, "") })
        assertEquals(listOf(installed.ownerKey), rows.filter { it.matches(SourceCategory.MANGA, "kotatsu", true, "en") }.map { it.key })
        val removedRow = rows.single { it.key == removed.ownerKey }
        assertNull(removedRow.installation); assertEquals(2L, removedRow.compiled!!.choice.lifecycle)
        assertTrue(removedRow.matches(SourceCategory.MANGA, "", false, "ko")); assertFalse(removedRow.matches(SourceCategory.MANGA, "", true, "ko"))
        assertNull(rows.single { it.key == unavailable.ownerKey }.installation)
        assertEquals(4, sourceInventory(emptyList(), emptyList(), emptyMap(), false, compiled = entries).count { it.compiled != null })
        val restored = CompiledSourceInventory("viewer", removed, CompiledSourceChoice(true, 3))
        assertEquals(removed.ownerKey, restored.installation!!.ownerKey)
        assertEquals(3L, restored.installation.lifecycle)
    }
    private fun source(id: String = "sample", kind: MediaKind = MediaKind.NOVEL, language: String = "en", visibility: String = "general"): ExtensionPackage {
        val artifact = ExtensionArtifact("${first}packages/${"c".repeat(64)}.js", 1, "c".repeat(64))
        return ExtensionPackage(id, "Sample source", "1.0", 1, 1, 7, 22, emptySet(), setOf("search", "detail"), setOf(kind), listOf(language),
            visibility, artifact, "MIT-0", artifact, artifact, "a".repeat(40), "b".repeat(64))
    }
    private fun repository(base: String, sources: List<ExtensionPackage>, stale: Boolean = false): CachedExtensionRepository {
        val trust = ExtensionRepositoryTrust("fixture", base, emptyMap())
        val state = ExtensionFeedState("fixture", base, 1, "d".repeat(64), 100, emptyMap(), emptySet())
        return CachedExtensionRepository(ExtensionRepositoryRecord(trust, "Fixture repository", null, true, 1, 101, "e".repeat(64), "f".repeat(64)),
            AcceptedExtensionFeed("fixture-key", "Fixture repository", 1000, sources, state), stale)
    }

    private fun native(id: String, kind: MediaKind, language: String = "en", visibility: String = "general"): NativeInstalledPackage {
        val key = cloudStreamPackageKey(first, id)
        val description = NativeSourceDescription(key, null, NativeCloudStreamSelector("fixture.$id", "Sample source", "a".repeat(64)),
            1, setOf(kind), listOf(language), setOf("search", "detail"), visibility)
        val installed = InstalledExtensionSource(description.ownerKey, first, description.identity, description.name, "1", 1,
            "b".repeat(64), 1, true, null)
        return NativeInstalledPackage(installed, description, NativeParentState(key, first, id, true, 1, null, null), "viewer", 0, "c".repeat(64))
    }

    @Test fun nativeInventoryUsesApprovedMetadataForModesLanguagesAndAdultFilteringWithoutMergingNames() {
        val anime = native("AnimeFilm", MediaKind.ANIME, "ja")
        val film = native("Film", MediaKind.MOVIE)
        val series = native("Series", MediaKind.TV)
        val adult = native("Adult", MediaKind.ANIME, visibility = "adult")
        val rows = sourceInventory(listOf(repository(first, listOf(source()))), emptyList(), emptyMap(), true,
            listOf(anime, film, series, adult)).filter { it.builtIn == null }
        assertEquals(4, rows.size) // A matching script name is not evidence of equivalence.
        val animeRow = rows.single { it.native === anime }
        assertTrue(animeRow.matches(SourceCategory.STREAMING, "first-fixture", true, "ja"))
        assertFalse(animeRow.matches(SourceCategory.MANGA, "", true, ""))
        assertTrue(animeRow.supportsContent(ContentSelection()))
        assertFalse(animeRow.supportsContent(ContentSelection(ContentMode.MOVIE_TV)))
        assertEquals(setOf(film.installation.ownerKey, series.installation.ownerKey), rows.filter {
            it.supportsContent(ContentSelection(ContentMode.MOVIE_TV))
        }.map { it.key }.toSet())
        assertEquals(listOf(series.installation.ownerKey), rows.filter {
            it.supportsContent(ContentSelection(ContentMode.MOVIE_TV, MediaKind.TV))
        }.map { it.key })
        assertTrue(rows.none { it.native === adult })
        assertEquals(listOf(adult.installation.ownerKey), sourceInventory(emptyList(), emptyList(), emptyMap(), false, listOf(adult))
            .filter { it.native != null }.map { it.key })
    }

    @Test fun installedComicsFactoriesKeepExactSourceLanguageAndPublisherChoicesInSources() {
        fun comics(repository: String, language: String): NativeInstalledPackage {
            val key = mihonPackageKey(repository, "fixture.comics")
            val source = NativeSourceDescription(key, null,
                NativeMihonSelector("fixture.Factory", "fixture.Source", "Sample source", if (language == "ko") "9007199254740994" else "9007199254740993", language),
                7, setOf(MediaKind.MANGA, MediaKind.COMIC), listOf(language), setOf("search", "detail", "chapters", "pages"), "unknown-conservative", "1.6.7")
            val installed = InstalledExtensionSource(source.ownerKey, repository, source.identity, source.name, "1.6.7", 7,
                "b".repeat(64), 1, true, null)
            return NativeInstalledPackage(installed, source, NativeParentState(key, repository, "fixture.comics", true, 1, null, null), "viewer", 0, "c".repeat(64))
        }
        val primary = comics(first, "en"); val fork = comics(second, "en"); val translated = comics(first, "ko")
        val rows = sourceInventory(emptyList(), emptyList(), emptyMap(), false, listOf(primary, fork, translated)).filter { it.native != null }
        assertEquals(3, rows.size); assertEquals(3, rows.map { it.key }.distinct().size)
        assertTrue(rows.all { it.matches(SourceCategory.MANGA, "Sample", true, "") && it.supportsContent(ContentSelection(ContentMode.COMICS)) })
        assertEquals(listOf(translated.installation.ownerKey), rows.filter { it.matches(SourceCategory.MANGA, "", true, "ko") }.map { it.key })
        assertTrue(rows.all { !it.matches(SourceCategory.STREAMING, "", true, "") && !it.supportsContent(ContentSelection()) })
        assertEquals(primary.installation, rows.single { it.key == primary.installation.ownerKey }.installation)
    }

    @Test fun modeInventoryUsesDeclaredKindsAndDoesNotGuessTitleClassificationFromLanguage() {
        val packages = listOf(source("anime", MediaKind.ANIME), source("film", MediaKind.MOVIE), source("series", MediaKind.TV),
            source("korean", MediaKind.MANGA, "ko"), source("english", MediaKind.MANGA, "en"), source("comic", MediaKind.COMIC), source("novel"))
        val rows = sourceInventory(listOf(repository(first, packages)), emptyList(), emptyMap(), true).filter { it.builtIn == null }
        fun ids(selection: ContentSelection) = rows.filter { it.supportsContent(selection) }.map { it.offers.single().source.sourceId }.toSet()
        assertEquals(setOf("film", "series"), ids(ContentSelection(ContentMode.MOVIE_TV)))
        assertEquals(setOf("series"), ids(ContentSelection(ContentMode.MOVIE_TV, MediaKind.TV)))
        assertEquals(setOf("korean", "english", "comic"), ids(ContentSelection(ContentMode.COMICS)))
        assertFalse("novel" in ids(ContentSelection(ContentMode.COMICS)))
        assertTrue(SourceInventoryItem("unknown", "Unknown").supportsContent(ContentSelection(ContentMode.COMICS)))
        assertFalse(SourceInventoryItem("built-in", "Built-in", builtIn = "fixture").supportsContent(ContentSelection(ContentMode.MOVIE_TV)))
    }

    @Test fun identicalBytesAndNamesFromDifferentRepositoriesRemainDistinctUntilReviewed() {
        val one = repository(first, listOf(source()))
        val two = repository(second, listOf(source()))
        val separate = sourceInventory(listOf(one, two), emptyList(), emptyMap(), true).filter { it.builtIn == null }
        assertEquals(2, separate.size)
        assertEquals(setOf(separate.last().key), possibleSourceDuplicates(separate).getValue(separate.first().key).map { it.key }.toSet())
        val primary = extensionSourceOfferKey(first, "quickjs:sample")
        val alternate = extensionSourceOfferKey(second, "quickjs:sample")
        val grouped = sourceInventory(listOf(one, two), emptyList(), mapOf(alternate to primary), true).filter { it.builtIn == null }
        assertEquals(1, grouped.size)
        assertEquals(primary, grouped.single().key)
        assertEquals(setOf(first, second), grouped.single().offers.map { it.repository.trust.baseUrl }.toSet())
        assertTrue(possibleSourceDuplicates(grouped).isEmpty())
    }

    @Test fun realCategoriesSearchLanguagesAndInstallationFiltersUseCachedMetadata() {
        val sources = listOf(source("anime", MediaKind.ANIME), source("film", MediaKind.MOVIE), source("series", MediaKind.TV),
            source("manga", MediaKind.MANGA, "ko"), source("comic", MediaKind.COMIC), source("novel"))
        val rows = sourceInventory(listOf(repository(first, sources, stale = true)), emptyList(), emptyMap(), true).filter { it.builtIn == null }
        assertEquals(3, rows.count { it.matches(SourceCategory.STREAMING, "", false, "") })
        assertEquals(2, rows.count { it.matches(SourceCategory.MANGA, "", false, "") })
        assertEquals(1, rows.count { it.matches(SourceCategory.NOVEL, "", false, "") })
        assertEquals("quickjs:manga", rows.single { it.matches(SourceCategory.MANGA, "fixture repository", false, "ko") }.offers.single().source.identity)
        assertTrue(rows.all { it.offers.single().stale })
        assertTrue(rows.none { it.matches(SourceCategory.NOVEL, "", true, "") })
    }

    @Test fun builtInsNeverBecomeExtensionsAndUnavailableInstalledSourcesRemainManageable() {
        val key = extensionSourceOfferKey(first, "quickjs:sample")
        val installed = InstalledExtensionSource(key, first, "quickjs:sample", "Private cached name", "1.0", 1, "b".repeat(64), 1, true, null)
        val rows = sourceInventory(emptyList(), listOf(installed), emptyMap(), hideAdult = true)
        assertTrue(rows.any { it.builtIn != null && it.installation == null && it.offers.isEmpty() })
        val unavailable = rows.single { it.key == key }
        assertFalse(unavailable.name.contains("Private cached name"))
        assertEquals(installed, unavailable.installation)
        assertTrue(unavailable.matches(SourceCategory.NOVEL, "", true, ""))
        val recovered = sourceInventory(listOf(repository(first, listOf(source()))), listOf(installed), emptyMap(), true).single { it.key == key }
        assertEquals("Private cached name", recovered.name)
        assertEquals(setOf(MediaKind.NOVEL), recovered.kinds)
    }

    @Test fun adultOffersStayHiddenAndInvalidAliasCyclesCannotGroupInventory() {
        val adult = repository(first, listOf(source(visibility = "adult")))
        assertTrue(sourceInventory(listOf(adult), emptyList(), emptyMap(), true).none { it.builtIn == null })
        assertEquals(1, sourceInventory(listOf(adult), emptyList(), emptyMap(), false).count { it.builtIn == null })
        val a = extensionSourceOfferKey(first, "quickjs:sample")
        val b = extensionSourceOfferKey(second, "quickjs:sample")
        try { sourceInventory(listOf(adult), emptyList(), mapOf(a to b, b to a), false); fail("Alias cycle grouped offers") }
        catch (_: IllegalArgumentException) { }
    }
}
