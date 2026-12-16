package com.anilili.data.extensions

import android.app.Application
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExtensionFeedClientTest {
    private lateinit var server: MockWebServer
    private lateinit var trust: ExtensionRepositoryTrust
    private lateinit var envelope: String
    private var now = 0L

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        val fixture = javaClass.classLoader!!.getResourceAsStream("extension-contract/feed-policy-v1.json")!!
            .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        trust = ExtensionRepositoryTrust("anilife-official", fixture.getValue("baseUrl").jsonPrimitive.content,
            fixture.getValue("trustedKeys").jsonObject.mapValues { it.value.jsonPrimitive.content })
        val vector = fixture.getValue("vectors").jsonArray.first().jsonObject
        now = vector.getValue("now").jsonPrimitive.long
        envelope = vector.getValue("envelope").toString()
    }
    @After fun tearDown() { server.shutdown() }

    private fun client(transport: OkHttpClient = OkHttpClient()): ExtensionFeedClient = ExtensionFeedClient(
        transport.newBuilder().addInterceptor { chain ->
            val original = chain.request()
            // Preserve production HTTPS inputs; only the trusted test transport routes to localhost.
            val local = original.newBuilder().url(server.url(original.url.encodedPath)).build()
            chain.proceed(local).newBuilder().request(original).build()
        }.build(),
    )

    @Test fun `verified candidate returns exact cache bytes and never mutates prior acceptance state`() = runBlocking {
        val client = client()
        server.enqueue(MockResponse().setBody(envelope))
        val first = client.fetchFeed(trust, now)
        assertArrayEquals(envelope.toByteArray(), first.envelope)
        assertEquals("no-cache", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Cache-Control"))
        val persisted = ExtensionFeedVerifier.stateBytes(first.feed.state, trust)
        server.enqueue(MockResponse().setBody(envelope))
        assertEquals(first.feed.state, client.fetchFeed(trust, now, first.feed.state).feed.state)
        server.enqueue(MockResponse().setBody("{\"invalid\":true}"))
        try { client.fetchFeed(trust, now, first.feed.state); fail("Malformed feed accepted") } catch (expected: IllegalArgumentException) { }
        assertArrayEquals(persisted, ExtensionFeedVerifier.stateBytes(first.feed.state, trust))
    }

    @Test fun `redirects and HTTP failures do not invoke an account authenticator`() = runBlocking {
        val authenticated = AtomicInteger()
        val transport = OkHttpClient.Builder().authenticator(Authenticator { _, response ->
            authenticated.incrementAndGet()
            response.request.newBuilder().header("Authorization", "test-only-account").build()
        }).build()
        val client = client(transport)
        for (response in listOf(MockResponse().setResponseCode(302).addHeader("Location", "https://other.example/code"),
            MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=source"))) {
            server.enqueue(response)
            try { client.fetchFeed(trust, now); fail("Refused HTTP response accepted") } catch (expected: IOException) { }
        }
        assertEquals(2, server.requestCount)
        assertEquals(0, authenticated.get())
    }

    @Test fun `public source requests neither receive nor store application cookies`() = runBlocking {
        val touched = AtomicInteger()
        val transport = OkHttpClient.Builder().cookieJar(object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                touched.incrementAndGet()
                return listOf(Cookie.Builder().name("account").value("test-only").domain(url.host).build())
            }
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { touched.incrementAndGet() }
        }).build()
        server.enqueue(MockResponse().setBody(envelope).addHeader("Set-Cookie", "source=test-only; Path=/"))
        client(transport).fetchFeed(trust, now)
        assertNull(server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Cookie"))
        assertEquals(0, touched.get())
    }

    @Test fun `known and chunked oversized bodies fail at the transfer boundary`() = runBlocking {
        val client = client()
        val oversized = "x".repeat(MAX_EXTENSION_ENVELOPE_BYTES + 1)
        for (response in listOf(MockResponse().setBody(oversized), MockResponse().setChunkedBody(oversized, 8192))) {
            server.enqueue(response)
            try { client.fetchFeed(trust, now); fail("Oversized body accepted") } catch (expected: IOException) { }
        }
    }

    @Test fun `artifact bytes must match size hash and canonical namespace before returning code`() = runBlocking {
        val client = client()
        val raw = "reviewed source".toByteArray()
        val hash = extensionSha256(raw)
        val artifact = ExtensionArtifact(trust.baseUrl + "packages/$hash.js", raw.size, hash)
        server.enqueue(MockResponse().setBody(String(raw)))
        assertArrayEquals(raw, client.fetchArtifact(trust, artifact))
        assertNull(server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Cache-Control"))
        server.enqueue(MockResponse().setBody("tampered source"))
        try { client.fetchArtifact(trust, artifact); fail("Tampered code returned") } catch (expected: IllegalArgumentException) { }
        val before = server.requestCount
        for (url in listOf("https://other.example/code.js", artifact.url + "?redirect=x", trust.baseUrl + "../code.js")) {
            try { client.fetchArtifact(trust, artifact.copy(url = url)); fail("Unsafe URL fetched") } catch (expected: IllegalArgumentException) { }
        }
        assertEquals(before, server.requestCount)
    }

    @Test fun `cancelling a partial body closes the existing cancellable HTTP call`() = runBlocking {
        val observed = AtomicReference<Call>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            observed.set(chain.call())
            chain.proceed(chain.request())
        }.build()
        val client = client(transport)
        server.enqueue(MockResponse().setBody("x".repeat(8192)).throttleBody(1, 1, TimeUnit.SECONDS))
        val request = async(Dispatchers.IO) { client.fetchFeed(trust, now) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(3000) { request.cancelAndJoin() }
        assertTrue(request.isCancelled)
        assertTrue(observed.get().isCanceled())
    }
}
