package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import java.io.IOException
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeSourceNetworkTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var profile = "one"
    private val owner = "a".repeat(64)
    private val url = "https://source.example/private/path?locator=fixture".toHttpUrl()
    private var clock = 1_800_000_000_000L
    private lateinit var preferences: NativeSourcePreferences
    @Before fun open() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        preferences = NativeSourcePreferences(context) { profile }
    }
    private fun cookie(name: String = "session", persistent: Boolean = false) = Cookie.Builder().name(name).value("private-fixture-cookie")
        .hostOnlyDomain(url.host).path("/").secure().apply { if (persistent) expiresAt(clock + 600_000) }.build()

    @Test fun privateCookiesPersistAcrossCallsButSessionCookiesDoNotCrossProcessSessions() {
        preferences.open(profile, owner).use { source ->
            NativeSourceNetwork(source, { clock }, "first-process").use { network ->
                network.client.cookieJar.saveFromResponse(url, listOf(cookie(), cookie("persistent", true)))
                assertFalse(source.runtimePreferences("anilife_native_cookies_v1").getString("cookies", null)!!.contains("locator"))
                assertEquals(2, network.client.cookieJar.loadForRequest(url).size)
                assertTrue(network.client.cookieJar.loadForRequest("https://other.example/".toHttpUrl()).isEmpty())
            }
        }
        preferences.open(profile, owner).use { source ->
            NativeSourceNetwork(source, { clock }, "first-process").use { assertEquals(2, it.client.cookieJar.loadForRequest(url).size) }
            NativeSourceNetwork(source, { clock }, "second-process").use {
                assertEquals(listOf("persistent"), it.client.cookieJar.loadForRequest(url).map { cookie -> cookie.name })
                clock += 700_000; assertTrue(it.client.cookieJar.loadForRequest(url).isEmpty())
            }
        }
        assertFalse(context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all.toString().contains("private-fixture-cookie"))
    }

    @Test fun cookieOwnershipStaysWithExactProfilePackageAndUserSettingsCacheWritesDoNotAdvanceConfig() {
        preferences.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use { source ->
            NativeSourceNetwork(source, { clock }).use { it.client.cookieJar.saveFromResponse(url, listOf(cookie())) }
            assertEquals(0L, preferences.configuration(profile, owner)); assertEquals(0L, preferences.configurationChanges.value)
        }
        preferences.open(profile, "b".repeat(64)).use { source ->
            NativeSourceNetwork(source, { clock }).use { assertTrue(it.client.cookieJar.loadForRequest(url).isEmpty()) }
        }
        profile = "two"
        preferences.open(profile, owner).use { source ->
            NativeSourceNetwork(source, { clock }).use { assertTrue(it.client.cookieJar.loadForRequest(url).isEmpty()) }
        }
    }

    @Test fun retiredContextAndNetworkRejectRequestsBeforeTestRoutingAndCloseOpenBodies() {
        val source = preferences.open(profile, owner); val network = NativeSourceNetwork(source)
        var requests = 0; var bodyClosed = false
        val routed = network.client.newBuilder().addInterceptor { chain ->
            requests++
            val bytes = object : ForwardingSource(Buffer().writeUtf8("fixture")) { override fun close() { bodyClosed = true; super.close() } }.buffer()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(object : ResponseBody() { override fun contentType() = null; override fun contentLength() = -1L; override fun source() = bytes }).build()
        }.build()
        val call = routed.newCall(Request.Builder().url(url).build())
        val response = call.execute()
        assertEquals('f'.code, response.body.byteStream().read())
        source.close(); assertTrue(bodyClosed); network.close()
        assertTrue(call.isCanceled())
        assertTrue(runCatching { response.body.byteStream().read() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { routed.newCall(Request.Builder().url(url).build()).execute() }.isFailure)
        assertEquals(1, requests); response.close(); source.close()
        preferences.open(profile, owner).use { next -> NativeSourceNetwork(next).use { native ->
            next.close()
            assertTrue(runCatching { native.client.cookieJar.loadForRequest(url) }.isFailure)
        } }
    }

    @Test fun unsafeInitialUrlsAndOversizedDecodedBodiesAreRejectedWithNoAppAccountClient() {
        preferences.open(profile, owner).use { source -> NativeSourceNetwork(source).use { native ->
            assertSame(Authenticator.NONE, native.client.authenticator)
            assertSame(Authenticator.NONE, native.client.proxyAuthenticator)
            assertTrue(native.client.dns is SourceNetworkGuard); assertEquals(8, native.client.dispatcher.maxRequests)
            var requests = 0
            val routed = native.client.newBuilder().addInterceptor { chain ->
                requests++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body(ByteArray(8 * 1024 * 1024 + 1).toResponseBody()).build()
            }.build()
            for (bad in listOf("http://source.example/", "https://localhost/", "https://user:password@source.example/"))
                assertTrue(runCatching { routed.newCall(Request.Builder().url(bad).build()).execute() }.isFailure)
            assertEquals(0, requests)
            assertTrue(runCatching { routed.newCall(Request.Builder().url(url).build()).execute() }.exceptionOrNull() is IOException)
            assertEquals(1, requests)
        } }
    }

    @Test fun unknownLengthBodiesAreBoundedAndClosedAfterCrossingDecodedByteCap() {
        preferences.open(profile, owner).use { source -> NativeSourceNetwork(source).use { native ->
            var closed = false
            val routed = native.client.newBuilder().addInterceptor { chain ->
                val bytes = object : ForwardingSource(Buffer().write(ByteArray(8 * 1024 * 1024 + 1))) {
                    override fun close() { closed = true; super.close() }
                }.buffer()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body(object : ResponseBody() { override fun contentType() = null; override fun contentLength() = -1L; override fun source() = bytes }).build()
            }.build()
            val response = routed.newCall(Request.Builder().url(url).build()).execute()
            assertTrue(runCatching { response.body.string() }.exceptionOrNull() is IOException)
            assertTrue(closed); response.close()
        } }
    }

    @Test fun cookieScopeIsRevokedOnProfilePauseAndMalformedCookieRecoveryInputIsPreserved() {
        val source = preferences.open(profile, owner); val native = NativeSourceNetwork(source, { clock })
        native.client.cookieJar.saveFromResponse(url, listOf(cookie()))
        val prefs = source.runtimePreferences("anilife_native_cookies_v1")
        prefs.edit().putString("cookies", "damaged-fixture").apply()
        assertTrue(runCatching { native.client.cookieJar.loadForRequest(url) }.isFailure)
        assertEquals("damaged-fixture", prefs.getString("cookies", null))
        preferences.pause()
        assertTrue(runCatching { native.client.cookieJar.loadForRequest(url) }.isFailure)
        native.close(); source.close()
    }
}
