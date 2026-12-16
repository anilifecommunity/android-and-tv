package com.anilili.playback

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.manifest.UrlTemplate
import com.anilili.data.extensions.SourceVideoResource
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceDashManifestTest {
    private val documentUrl = "https://manifest.example/path/master.mpd?auth=private-manifest"
    private fun refs(reserve: (Int, Long) -> Unit = { _, _ -> }) = SourceDashReferences(Any(), reserve)
    private fun wrap(inner: String) = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" mediaPresentationDuration="PT20S" minBufferTime="PT1S">$inner</MPD>"""
    @Test fun protectedManifestNeedsTypedOwnerAndPreservesInitDataWithoutXmlLicenseEndpoints() {
        val xml = wrap("""<Period><AdaptationSet mimeType="video/mp4">
            <ContentProtection xmlns:cenc="urn:mpeg:cenc:2013" schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"
                cenc:default_KID="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa" licenseUrl="https://private-license.example/token">
                <Laurl>https://private-license.example/other-token</Laurl>
            </ContentProtection><Representation id="v" bandwidth="1"><BaseURL>video.mp4</BaseURL></Representation>
            </AdaptationSet></Period>""")
        assertTrue(runCatching { rewriteSourceDashManifest(xml, documentUrl, refs()) }.isFailure)
        val rewritten = rewriteSourceDashManifest(xml, documentUrl, refs(), protected = true)
        assertFalse(rewritten.contains("private-license")); assertFalse(rewritten.contains("licenseUrl")); assertFalse(rewritten.contains("Laurl"))
        val manifest = DashManifestParser().parse(Uri.parse(documentUrl), ByteArrayInputStream(rewritten.toByteArray()))
        assertNotNull(manifest.getPeriod(0).adaptationSets.single().representations.single().format.drmInitData)
    }
    private fun parse(xml: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
    private fun elements(xml: String, name: String): List<Element> {
        val nodes = parse(xml).getElementsByTagNameNS("*", name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
    @Test fun inheritedTemplatesAndEveryMirrorSurviveTheActualBundledMedia3Parser() {
        val owner = refs()
        val original = wrap("""<BaseURL serviceLocation="one">https://one.example/root/</BaseURL><BaseURL serviceLocation="two">https://two.example/mirror/</BaseURL>
            <Period><AdaptationSet mimeType="video/mp4"><SegmentTemplate duration="5" timescale="1" media="../${'$'}RepresentationID${'$'}/${'$'}Number%05d${'$'}.m4s?auth=private-segment" initialization="init-${'$'}RepresentationID${'$'}.mp4"/>
            <Representation id="video" bandwidth="1080000" codecs="avc1.4d401f" width="1920" height="1080"><BaseURL>track/</BaseURL></Representation></AdaptationSet></Period>""")
        val rewritten = rewriteSourceDashManifest(original, documentUrl, owner)
        assertFalse(rewritten.contains("one.example")); assertFalse(rewritten.contains("two.example")); assertFalse(rewritten.contains("private-segment"))
        val manifest = DashManifestParser().parse(Uri.parse("http://127.0.0.1:12345/opaque"), ByteArrayInputStream(rewritten.toByteArray()))
        val representation = manifest.getPeriod(0).adaptationSets.single().representations.single()
        assertEquals("video", representation.format.id); assertEquals(2, representation.baseUrls.size)
        val media = elements(rewritten, "SegmentTemplate").single().getAttribute("media")
        val filled = UrlTemplate.compile(media).buildUri("video", 7, 1080000, 42)
        val targets = representation.baseUrls.map { owner.resolve(it.url + filled)?.url.toString() }.toSet()
        assertEquals(setOf("https://one.example/root/video/00007.m4s?auth=private-segment", "https://two.example/mirror/video/00007.m4s?auth=private-segment"), targets)
        assertTrue(representation.baseUrls.all { it.serviceLocation.startsWith("source-") || it.serviceLocation.contains("anilife-source.invalid") })
    }
    @Test fun segmentListInitializationIndexAndXmlBaseHaveOwnedReferences() {
        val owner = refs()
        val rewritten = rewriteSourceDashManifest(wrap("""<Period xml:base="https://cdn.example/base/"><AdaptationSet><Representation id="v" bandwidth="1">
            <BaseURL xml:base="nested/">video.mp4?auth=private</BaseURL><SegmentList><Initialization sourceURL="init.mp4"/><SegmentURL media="part.m4s" index="index.m4s"/></SegmentList>
            </Representation></AdaptationSet></Period>"""), documentUrl, owner)
        assertFalse(rewritten.contains("xml:base")); assertFalse(rewritten.contains("cdn.example")); assertFalse(rewritten.contains("auth=private"))
        val base = elements(rewritten, "Representation").single().let { node ->
            (0 until node.childNodes.length).mapNotNull { node.childNodes.item(it) as? Element }.single { it.localName == "BaseURL" }.textContent
        }
        assertEquals("https://cdn.example/base/nested/video.mp4?auth=private", owner.resolve(base)?.url.toString())
        val initialization = elements(rewritten, "Initialization").single().getAttribute("sourceURL")
        assertEquals("https://cdn.example/base/nested/init.mp4", owner.resolve(base + initialization)?.url.toString())
        val segment = elements(rewritten, "SegmentURL").single()
        assertEquals("https://cdn.example/base/nested/part.m4s", owner.resolve(base + segment.getAttribute("media"))?.url.toString())
        assertEquals("https://cdn.example/base/nested/index.m4s", owner.resolve(base + segment.getAttribute("index"))?.url.toString())
    }
    @Test fun refreshAndHttpClockRequestsAreOpaqueWithSeparateBounds() {
        val owner = refs()
        val rewritten = rewriteSourceDashManifest(wrap("""<Location>next.mpd?auth=private-refresh</Location><UTCTiming schemeIdUri="urn:mpeg:dash:utc:http-xsdate:2014" value="https://clock.example/time?auth=private-clock"/><Period/>"""), documentUrl, owner)
        val location = elements(rewritten, "Location").single().textContent
        val clock = elements(rewritten, "UTCTiming").single().getAttribute("value")
        assertEquals("https://manifest.example/path/next.mpd?auth=private-refresh", owner.resolve(location)?.url.toString())
        assertEquals(SourceVideoResource.DASH_MANIFEST, owner.resolve(location)?.resource)
        assertEquals(SourceVideoResource.CLOCK, owner.resolve(clock)?.resource); assertEquals(8192L, owner.resolve(clock)!!.resource.limit)
        assertFalse(rewritten.contains("private-refresh")); assertFalse(rewritten.contains("private-clock"))
    }
    @Test fun externalDeclarationsLinksAndProtectedManifestsCannotPublishPartialReferences() {
        var admitted = 0
        val owner = refs { count, _ -> admitted += count }
        for (xml in listOf(
            "<!DOCTYPE MPD [<!ENTITY secret SYSTEM 'file:///private'>]><MPD>&secret;</MPD>",
            wrap("""<BaseURL xmlns:xlink="http://www.w3.org/1999/xlink" xlink:href="https://private.example/">https://cdn.example/</BaseURL>"""),
            wrap("""<Period><ContentProtection schemeIdUri="urn:uuid:protected"/></Period>"""),
            wrap("""<Period xmlns:xi="http://www.w3.org/2001/XInclude"><xi:include href="file:///private"/></Period>"""))) {
            assertTrue(runCatching { rewriteSourceDashManifest(xml, documentUrl, owner) }.isFailure)
            assertEquals(0, admitted)
        }
    }
    @Test fun hostileNestingCommentFloodsAndBaseExpansionAreBoundedBeforePublication() {
        val owner = refs()
        for (xml in listOf(wrap("<X>".repeat(65) + "</X>".repeat(65)), wrap("<!--x-->".repeat(50001)),
            wrap((0..64).joinToString("") { "<BaseURL>https://cdn$it.example/</BaseURL>" }), "<MPD>" + "x".repeat(4 * 1024 * 1024) + "</MPD>"))
            assertTrue(runCatching { rewriteSourceDashManifest(xml, documentUrl, owner) }.isFailure)
    }
    @Test fun processingInstructionsAreRemovedAndNumericXmlEntitiesRemainValid() {
        val owner = refs()
        val result = rewriteSourceDashManifest("<?xml-stylesheet href='https://private.example/style'?>" + wrap("<BaseURL>https://cdn.example/path/?a=1&#x26;b=2</BaseURL><Period/>"), documentUrl, owner)
        assertFalse(result.contains("xml-stylesheet")); assertFalse(result.contains("private.example"))
        assertEquals("https://cdn.example/path/?a=1&b=2", owner.resolve(elements(result, "BaseURL").first().textContent)?.url.toString())
    }

    @Test fun dvbMirrorPriorityWeightAndServiceGroupingMatchOriginalMedia3Inheritance() {
        val original = wrap("""<BaseURL dvb:priority="3" dvb:weight="7" serviceLocation="cdn-group">https://cdn.example/root/</BaseURL>
            <Period><AdaptationSet mimeType="video/mp4"><SegmentTemplate duration="5" media="${'$'}Number${'$'}.m4s"/><Representation id="v" bandwidth="1">
            <BaseURL dvb:priority="99" dvb:weight="99">track/</BaseURL></Representation></AdaptationSet></Period>""")
            .replace("<MPD ", "<MPD profiles=\"urn:dvb:dash:profile:dvb-dash:2014\" xmlns:dvb=\"urn:dvb:dash:profile:dvb-dash:2014\" ")
        fun bases(xml: String) = DashManifestParser().parse(Uri.parse(documentUrl), ByteArrayInputStream(xml.toByteArray()))
            .getPeriod(0).adaptationSets.single().representations.single().baseUrls
        val before = bases(original).single()
        val after = bases(rewriteSourceDashManifest(original, documentUrl, refs())).single()
        assertEquals(3, before.priority); assertEquals(7, before.weight)
        assertEquals(before.priority, after.priority); assertEquals(before.weight, after.weight)
        assertEquals("source-" + com.anilili.data.extensions.extensionSha256(before.serviceLocation.toByteArray()), after.serviceLocation)
    }
}
