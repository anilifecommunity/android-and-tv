package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaSourceRef
import com.anilili.data.model.IdentityProvenance
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceDescriptorTest {
    private fun metadata(selectedEngine: String = "cloudstream", id: String = "fixture"): SourceDescriptor = object : SourceDescriptor {
        override val engine = selectedEngine
        override val sourceId = id
        override val identity = "$selectedEngine:$id"
        override val name = "Fixture"
        override val version = "1"
        override val versionCode = 1L
        override val capabilities = setOf("search", "detail", "episodes", "streams")
        override val contentKinds = setOf(MediaKind.ANIME)
        override val humanLanguages = listOf("en")
        override val visibility = "general"
    }
    private fun item() = buildJsonObject {
        put("id", "film"); put("url", "https://catalogue.example/film?token=private-fixture")
        put("title", "Fixture film"); put("type", "anime"); put("format", "MOVIE")
        put("anilistId", 123); put("sourceId", "spoof")
    }

    @Test fun signedJsIdentityAndFeedGrammarStayCompatible() {
        val artifact = ExtensionArtifact("https://repository.example/extensions/code.js", 1, "a".repeat(64))
        val source = ExtensionPackage("fixture", "Fixture", "1", 1, 1, 7, 22, emptySet(), setOf("search", "detail", "episodes", "streams"),
            setOf(MediaKind.ANIME), listOf("en"), "general", artifact, "MIT-0", artifact, artifact, "a".repeat(40), "b".repeat(64))
        val generic: SourceDescriptor = source
        assertEquals("quickjs:fixture", generic.identity)
        val base = "https://repository.example/extensions/"
        val id = extensionSha256("film".toByteArray())
        val expected = MediaSourceRef("quickjs", "origin-" + extensionSha256(base.toByteArray()), "fixture", id,
            IdentityProvenance("signed-extension-package"))
        assertEquals(expected.mediaKey(MediaKind.ANIME), SourceCatalogOrigin(base, generic).ref("film", MediaKind.ANIME, "MOVIE").mediaKey)
        assertTrue(runCatching { SourceCatalogOrigin("https://repository.example/repo.json", generic) }.isFailure)
    }

    @Test fun nativeMetadataReusesTypedDecoderWithoutClaimingSignatureOrTrackerIdentity() = runBlocking<Unit> {
        val origin = SourceCatalogOrigin("https://repository.example/native/repo.json", metadata(), "viewer")
        val result = decodeSourceMediaPage(origin, JsonArray(listOf(item()))).items.single()
        assertEquals("cloudstream", result.ref.sourceRef!!.engine)
        assertEquals("fixture", result.ref.sourceRef!!.providerId)
        assertEquals("extension-source-contract", result.ref.sourceRef!!.provenance.source)
        assertTrue(result.ref.aliases.isEmpty()); assertFalse(result.claimedAliases.single().verified)
        assertEquals(MediaKind.ANIME, result.ref.kind); assertEquals("MOVIE", result.ref.format)
        assertTrue(ContentSelection().matches(result.ref))
        assertFalse(ContentSelection(ContentMode.MOVIE_TV).matches(result.ref))
    }

    @Test fun sameNativeItemInAnotherRepositoryOrEngineKeepsItsOwnIdentity() {
        val first = SourceCatalogOrigin("https://repository.example/repo.json", metadata()).ref("film", MediaKind.ANIME, null)
        val other = SourceCatalogOrigin("https://other.example/repo.json", metadata()).ref("film", MediaKind.ANIME, null)
        val engine = SourceCatalogOrigin("https://repository.example/repo.json", metadata("aniyomi")).ref("film", MediaKind.ANIME, null)
        assertNotEquals(first.target, other.target); assertNotEquals(first.target, engine.target)
        assertTrue(runCatching { SourceCatalogOrigin("https://other.example/repo.json", metadata()).requireOwned(first) }.isFailure)
    }

    @Test fun privateOrAmbiguousRepositoryLocationsAreNotPortableNativeOrigins() {
        for (url in listOf("http://repository.example/repo.json", "https://localhost/repo.json", "https://user:secret@repository.example/repo.json",
            "https://repository.example/repo.json?token=secret", "https://repository.example/repo.json#fragment", "https://repository.example/a/../repo.json")) {
            assertTrue(url, runCatching { SourceCatalogOrigin(url, metadata()) }.isFailure)
        }
        assertTrue(runCatching { SourceCatalogOrigin("https://repository.example/repo.json", metadata("unknown-engine")) }.isFailure)
    }
}
