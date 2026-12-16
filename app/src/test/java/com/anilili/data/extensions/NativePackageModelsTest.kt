package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.model.MediaKind
import com.anilili.data.settings.ContentSelection
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativePackageModelsTest {
    private val repository = "https://repository.example/repo.json"
    private fun code(version: Int? = 7, repo: String = repository) = NativePackageCode(repo, "Fixture", true,
        NativeExtensionArtifact(100, "a".repeat(64)), "fixture.Plugin", version, false)
    private fun source(code: NativePackageCode = code(), name: String = "Original", discriminator: String? = null,
        main: String = "b".repeat(64)) = NativeSourceDescription(code.packageKey, discriminator,
        NativeCloudStreamSelector("fixture.Provider", name, main), code.nativeVersion, setOf(MediaKind.ANIME), listOf("en"),
        setOf("search", "detail", "episodes", "streams"), "general")

    @Test fun parentAndChildIdentitySurviveVersionDisplayNameAndConfiguredUrlChanges() {
        val old = code(); val updated = code(8)
        val before = source(old); val after = source(updated, "Renamed", main = "c".repeat(64))
        assertEquals(old.packageKey, updated.packageKey); assertNotEquals(old.snapshotSha256, updated.snapshotSha256)
        assertEquals(before.sourceId, after.sourceId); assertEquals(before.ownerKey, after.ownerKey)
        val saved = SourceCatalogOrigin(repository, before).ref("same-title", MediaKind.ANIME, "MOVIE")
        assertEquals(saved, SourceCatalogOrigin(repository, after).ref("same-title", MediaKind.ANIME, "MOVIE"))
        assertTrue(ContentSelection().matches(saved))
        assertNotEquals(source(code(repo = "https://fork.example/repo.json")).sourceId, before.sourceId)
    }

    @Test fun multipleInstancesOfOneClassNeedExplicitStableDiscrimination() {
        val code = code(); val sub = source(code, "Sub", "sub"); val dub = source(code, "Dub", "dub")
        assertNotEquals(sub.sourceId, dub.sourceId)
        NativeProfileDiscovery("viewer", code, 0, listOf(sub, dub))
        assertTrue(runCatching { NativeProfileDiscovery("viewer", code, 0, listOf(source(code), source(code, "Other"))) }.isFailure)
        assertTrue(runCatching { NativeProfileDiscovery("viewer", code, 0, listOf(sub, source(code))) }.isFailure)
        assertTrue(runCatching { NativeProfileDiscovery("viewer", code, 0, listOf(sub, sub)) }.isFailure)
    }

    @Test fun configuredProfileBindingsChangeReceiptWithoutChangingPortableSourceIdentity() {
        val code = code(); val source = source(code)
        val first = NativeProfileDiscovery("first", code, 0, listOf(source))
        val other = NativeProfileDiscovery("second", code, 0, listOf(source))
        val changed = NativeProfileDiscovery("first", code, 1, listOf(source))
        fun receipt(value: NativeProfileDiscovery) = extensionSha256(extensionCanonical(NativePackageCodec.discovery(value)))
        assertNotEquals(receipt(first), receipt(other)); assertNotEquals(receipt(first), receipt(changed))
        assertEquals(first.sources.single().identity, other.sources.single().identity)
        assertFalse(first.toString().contains("first")); assertFalse(source.toString().contains("Original"))
    }

    @Test fun nativeCodeAndProviderMetadataRoundTripWithoutInventingVersionOne() {
        for (version in listOf(null, -1, 0, 7)) {
            val code = code(version); val original = NativeProfileDiscovery("viewer", code, 3, listOf(source(code)))
            val bytes = extensionCanonical(NativePackageCodec.discovery(original))
            val restored = NativePackageCodec.discovery(extensionJson(bytes, 256 * 1024))
            assertArrayEquals(bytes, extensionCanonical(NativePackageCodec.discovery(restored)))
            assertEquals(version, restored.code.nativeVersion); assertEquals(version?.toLong() ?: -1L, restored.sources.single().versionCode)
            assertEquals(code.snapshotSha256, restored.code.snapshotSha256)
        }
        assertEquals(4, listOf(null, -1, 0, 7).map { code(it).snapshotSha256 }.distinct().size)
    }

    @Test fun unsupportedEnginesSelectorsAndContentCapabilitiesAreNotAcceptedAsNativeAuthority() {
        val encoded = NativePackageCodec.code(code())
        assertTrue(runCatching { NativePackageCodec.code(JsonObject(encoded + ("engine" to JsonPrimitive("quickjs")))) }.isFailure)
        val source = NativePackageCodec.source(source())
        assertTrue(runCatching { NativePackageCodec.source(JsonObject(source + ("capabilities" to JsonArray(listOf(JsonPrimitive("nativeShell")))))) }.isFailure)
        assertTrue(runCatching { NativeCloudStreamSelector("invalid/class", "Fixture", "b".repeat(64)) }.isFailure)
        assertTrue(runCatching { NativeProfileDiscovery("viewer", code(8), 0, listOf(this.source())) }.isFailure)
    }

    @Test fun callerCollectionsCannotChangeCapturedDiscovery() {
        val code = code(); val kinds = mutableSetOf(MediaKind.ANIME); val languages = mutableListOf("en"); val capabilities = mutableSetOf("search")
        val source = NativeSourceDescription(code.packageKey, null, NativeCloudStreamSelector("fixture.Provider", "Fixture", "b".repeat(64)),
            7, kinds, languages, capabilities, "general")
        val items = mutableListOf(source); val discovery = NativeProfileDiscovery("viewer", code, 0, items)
        val before = extensionCanonical(NativePackageCodec.discovery(discovery))
        kinds.clear(); languages.clear(); capabilities.clear(); items.clear()
        assertArrayEquals(before, extensionCanonical(NativePackageCodec.discovery(discovery)))
    }
}
