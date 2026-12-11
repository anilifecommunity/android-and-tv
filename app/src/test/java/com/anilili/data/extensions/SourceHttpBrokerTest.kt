package com.anilili.data.extensions

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SourceHttpBrokerTest {
    private lateinit var server: MockWebServer
    private val call = AtomicReference<Call>()
    private val brokers = mutableListOf<SourceHttpBroker>()
    @Before fun start() { server = MockWebServer().apply { start() } }
    @After fun stop() { brokers.forEach { it.close() }; server.shutdown() }

    private fun broker(transport: OkHttpClient = OkHttpClient()): SourceHttpBroker = SourceHttpBroker(
        transport.newBuilder().addInterceptor { chain ->
            call.set(chain.call())
            val original = chain.request()
            // Production HTTPS validation remains intact; the trusted fixture alone routes to the local server.
            val target = server.url(original.url.encodedPath + (original.url.encodedQuery?.let { "?$it" } ?: ""))
                .newBuilder().host("127.0.0.1").build()
            val local = original.newBuilder().url(target).build()
            chain.proceed(local).newBuilder().request(original).build()
        }.build(),
    ).also { brokers.add(it) }

    private fun payload(url: String = "https://first.example/start", block: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("url", url); put("__src", "sample"); block()
    }

    @Test fun exactMethodsBodiesAndNonUtf8TextUseSourceResponseShapes() = runBlocking {
        val broker = broker()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html; charset=ISO-8859-1")
            .setBody(Buffer().write(byteArrayOf(0xe9.toByte()))))
        val response = broker.fetch(payload { put("method", "POST"); put("body", "{\"id\":1}")
            put("headers", buildJsonObject { put("Content-Type", "application/json"); put("Referer", "https://first.example/") }) }).jsonObject
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("{\"id\":1}", request.body.readUtf8())
        assertEquals("application/json", request.getHeader("Content-Type"))
        assertEquals(JsonPrimitive(200), response["status"])
        assertEquals(JsonPrimitive("é"), response["body"])
        assertEquals(JsonPrimitive("https://first.example/start"), response["url"])
    }

    @Test fun appCookieJarsAndAuthenticatorsAreNotUsed() = runBlocking {
        val cookies = AtomicInteger()
        val auth = AtomicInteger()
        val transport = OkHttpClient.Builder().cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { error("App cookie write") }
            override fun loadForRequest(url: HttpUrl): List<Cookie> { cookies.incrementAndGet(); error("App cookie read") }
        }).authenticator { _, _ -> auth.incrementAndGet(); error("App authenticator") }.build()
        server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=test").setBody("denied"))
        assertEquals(JsonPrimitive(401), broker(transport).fetch(payload()).jsonObject["status"])
        assertNull(server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Cookie"))
        assertEquals(0, cookies.get()); assertEquals(0, auth.get())
    }

    @Test fun crossOriginRedirectsStripCredentialsAndCustomHeaders() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://second.example/final"))
        server.enqueue(MockResponse().setBody("done"))
        val result = broker().fetch(payload { put("headers", buildJsonObject {
            put("Authorization", "Bearer source-test"); put("Cookie", "source=test"); put("X-Api-Key", "source-test")
            put("Referer", "https://first.example/?private=test"); put("Accept", "application/json")
        }) }).jsonObject
        val first = server.takeRequest(2, TimeUnit.SECONDS)!!
        val second = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("Bearer source-test", first.getHeader("Authorization"))
        for (header in listOf("Authorization", "Cookie", "X-Api-Key", "Referer")) assertNull(header, second.getHeader(header))
        assertEquals("application/json", second.getHeader("Accept"))
        assertEquals(JsonPrimitive("https://second.example/final"), result["url"])
    }

    @Test fun redirectsNeverReplayPostBodiesToAnotherOrigin() = runBlocking {
        val broker = broker()
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "https://second.example/private"))
        try { broker.fetch(payload { put("method", "POST"); put("body", "source-private-body") }); fail("Cross-origin body replay") }
        catch (_: IllegalArgumentException) { }
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "/same-origin"))
        server.enqueue(MockResponse().setBody("ok"))
        broker.fetch(payload { put("method", "POST"); put("body", "same-origin-body") })
        server.takeRequest()
        assertEquals("same-origin-body", server.takeRequest().body.readUtf8())
        val final = server.takeRequest()
        assertEquals("POST", final.method)
        assertEquals("same-origin-body", final.body.readUtf8())
    }

    @Test fun redirectsAreOptionalBoundedAndValidatedBeforeConnection() = runBlocking {
        val broker = broker()
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://127.0.0.1/private").setBody("redirect"))
        assertEquals(JsonPrimitive(302), broker.fetch(payload { put("followRedirects", false) }).jsonObject["status"])
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://127.0.0.1/private"))
        try { broker.fetch(payload()); fail("Private redirect") } catch (_: IllegalArgumentException) { }
        for (index in 0..5) server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/loop"))
        try { broker.fetch(payload()); fail("Redirect loop") } catch (_: IllegalArgumentException) { }
        assertEquals(8, server.requestCount)
    }

    @Test fun bodyLimitsApplyAfterDecompressionAndWithUnknownLengths() = runBlocking {
        val broker = broker()
        val oversized = "x".repeat(4 * 1024 * 1024 + 1)
        val compressed = ByteArrayOutputStream().also { output -> GZIPOutputStream(output).use { it.write(oversized.toByteArray()) } }.toByteArray()
        for (response in listOf(MockResponse().setBody("x").setHeader("Content-Length", oversized.length),
            MockResponse().setChunkedBody(oversized, 8192),
            MockResponse().addHeader("Content-Encoding", "gzip").setBody(Buffer().write(compressed)))) {
            server.enqueue(response)
            try { broker.fetch(payload()); fail("Oversized response") } catch (failure: java.io.IOException) {
                assertEquals("Source response byte limit", failure.message)
            }
        }
    }

    @Test fun cancellationClosesTheActualCallWhileReadingBodyBytes() = runBlocking {
        val broker = broker()
        server.enqueue(MockResponse().setBody("slow body").setBodyDelay(30, TimeUnit.SECONDS))
        val running = async(Dispatchers.Default) { broker.fetch(payload()) }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
        withTimeout(3000) { running.cancelAndJoin() }
        assertTrue(call.get().isCanceled())
    }

    @Test fun unsupportedCapabilitiesAndInvalidRequestsAreRefusedWithoutNetworkWork() = runBlocking {
        val broker = broker()
        for (request in listOf(payload { put("method", "CONNECT") }, payload { put("headers", buildJsonObject { put("Host", "private") }) },
            payload { put("body", "x".repeat(512 * 1024 + 1)); put("method", "POST") }, payload("http://first.example/"))) {
            try { broker.fetch(request); fail("Unsupported request") } catch (_: IllegalArgumentException) { }
        }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(0xc3.toByte(), 0x28))))
        try { broker.fetch(payload()); fail("Malformed UTF8") } catch (_: java.nio.charset.CharacterCodingException) { }
    }

    @Test fun legacyBrowserAndResponseTypeHintsStillUsePlainHttpText() = runBlocking {
        val broker = broker()
        for (hint in listOf("text", "json", "bytes", "file")) {
            server.enqueue(MockResponse().setBody("plain text"))
            assertEquals(JsonPrimitive("plain text"), broker.fetch(payload {
                put("browser", true); put("responseType", hint); put("timeoutMs", 5000.5)
            }).jsonObject["body"])
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun imageBytesRetainPageHeadersAndStripCrossOriginCredentials() = runBlocking {
        val bytes = byteArrayOf(0xff.toByte(), 0, 0xc3.toByte(), 0x28)
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://second.example/page"))
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        val output = ByteArrayOutputStream()
        assertEquals(bytes.size.toLong(), broker().copyImage(SourcePageImage("https://first.example/page",
            Headers.Builder().add("Authorization", "page-secret").add("Cookie", "page=test").add("X-Page-Key", "test")
                .add("Accept", "image/*").build()), output))
        assertArrayEquals(bytes, output.toByteArray())
        val first = server.takeRequest(2, TimeUnit.SECONDS)!!
        val second = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("page-secret", first.getHeader("Authorization"))
        for (header in listOf("Authorization", "Cookie", "X-Page-Key")) assertNull(header, second.getHeader(header))
        assertEquals("image/*", second.getHeader("Accept"))
    }

    @Test fun imageErrorsAndUnsafeRedirectsDoNotPublishBytes() = runBlocking<Unit> {
        val broker = broker()
        val image = SourcePageImage("https://first.example/page", Headers.headersOf())
        for (response in listOf(MockResponse().setResponseCode(403).setBody("private source error"),
            MockResponse().setResponseCode(302).addHeader("Location", "https://localhost/private"))) {
            server.enqueue(response)
            val output = ByteArrayOutputStream()
            try { broker.copyImage(image, output); fail("Unsafe image accepted") }
            catch (_: java.io.IOException) { }
            catch (_: IllegalArgumentException) { }
            assertEquals(0, output.size())
        }
        for (bad in listOf(SourcePageImage("http://first.example/image", Headers.headersOf()),
            SourcePageImage(image.url, Headers.headersOf("Host", "private")))) {
            try { broker.copyImage(bad, ByteArrayOutputStream()); fail("Invalid image request") }
            catch (_: IllegalArgumentException) { }
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun imageStreamingBoundsDecodedBytesWithoutWritingTheOverflow() = runBlocking {
        val broker = broker()
        val limit = 16 * 1024 * 1024
        val oversized = "x".repeat(limit + 1)
        val compressed = ByteArrayOutputStream().also { output -> GZIPOutputStream(output).use { it.write(oversized.toByteArray()) } }.toByteArray()
        for (response in listOf(MockResponse().setBody("x").setHeader("Content-Length", limit + 1),
            MockResponse().setChunkedBody(oversized, 8192), MockResponse().setHeader("Content-Encoding", "gzip").setBody(Buffer().write(compressed)))) {
            server.enqueue(response)
            var written = 0
            val output = object : java.io.OutputStream() {
                override fun write(value: Int) { written++ }
                override fun write(buffer: ByteArray, offset: Int, length: Int) { written += length }
            }
            try { broker.copyImage(SourcePageImage("https://first.example/page", Headers.headersOf()), output); fail("Unbounded image") }
            catch (failure: java.io.IOException) { assertEquals("Source response byte limit", failure.message) }
            assertTrue(written <= limit)
        }
    }

    @Test fun imageCancellationClosesTheCallAndLeavesOutputOwnershipWithCaller() = runBlocking {
        val broker = broker()
        server.enqueue(MockResponse().setBody("slow image").setBodyDelay(30, TimeUnit.SECONDS))
        var closed = false
        val output = object : ByteArrayOutputStream() { override fun close() { closed = true; super.close() } }
        val running = async(Dispatchers.Default) { broker.copyImage(SourcePageImage("https://first.example/page", Headers.headersOf()), output) }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
        withTimeout(3000) { running.cancelAndJoin() }
        assertTrue(call.get().isCanceled())
        assertFalse(closed)
    }
}
