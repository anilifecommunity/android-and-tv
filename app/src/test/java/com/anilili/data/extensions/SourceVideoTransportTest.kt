package com.anilili.data.extensions

import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SourceVideoTransportTest {
    private lateinit var server: MockWebServer
    private val owned = mutableListOf<SourceVideoTransport>()
    @Before fun start() { server = MockWebServer().apply { start() } }
    @After fun stop() { owned.forEach { it.close() }; server.shutdown() }
    private fun source(container: SourceVideoContainer = SourceVideoContainer.MP4) = SourceVideoSource(
        "https://first.example/start", null, null, container,
        Headers.Builder().add("Cookie", "private-cookie").add("Authorization", "private-key").add("X-Secret", "private-token")
            .add("Referer", "https://first.example/private").add("User-Agent", "fixture-agent").build(),
        SourceVideoAudio.UNKNOWN, null, emptyList(), null, null)
    private fun guarded(source: SourceVideoSource = source(), verify: suspend () -> Unit = {},
        base: OkHttpClient = OkHttpClient()): SourceVideoTransport {
        val routed = base.newBuilder().addInterceptor { chain ->
            val original = chain.request()
            val local = server.url(original.url.encodedPath).newBuilder().host("127.0.0.1").build()
            chain.proceed(original.newBuilder().url(local).build()).newBuilder().request(original).build()
        }.build()
        return SourceVideoTransport(source, verify, routed).also(owned::add)
    }
    private fun request(url: String = "https://first.example/start") = Request.Builder().url(url).header("Range", "bytes=0-15").build()

    @Test fun redirectsAndForeignChildRequestsStripCredentialsWhileKeepingRange() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://second.example/next"))
        server.enqueue(MockResponse().setBody("video")); server.enqueue(MockResponse().setBody("child"))
        val transport = guarded()
        transport.newCall(request()).execute().use { assertEquals("video", it.body!!.string()) }
        val first = server.takeRequest(2, TimeUnit.SECONDS)!!; val next = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("private-cookie", first.getHeader("Cookie")); assertEquals("private-key", first.getHeader("Authorization"))
        for (name in listOf("Cookie", "Authorization", "X-Secret", "Referer")) assertNull(next.getHeader(name))
        assertEquals("bytes=0-15", next.getHeader("Range")); assertEquals("fixture-agent", next.getHeader("User-Agent"))
        transport.newCall(request("https://second.example/child").newBuilder().header("Cookie", "caller-private").build()).execute().use { it.body!!.string() }
        assertNull(server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Cookie"))
    }

    @Test fun sourceLifetimeCancelsBodiesAlreadyReturnedAndVerificationStillAwaiting() {
        server.enqueue(MockResponse().setBody("unread video"))
        val transport = guarded(); val call = transport.newCall(request())
        call.execute().use { response ->
            transport.close(); assertTrue(call.isCanceled())
            val closed = runCatching { response.body!!.string() }.exceptionOrNull()
            assertTrue(closed is IOException || closed is IllegalStateException)
        }
        val entered = CountDownLatch(1); val release = CompletableDeferred<Unit>()
        val waiting = guarded(verify = { entered.countDown(); release.await() })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> { try { waiting.newCall(request()).execute().close(); false } catch (_: IOException) { true } }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); waiting.close(); assertTrue(result.get(2, TimeUnit.SECONDS))
            assertEquals(1, server.requestCount)
        } finally { waiting.close(); release.complete(Unit); executor.shutdownNow() }
    }

    @Test fun synchronousTransfersStayBoundedAndWaitingCancellationDoesNotNeedAnOpenSlot() {
        repeat(3) { server.enqueue(MockResponse().setBody("unread")) }
        val transport = guarded(); val first = transport.newCall(request()).execute(); val second = transport.newCall(request()).execute()
        val executor = Executors.newSingleThreadExecutor()
        try {
            repeat(2) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            val third = transport.newCall(request())
            val waiting = executor.submit<Boolean> { try { third.execute().close(); false } catch (_: IOException) { true } }
            assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS)); third.cancel(); assertTrue(waiting.get(2, TimeUnit.SECONDS))
            assertEquals(2, server.requestCount)
            first.close(); transport.newCall(request()).execute().use { assertEquals("unread", it.body!!.string()) }
        } finally { first.close(); second.close(); transport.close(); executor.shutdownNow() }
    }

    @Test fun manifestsStayBoundedAfterRedirectAndUnknownLengthBodiesCannotEscapeTheCap() {
        val transport = guarded(source(SourceVideoContainer.HLS))
        server.enqueue(MockResponse().setBody("allowed"))
        transport.newCall(request()).execute().use { assertEquals("allowed", it.body!!.string()) }
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://second.example/no-extension"))
        server.enqueue(MockResponse().setBody("x".repeat(4 * 1024 * 1024 + 1)))
        try { transport.newCall(request()).execute().close(); fail("Redirect lost manifest cap") }
        catch (error: IOException) { assertEquals("Source video request failed", error.message) }
        assertEquals(3, server.requestCount)
        server.enqueue(MockResponse().setChunkedBody("x".repeat(4 * 1024 * 1024 + 1), 8192))
        try { transport.newCall(request()).execute().use { it.body!!.string() }; fail("Unknown-length manifest escaped cap") }
        catch (error: IOException) { assertEquals("Source video read failed", error.message) }
        assertEquals(4, server.requestCount)
    }

    @Test fun actualDnsGuardAndReadRetirementReturnFixedPrivateFailures() {
        val privateDns = OkHttpClient.Builder().dns { listOf(InetAddress.getByName("10.0.0.1")) }.build()
        val rejected = SourceVideoTransport(source(), {}, privateDns).also(owned::add)
        try { rejected.newCall(request()).execute().close(); fail("Private DNS connected") }
        catch (error: IOException) { assertEquals("Source video request failed", error.message); assertNull(error.cause) }
        val current = AtomicBoolean(true)
        val transport = guarded(verify = { check(current.get()) { "private-account" } })
        server.enqueue(MockResponse().setBody("private-video").setBodyDelay(700, TimeUnit.MILLISECONDS))
        transport.newCall(request()).execute().use { response ->
            current.set(false)
            try { response.body!!.string(); fail("Retired read published") }
            catch (error: IOException) { assertEquals("Source video read failed", error.message); assertNull(error.cause) }
        }
    }

    @Test fun nativeResourceRolesBoundKeysAndChildManifestsRegardlessOfTheirMimeType() {
        val transport = guarded()
        server.enqueue(MockResponse().setHeader("Content-Type", "video/mp4").setBody("k".repeat(16)))
        transport.newCall(request("https://second.example/key"), SourceVideoResource.KEY).execute().use { assertEquals(16, it.body!!.bytes().size) }
        server.enqueue(MockResponse().setHeader("Content-Type", "video/mp4").setBody("k".repeat(65)))
        try { transport.newCall(request("https://second.example/key"), SourceVideoResource.KEY).execute().close(); fail("Key became unbounded media") }
        catch (error: IOException) { assertEquals("Source video request failed", error.message) }
        server.enqueue(MockResponse().setBody("x".repeat(4 * 1024 * 1024 + 1)))
        try { transport.newCall(request("https://second.example/child"), SourceVideoResource.MANIFEST).execute().close(); fail("Child manifest cap omitted") }
        catch (error: IOException) { assertEquals("Source video request failed", error.message) }
        assertEquals(3, server.requestCount)
    }
}
