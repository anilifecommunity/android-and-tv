package com.anilili.playback

import android.app.Application
import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import com.anilili.data.extensions.*
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceVideoProxyTest {
    private lateinit var server: MockWebServer
    private val sessions = mutableListOf<LocalStreamProxy.SourceSession>()
    private val roles = ConcurrentHashMap<String, SourceVideoResource>()
    private val player = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(3, TimeUnit.SECONDS).build()
    @Before fun start() { LocalStreamProxy.shutdown(); server = MockWebServer().apply { start() } }
    @After fun stop() { sessions.forEach { it.close() }; LocalStreamProxy.shutdown(); player.connectionPool.evictAll(); player.dispatcher.executorService.shutdownNow(); server.shutdown() }
    private fun session(skew: Double? = null, after: Double? = null, container: SourceVideoContainer = SourceVideoContainer.HLS, verify: suspend () -> Unit = {}): LocalStreamProxy.SourceSession {
        val source = SourceVideoSource("https://video.example/master?token=private", null, null, container,
            Headers.Builder().add("Cookie", "private-cookie").build(), SourceVideoAudio.SUB, "ja", emptyList(), skew, after)
        val fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            roles[original.url.encodedPath] = requireNotNull(original.tag(SourceVideoResource::class.java))
            val local = server.url(original.url.encodedPath).newBuilder().host("127.0.0.1").build()
            chain.proceed(original.newBuilder().url(local).build()).newBuilder().request(original).build()
        }.build()
        val transport = SourceVideoTransport(source, verify, fixture)
        return LocalStreamProxy.publishSource(source.url, if (container == SourceVideoContainer.DASH) SourceVideoResource.DASH_MANIFEST else SourceVideoResource.MANIFEST, transport).also(sessions::add)
    }
    private fun get(url: String): String = player.newCall(Request.Builder().url(url).build()).execute().use {
        assertEquals(200, it.code); it.body!!.string()
    }

    @Test fun actualRelayRewritesOwnedResourcesAndPropagatesSubtitleAndKeyBounds() {
        val session = session()
        server.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-MEDIA:TYPE=SUBTITLES,URI=\"subs.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1\nvideo.m3u8"))
        val master = get(session.url)
        assertFalse(master.contains("video.example")); assertFalse(master.contains("private"))
        val links = Regex("http://127\\.0\\.0\\.1:[0-9]+/[0-9a-f]{32}").findAll(master).map { it.value }.toList()
        assertEquals(2, links.size); assertTrue(links.all { LocalStreamProxy.ownsSourceUri(session.key, it) })
        server.enqueue(MockResponse().setBody("#EXTM3U\n#EXTINF:1,\nsub.vtt"))
        val subtitlePlaylist = get(links[0]); val subtitle = Regex("http://127[^\\s]+").find(subtitlePlaylist)!!.value
        server.enqueue(MockResponse().setHeader("Content-Type", "text/vtt").setBody("WEBVTT\n\n00:00.000 --> 00:01.000\nCaption\n"))
        assertTrue(get(subtitle).contains("Caption"))
        assertEquals(SourceVideoResource.MANIFEST, roles["/master"])
        assertEquals(SourceVideoResource.SUBTITLE_MANIFEST, roles["/subs.m3u8"])
        assertEquals(SourceVideoResource.SUBTITLES, roles["/sub.vtt"])
        val key = session.registerReference("https://video.example/key", SourceVideoResource.KEY)
        server.enqueue(MockResponse().setBody("k".repeat(16))); assertEquals(16, get(key).length)
        server.enqueue(MockResponse().setBody("k".repeat(65)))
        try { get(key); fail("Oversized source key relayed") } catch (_: IOException) { }
        assertEquals(SourceVideoResource.KEY, roles["/key"]); assertEquals(5, server.requestCount)
        assertEquals("private-cookie", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Cookie"))
    }

    @Test fun sessionUrisAreOpaqueExclusiveAndRevokedOnCloseOrGlobalShutdown() {
        val first = session(); val second = session()
        assertFalse(first.url.contains("private")); assertTrue(LocalStreamProxy.ownsSourceUri(first.key, first.url))
        assertFalse(LocalStreamProxy.ownsSourceUri(second.key, first.url))
        for (bad in listOf("file:///private", "https://video.example/master", first.url + "?query=private", first.url + "#fragment"))
            assertFalse(LocalStreamProxy.ownsSourceUri(first.key, bad))
        first.close(); assertFalse(LocalStreamProxy.ownsSourceUri(first.key, first.url)); assertTrue(LocalStreamProxy.ownsSourceUri(second.key, second.url))
        player.newCall(Request.Builder().url(first.url).build()).execute().use { assertEquals(404, it.code) }
        LocalStreamProxy.shutdown(); assertFalse(LocalStreamProxy.ownsSourceUri(second.key, second.url))
        try { second.registerReference("https://video.example/new"); fail("Retired source registered") } catch (_: IllegalStateException) { }
        assertEquals(0, server.requestCount)
    }

    @Test fun malformedPlaylistsCannotEscapeAndReferencesHaveABoundedLifetimeBudget() {
        val session = session()
        server.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"file:///private/key\"\nsegment.ts"))
        try { get(session.url); fail("Private file playlist relayed") } catch (_: IOException) { }
        assertEquals(1, server.requestCount); assertEquals(1, session.references)
        val remote = "https://video.example/" + "x".repeat(8000)
        try { repeat(300) { session.registerReference("$remote/$it") }; fail("Reference memory was unbounded") }
        catch (error: IllegalStateException) { assertEquals("Source playback reference budget exceeded", error.message) }
        assertTrue(session.references < 300); session.close(); assertFalse(LocalStreamProxy.ownsSourceUri(session.key, session.url))
    }

    @Test fun activeProgressiveReadsCannotBeReapedAsIdle() {
        val limit = TimeUnit.HOURS.toMillis(6)
        assertFalse(streamProxyIsIdle(1, limit * 2)); assertFalse(streamProxyIsIdle(0, limit - 1))
        assertFalse(streamProxyIsIdle(0, -1)); assertTrue(streamProxyIsIdle(0, limit))
    }

    private class CountingSource : DataSource {
        var opens = 0
        var reads = 0
        var afterRead: () -> Unit = {}
        override fun open(dataSpec: DataSpec): Long { opens++; return 1 }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int { reads++; afterRead(); return -1 }
        override fun close() = Unit
        override fun getUri(): Uri? = null
        override fun addTransferListener(transferListener: TransferListener) = Unit
    }
    private fun blocked(action: () -> Unit) {
        try { action(); fail("Unowned source resource opened") }
        catch (error: IOException) { assertEquals("Source playback resource unavailable", error.message); assertNull(error.cause) }
    }

    @Test fun nativeDispatchRejectsForeignAndLocalUrisBeforeOpeningAnyDelegate() {
        val first = session(); val second = session(); val delegate = CountingSource()
        val guard = SourceProxyDataSource(delegate, first.key)
        for (address in listOf(second.url, first.url + "?private", "https://video.example/master", "file:///private",
            "content://private/video", "data:text/plain,private", first.url + "/../"))
            blocked { guard.open(DataSpec(Uri.parse(address))) }
        assertEquals(0, delegate.opens)
        assertEquals(1L, guard.open(DataSpec(Uri.parse(first.url))))
        assertEquals(-1, guard.read(ByteArray(1), 0, 1)); assertEquals(1, delegate.reads)
        first.close(); blocked { guard.read(ByteArray(1), 0, 1) }
        assertEquals(1, delegate.reads); guard.close()
        assertEquals(0, server.requestCount)
    }

    @Test fun exactNativeCaptionGrantsDoNotGrantDirectoriesAndExpireWithTheSession() {
        val app = RuntimeEnvironment.getApplication()
        val directory = File(app.cacheDir, "external-subtitles").apply { mkdirs() }
        val caption = File(directory, "native-caption.srt").apply { writeText("1\n00:00:00,000 --> 00:00:01,000\nHello\n") }
        val other = File(directory, "ungranted.srt").apply { writeText("private") }
        val source = session(); val address = Uri.fromFile(caption).toString()
        val delegate = DefaultDataSource.Factory(app).createDataSource()
        val guard = SourceProxyDataSource(delegate, source.key)
        try {
            blocked { guard.open(DataSpec(Uri.parse(address))) }
            LocalStreamProxy.grantSourceSubtitle(source.key, app, address)
            assertEquals(caption.length(), guard.open(DataSpec(Uri.parse(address))))
            val buffer = ByteArray(256); val count = guard.read(buffer, 0, buffer.size)
            assertTrue(String(buffer, 0, count).contains("Hello")); guard.close()
            blocked { guard.open(DataSpec(Uri.fromFile(other))) }
            val foreign = session()
            blocked { SourceProxyDataSource(CountingSource(), foreign.key).open(DataSpec(Uri.parse(address))) }
            for (bad in listOf("file:///private/caption.srt", address + "?private", source.url, "content://private/caption.srt")) {
                try { LocalStreamProxy.grantSourceSubtitle(source.key, app, bad); fail("Unsafe caption grant") }
                catch (error: IOException) { assertEquals("Source playback subtitle unavailable", error.message) }
            }
            source.close(); blocked { guard.open(DataSpec(Uri.parse(address))) }
        } finally { guard.close(); caption.delete(); other.delete() }
    }

    @Test fun accountRetirementAndRetirementDuringAReadCannotExposeDelegateBytes() {
        var current = true
        val source = session { check(current) { "private account identity" } }
        val delegate = CountingSource(); val guard = SourceProxyDataSource(delegate, source.key)
        current = false; blocked { guard.open(DataSpec(Uri.parse(source.url))) }; assertEquals(0, delegate.opens)
        current = true; guard.open(DataSpec(Uri.parse(source.url)))
        delegate.afterRead = { source.close() }
        blocked { guard.read(ByteArray(1), 0, 1) }; assertEquals(1, delegate.reads)
        guard.close()
    }

    @Test fun nativeCaptionTimingIsLazyConditionalAndSupportsMedia3OffsetsAndHeadLengths() {
        val session = session(skew = 1.5, after = 5.0)
        val caption = session.registerReference("https://video.example/caption", SourceVideoResource.SUBTITLES, adjustSubtitleTiming = true)
        val original = "1\n00:00:01,000 --> 00:00:02,000\n<i>Before</i>\n\n2\n00:00:06,000 --> 00:00:08,000\nAfter\n"
        val expected = original.replace("00:00:06,000 --> 00:00:08,000", "00:00:07,500 --> 00:00:09,500")
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/x-subrip").setBody(original))
        assertEquals(expected, get(caption))
        assertEquals("bytes=0-", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Range"))
        val app = RuntimeEnvironment.getApplication()
        val guard = SourceProxyDataSource(DefaultDataSource.Factory(app, OkHttpDataSource.Factory(LocalStreamProxy.sourceCalls(session.key))).createDataSource(), session.key)
        server.enqueue(MockResponse().setBody(original))
        try {
            assertEquals(12L, guard.open(DataSpec.Builder().setUri(caption).setPosition(10).setLength(12).build()))
            val buffer = ByteArray(12); var read = 0
            while (read < buffer.size) { val count = guard.read(buffer, read, buffer.size - read); assertTrue(count > 0); read += count }
            assertEquals(expected.substring(10, 22), String(buffer, Charsets.UTF_8))
        } finally { guard.close() }
        assertEquals("bytes=0-", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Range"))
        server.enqueue(MockResponse().setBody(original))
        player.newCall(Request.Builder().url(caption).head().build()).execute().use {
            assertEquals(200, it.code); assertEquals(expected.toByteArray().size.toString(), it.header("Content-Length")); assertEquals("", it.body!!.string())
        }
        assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
        server.enqueue(MockResponse().setBody(original))
        LocalStreamProxy.sourceCalls(session.key).newCall(Request.Builder().url(caption).head().build()).execute().use {
            assertEquals(expected.toByteArray().size.toString(), it.header("Content-Length")); assertEquals("", it.body!!.string())
        }
        assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-9/20").setBody("small"))
        try { get(caption); fail("Partial caption shifted") } catch (_: IOException) { }
        assertEquals(5, server.requestCount)
    }

    @Test fun nativeFactoryNeedsNoLoopbackDnsAndPublishesOnlyOwnedUrisAndSafeHeaders() {
        val source = session()
        val calls = LocalStreamProxy.sourceCalls(source.key)
        server.enqueue(MockResponse().setHeader("Set-Cookie", "private-cookie").setBody("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nchild.m3u8"))
        calls.newCall(Request.Builder().url(source.url).build()).execute().use { response ->
            assertEquals(source.url, response.request.url.toString()); assertNull(response.networkResponse)
            assertNull(response.header("Set-Cookie")); assertEquals(1, source.responses.size)
            val manifest = response.body!!.string()
            assertFalse(manifest.contains("video.example"))
            val child = manifest.lineSequence().last { it.isNotBlank() }
            assertTrue(LocalStreamProxy.ownsSourceUri(source.key, child))
        }
        assertTrue(source.responses.isEmpty()); assertTrue(source.nativePending.isEmpty()); assertEquals(1, server.requestCount)
        val caption = source.registerReference("https://video.example/caption", SourceVideoResource.SUBTITLES)
        server.enqueue(MockResponse().setBody("caption"))
        val unread = calls.newCall(Request.Builder().url(caption).build()).execute()
        assertEquals(1, source.responses.size)
        source.close(); assertTrue(source.responses.isEmpty())
        try { unread.body!!.string(); fail("Retired buffered caption exposed") }
        catch (error: Exception) { assertTrue(error is IOException || error is IllegalStateException); assertFalse(error.toString().contains("private")) }
        finally { unread.close() }
        val retired = LocalStreamProxy.sourceCalls(source.key)
        blocked { retired.newCall(Request.Builder().url(source.url).build()).execute().close() }
        assertEquals(2, server.requestCount)
    }

    @Test fun nativeSubtitleReferencesKeepExactPrivateHeadersAndStripThemOnCrossHostRedirect() {
        val source = session()
        val headers = Headers.Builder().add("Cookie", "subtitle-private-fixture").add("Authorization", "subtitle-auth-fixture")
            .add("Range", "bytes=999-").build()
        val caption = source.registerReference("https://subtitles.example/caption", SourceVideoResource.SUBTITLES, headers = headers)
        val other = source.registerReference("https://subtitles.example/caption", SourceVideoResource.SUBTITLES,
            headers = Headers.Builder().add("Cookie", "different-private-fixture").build())
        assertNotEquals(caption, other); assertFalse(caption.contains("private")); assertFalse(caption.contains("subtitles.example"))
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://redirect.example/caption"))
        server.enqueue(MockResponse().setBody("caption"))
        LocalStreamProxy.sourceCalls(source.key).newCall(Request.Builder().url(caption).header("Range", "bytes=1-")
            .header("Cookie", "player-injected").build()).execute().use { assertEquals("caption", it.body!!.string()) }
        val initial = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("subtitle-private-fixture", initial.getHeader("Cookie")); assertEquals("subtitle-auth-fixture", initial.getHeader("Authorization"))
        assertEquals("bytes=1-", initial.getHeader("Range"))
        val redirected = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertNull(redirected.getHeader("Cookie")); assertNull(redirected.getHeader("Authorization")); assertEquals("bytes=1-", redirected.getHeader("Range"))
        server.enqueue(MockResponse().setBody("other"))
        LocalStreamProxy.sourceCalls(source.key).newCall(Request.Builder().url(other).build()).execute().use { assertEquals("other", it.body!!.string()) }
        assertEquals("different-private-fixture", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Cookie"))
        source.close()
        blocked { LocalStreamProxy.sourceCalls(source.key).newCall(Request.Builder().url(caption).build()).execute().close() }
        assertEquals(3, server.requestCount)
    }

    @Test fun privateReferenceHeadersShareTheExistingRelayMemoryBudget() {
        val source = session()
        val large = Headers.Builder().add("X-Fixture", "x".repeat(8000)).build()
        assertTrue(runCatching { repeat(500) { source.registerReference("https://subtitles.example/$it", SourceVideoResource.SUBTITLES, headers = large) } }.isFailure)
        assertTrue(source.references < 300); assertTrue(source.characters <= 2L * 1024 * 1024)
        assertTrue(runCatching { source.registerReference("https://subtitles.example/unsafe", SourceVideoResource.SUBTITLES,
            headers = Headers.Builder().add("Host", "private.example").build()) }.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test fun cancellingANativeCallCancelsOnlyItsOwnedPendingHttpsCall() {
        val source = session()
        val calls = LocalStreamProxy.sourceCalls(source.key)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val call = calls.newCall(Request.Builder().url(source.url).build())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> { try { call.execute().close(); false } catch (_: IOException) { true } }
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)); call.cancel()
            assertTrue(result.get(5, TimeUnit.SECONDS)); assertTrue(source.nativePending.isEmpty())
            assertTrue(source.responses.isEmpty())
            server.enqueue(MockResponse().setBody("#EXTM3U\n"))
            calls.newCall(Request.Builder().url(source.url).build()).execute().use { assertTrue(it.body!!.string().contains("#EXTM3U")) }
            assertEquals(2, server.requestCount)
        } finally { call.cancel(); executor.shutdownNow() }
    }

    @Test fun actualNativeDashManifestAndTemplatedSegmentStayInsideTheOwningGuardedFactory() {
        val source = session(container = SourceVideoContainer.DASH)
        val calls = LocalStreamProxy.sourceCalls(source.key)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/dash+xml").setBody("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet><SegmentTemplate media="segments/${'$'}Number%05d${'$'}.m4s?auth=private-segment"/><Representation id="v"/></AdaptationSet></Period></MPD>"""))
        val xml = calls.newCall(Request.Builder().url(source.url).build()).execute().use { it.body!!.string() }
        assertFalse(xml.contains("video.example")); assertFalse(xml.contains("private-segment"))
        val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(java.io.ByteArrayInputStream(xml.toByteArray()))
        val base = document.getElementsByTagNameNS("*", "BaseURL").item(0).textContent
        val pattern = (document.getElementsByTagNameNS("*", "SegmentTemplate").item(0) as org.w3c.dom.Element).getAttribute("media")
        val segment = base + pattern.replace("${'$'}Number%05d${'$'}", "00007")
        assertTrue(LocalStreamProxy.ownsSourceUri(source.key, segment))
        val other = session(); assertFalse(LocalStreamProxy.ownsSourceUri(other.key, segment))
        server.enqueue(MockResponse().setBody("segment-fixture"))
        calls.newCall(Request.Builder().url(segment).header("Range", "bytes=0-15").build()).execute().use { assertEquals("segment-fixture", it.body!!.string()) }
        assertEquals(SourceVideoResource.DASH_MANIFEST, roles["/master"]); assertEquals(SourceVideoResource.MEDIA, roles["/segments/00007.m4s"])
        val manifestRequest = server.takeRequest(2, TimeUnit.SECONDS)!!; val segmentRequest = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("bytes=0-", manifestRequest.getHeader("Range")); assertEquals("bytes=0-15", segmentRequest.getHeader("Range"))
        assertEquals("private-cookie", segmentRequest.getHeader("Cookie"))
        source.close(); assertFalse(LocalStreamProxy.ownsSourceUri(source.key, segment))
        blocked { calls.newCall(Request.Builder().url(segment).build()).execute().close() }
        assertEquals(2, server.requestCount)
    }

    @Test fun rejectedDashXmlDoesNotPublishPartialSessionReferences() {
        val source = session(container = SourceVideoContainer.DASH); val before = source.references
        server.enqueue(MockResponse().setBody("""<MPD><BaseURL>https://cdn.example/</BaseURL><Period><ContentProtection/></Period></MPD>"""))
        blocked { LocalStreamProxy.sourceCalls(source.key).newCall(Request.Builder().url(source.url).build()).execute().close() }
        assertEquals(before, source.references); assertEquals(1, server.requestCount)
    }
}
