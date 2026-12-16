package com.anilili.data.extensions

import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Actual OkHttp bridge/redirect/wire checks; URL/DNS ownership has separate native-network tests. */
class NativeSourceRequestHeadersTest {
    private lateinit var server: MockWebServer
    private val values = mutableListOf<Cookie>()
    private val clients = mutableListOf<OkHttpClient>()
    private val jar = object : CookieJar {
        override fun loadForRequest(url: HttpUrl) = values.filter { it.matches(url) }
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (cookie in cookies) {
                values.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                values += cookie
            }
        }
    }
    @Before fun start() { server = MockWebServer().apply { start() } }
    @After fun stop() {
        clients.forEach { it.dispatcher.cancelAll(); it.connectionPool.evictAll(); it.dispatcher.executorService.shutdown() }
        server.shutdown()
    }
    private fun url(host: String = "first.fixture.example", path: String = "/start") = server.url(path).newBuilder().host(host).build()
    private fun cookie(host: String, value: String) = Cookie.Builder().hostOnlyDomain(host).name("login").value(value).path("/").build()
    private fun client(follow: Boolean = true): OkHttpClient {
        val policy = NativeSourceRequestHeaders(jar)
        return OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns { listOf(InetAddress.getByName("127.0.0.1")) }
            .cookieJar(jar).followRedirects(follow).callTimeout(5, TimeUnit.SECONDS)
            .addInterceptor { it.proceed(policy.bind(it.request())) }.addNetworkInterceptor(policy).build().also(clients::add)
    }
    private fun take() = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))

    @Test fun explicitSdkCookieSurvivesBridgeAndSameOriginRedirectWhileSetCookieUpdatesPrivateJar() {
        values += cookie(url().host, "jar-login")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next")
            .setHeader("Set-Cookie", "login=rotated; Path=/"))
        server.enqueue(MockResponse().setBody("done")); server.enqueue(MockResponse().setBody("fresh"))
        val client = client()
        client.newCall(Request.Builder().url(url()).header("Cookie", "manual=sdk-login").build()).execute().use {
            assertEquals("done", it.body.string())
        }
        assertEquals("manual=sdk-login", take().getHeader("Cookie"))
        assertEquals("manual=sdk-login", take().getHeader("Cookie"))
        client.newCall(Request.Builder().url(url()).build()).execute().close()
        assertEquals("login=rotated", take().getHeader("Cookie"))
    }

    @Test fun crossOriginRedirectUsesOnlyDestinationCookiesAndNeverReintroducesSourceCredentials() {
        val first = url(); val second = url("second.fixture.example", "/next")
        values += cookie(first.host, "first-jar"); values += cookie(second.host, "second-jar")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", second.toString()))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", first.newBuilder().encodedPath("/return").build().toString()))
        server.enqueue(MockResponse().setBody("done"))
        client().newCall(Request.Builder().url(first).header("Cookie", "manual=sdk-login")
            .header("Host", "initial-only.fixture.example")
            .header("Authorization", "Bearer fixture").header("X-Source-Key", "private-fixture")
            .header("Referer", first.toString()).header("User-Agent", "fixture-agent").header("Range", "bytes=0-5").build()).execute().close()
        assertEquals("manual=sdk-login", take().getHeader("Cookie"))
        val redirected = take(); val returned = take()
        assertEquals("login=second-jar", redirected.getHeader("Cookie"))
        assertEquals("login=first-jar", returned.getHeader("Cookie"))
        assertEquals("${second.host}:${second.port}", redirected.getHeader("Host"))
        assertEquals("${first.host}:${first.port}", returned.getHeader("Host"))
        for (request in listOf(redirected, returned)) {
            for (name in listOf("Authorization", "X-Source-Key", "Referer")) assertNull(request.getHeader(name))
            assertEquals("fixture-agent", request.getHeader("User-Agent")); assertEquals("bytes=0-5", request.getHeader("Range"))
        }
    }

    @Test fun sdkRedirectOptOutAnd307PostBodyFramingRemainIntact() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/unused"))
        client(false).newCall(Request.Builder().url(url()).build()).execute().use { assertEquals(302, it.code) }
        take(); assertEquals(1, server.requestCount)
        val destination = url("second.fixture.example", "/post")
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", destination.toString()))
        server.enqueue(MockResponse().setBody("done"))
        client().newCall(Request.Builder().url(url()).header("X-Source-Key", "private-fixture")
            .post("payload-fixture".toRequestBody()).build()).execute().close()
        val original = take(); val redirected = take()
        assertEquals("POST", redirected.method); assertEquals(original.body.readUtf8(), redirected.body.readUtf8())
        assertEquals(original.getHeader("Content-Length"), redirected.getHeader("Content-Length"))
        assertNull(redirected.getHeader("X-Source-Key"))
    }
}
