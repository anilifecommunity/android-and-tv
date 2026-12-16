package com.anilili.playback

import android.app.Application
import com.anilili.data.extensions.SourceVideoResource
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceDashReferencesTest {
    private fun references(reserve: (Int, Long) -> Unit = { _, _ -> }) = SourceDashReferences(Any(), reserve)
    @Test fun playerGetsOnlyOpaqueIdentifiersAndTheOwnerResolvesExactPrivateTemplate() {
        val owner = references()
        val base = owner.base("https://cdn.example/path/master.mpd?auth=base-fixture")
        val path = owner.reference("video/\$RepresentationID\$/\$Number%05d\$.m4s?auth=segment-fixture", SourceVideoResource.MEDIA, setOf("video"))
        assertFalse(base.contains("cdn.example")); assertFalse(base.contains("fixture")); assertFalse(path.contains("auth")); assertFalse(path.contains(".m4s"))
        val resolved = requireNotNull(owner.resolve(base + path.replace("\$RepresentationID\$", "video").replace("\$Number%05d\$", "00007")))
        assertEquals("https://cdn.example/path/video/video/00007.m4s?auth=segment-fixture", resolved.url.toString())
        assertEquals(SourceVideoResource.MEDIA, resolved.resource)
        assertFalse(resolved.toString().contains("fixture"))
    }
    @Test fun theSameInheritedTemplateResolvesIndependentlyForEveryRegisteredMirrorBase() {
        val owner = references()
        val one = owner.base("https://one.example/series/"); val two = owner.base("https://two.example/alternative/")
        val template = owner.reference("../video/\$Time\$.m4s", SourceVideoResource.MEDIA, emptySet()).replace("\$Time\$", "42")
        assertEquals("https://one.example/video/42.m4s", owner.resolve(one + template)?.url.toString())
        assertEquals("https://two.example/video/42.m4s", owner.resolve(two + template)?.url.toString())
        assertEquals(one, owner.base("https://one.example/series/"))
    }
    @Test fun absoluteRefreshReferenceRetainsManifestRoleAndPrivateQueryWithoutExposingIt() {
        val owner = references(); val base = owner.base("https://one.example/live.mpd")
        val refresh = owner.reference("https://two.example/update.mpd?auth=private-fixture", SourceVideoResource.DASH_MANIFEST, emptySet())
        assertEquals(SourceVideoResource.DASH_MANIFEST, owner.resolve(base + refresh)?.resource)
        assertEquals("https://two.example/update.mpd?auth=private-fixture", owner.resolve(base + refresh)?.url.toString())
        assertFalse((base + refresh).contains("private"))
    }
    @Test fun identifierAndTemplateFromAnotherPlaybackOwnerCannotBeCombinedOrReplayed() {
        val one = references(); val two = references()
        val base = one.base("https://one.example/a/")
        val template = one.reference("segment.m4s", SourceVideoResource.MEDIA, emptySet())
        val otherBase = two.base("https://two.example/b/")
        assertNull(two.resolve(base + template)); assertNull(two.resolve(otherBase + template)); assertNull(one.resolve(otherBase + template))
        assertNotNull(one.resolve(base + template)); one.clear(); assertNull(one.resolve(base + template))
    }
    @Test fun unsafeTargetsAndAlteredIdentifierUrisNeverResolve() {
        val owner = references(); val base = owner.base("https://one.example/live.mpd")
        for (target in listOf("file:///private", "http://one.example/a", "https://127.0.0.1/a", "https://localhost/a", "https://user:secret@one.example/a")) {
            val path = owner.reference(target, SourceVideoResource.MEDIA, emptySet())
            assertNull(owner.resolve(base + path))
        }
        val path = owner.reference("\$Number\$.m4s", SourceVideoResource.MEDIA, emptySet()).replace("\$Number\$", "1")
        assertNull(owner.resolve((base + path).replace("https:", "http:")))
        assertNull(owner.resolve(base + path + "?auth=unregistered")); assertNull(owner.resolve(base + path + "#fragment"))
        assertNull(owner.resolve(base + path + "/extra")); assertNull(owner.resolve(base + path.replace("/x1", "/x..%2f1")))
        assertTrue(runCatching { owner.base("https://127.0.0.1/private") }.isFailure)
    }
    @Test fun sharedBudgetAdmissionFailureCannotPublishHalfAReference() {
        var admitted = 0
        val owner = references { count, _ -> require(count <= 2 - admitted); admitted += count }
        val base = owner.base("https://one.example/a/")
        val path = owner.reference("segment.m4s", SourceVideoResource.MEDIA, emptySet())
        assertNotNull(owner.resolve(base + path)); assertEquals(2, admitted)
        assertTrue(runCatching { owner.base("https://other.example/a/") }.isFailure)
        assertTrue(runCatching { owner.reference("new.m4s", SourceVideoResource.MEDIA, emptySet()) }.isFailure)
        assertEquals(path, owner.reference("segment.m4s", SourceVideoResource.MEDIA, emptySet()))
        assertNotNull(owner.resolve(base + path)); assertEquals(2, admitted)
    }

    @Test fun rejectedManifestOrBatchBudgetPublishesNoPartialIdentifiers() {
        var admitted = 0
        val owner = references { count, _ -> require(count <= 2 - admitted); admitted += count }
        var leaked = ""
        assertTrue(runCatching { owner.transaction { stage ->
            leaked = stage.base("https://one.example/") + stage.reference("seg.m4s", SourceVideoResource.MEDIA, emptySet())
            error("Fixture later XML failure")
        } }.isFailure)
        assertEquals(0, admitted); assertNull(owner.resolve(leaked))
        val existing = owner.base("https://existing.example/")
        assertTrue(runCatching { owner.transaction { stage ->
            leaked = stage.base("https://new.example/") + stage.reference("seg.m4s", SourceVideoResource.MEDIA, emptySet())
            leaked
        } }.isFailure)
        assertEquals(1, admitted); assertNull(owner.resolve(leaked)); assertNotNull(owner.resolve(existing))
        val ready = owner.transaction { stage -> stage.base("https://existing.example/") + stage.reference("seg.m4s", SourceVideoResource.MEDIA, emptySet()) }
        assertEquals(2, admitted); assertNotNull(owner.resolve(ready))
    }

    @Test fun unicodeAndDotRepresentationIdsCannotNormalizeOrEscapeIdentifierPaths() {
        val owner = references(); val base = owner.base("https://one.example/root/")
        val pattern = owner.reference("r-\$RepresentationID\$/segment.m4s", SourceVideoResource.MEDIA, setOf("..", "日本語"))
        for (id in listOf("..", "日本語")) {
            val result = owner.resolve(base + pattern.replace("\$RepresentationID\$", id))
            assertEquals("r-$id", result?.url?.pathSegments?.get(1))
        }
    }
}
