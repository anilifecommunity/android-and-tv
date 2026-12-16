package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl
import okhttp3.Request
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real encrypted cookie ownership/reconciliation. Chromium metadata and devices are separate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeBrowserCookieMergeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val owner = "a".repeat(64)
    private val url = "https://source.example/api/episode?locator=private-fixture".toHttpUrl()
    private var profile = "viewer"
    private var clock = 1_800_000_000_000L
    private lateinit var storage: NativeSourcePreferences
    private lateinit var privateOwner: NativeSourcePreferences.NativePreferenceContext
    private lateinit var jar: NativeSourceCookies
    @Before fun open() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        storage = NativeSourcePreferences(context) { profile }
        privateOwner = storage.open(profile, owner)
        jar = NativeSourceCookies(privateOwner, now = { clock })
    }
    @After fun close() { storage.pause() }
    private fun cookie(value: String, expiry: Long = clock + 60_000) = Cookie.Builder().name("auth")
        .value(value).hostOnlyDomain(url.host).path("/api").secure().httpOnly().expiresAt(expiry).build()

    @Test fun browserMergeKeepsExactScopeInTheOriginalEncryptedOwnerWithoutChangingConfiguration() {
        val initial = cookie("seed-fixture")
        jar.saveFromResponse(url, listOf(initial))
        val seeded = jar.loadForRequest(url)
        val browser = cookie("browser-fixture")
        jar.mergeBrowser(url, seeded, listOf(browser))
        val saved = jar.loadForRequest(url).single()
        assertEquals(browser.toString(), saved.toString())
        assertTrue(saved.hostOnly); assertTrue(saved.secure); assertTrue(saved.httpOnly); assertEquals("/api", saved.path)
        assertTrue(jar.loadForRequest("https://sub.source.example/api/episode".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("https://source.example/other".toHttpUrl()).isEmpty())
        assertEquals(0L, storage.configuration(profile, owner))
        storage.open(profile, "b".repeat(64)).use { assertTrue(NativeSourceCookies(it, now = { clock }).loadForRequest(url).isEmpty()) }
        profile = "other"
        storage.open(profile, owner).use { assertTrue(NativeSourceCookies(it, now = { clock }).loadForRequest(url).isEmpty()) }
        assertTrue(runCatching { jar.mergeBrowser(url, seeded, listOf(browser)) }.isFailure)
    }

    @Test fun browserCannotUndoANewerHttpRefreshOrResurrectAnExplicitDeletion() {
        jar.saveFromResponse(url, listOf(cookie("seed")))
        val seeded = jar.loadForRequest(url)
        jar.saveFromResponse(url, listOf(cookie("newer-http")))
        jar.mergeBrowser(url, seeded, listOf(cookie("older-browser")))
        assertEquals("newer-http", jar.loadForRequest(url).single().value)
        jar.mergeBrowser(url, seeded, emptyList())
        assertEquals("newer-http", jar.loadForRequest(url).single().value)
        val current = jar.loadForRequest(url)
        jar.saveFromResponse(url, listOf(cookie("deleted", 1)))
        jar.mergeBrowser(url, current, listOf(cookie("late-browser")))
        assertTrue(jar.loadForRequest(url).isEmpty())
        jar.saveFromResponse(url, listOf(cookie("another-seed")))
        jar.mergeBrowser(url, jar.loadForRequest(url), emptyList())
        assertTrue(jar.loadForRequest(url).isEmpty())
    }

    @Test fun naturalExpiryDoesNotPreventAGenuineBrowserRefreshOrANewLogin() {
        jar.saveFromResponse(url, listOf(cookie("expiring", clock + 1000)))
        val seeded = jar.loadForRequest(url)
        clock += 2000
        jar.mergeBrowser(url, seeded, listOf(cookie("refreshed")))
        assertEquals("refreshed", jar.loadForRequest(url).single().value)
        clock += 70_000
        val emptySeed = jar.loadForRequest(url)
        assertTrue(emptySeed.isEmpty())
        jar.mergeBrowser(url, emptySeed, listOf(cookie("new-login")))
        assertEquals("new-login", jar.loadForRequest(url).single().value)
    }

    @Test fun foreignOrAmbiguousBrowserMetadataCannotPartiallyChangeTheOriginalCookieJar() {
        jar.saveFromResponse(url, listOf(cookie("original")))
        val seeded = jar.loadForRequest(url)
        val foreign = Cookie.Builder().name("auth").value("foreign").hostOnlyDomain("other.example").path("/").secure().build()
        assertTrue(runCatching { jar.mergeBrowser(url, seeded, listOf(cookie("partial"), foreign)) }.isFailure)
        assertTrue(runCatching { jar.mergeBrowser(url, seeded, listOf(cookie("first"), cookie("second"))) }.isFailure)
        assertEquals("original", jar.loadForRequest(url).single().value)
    }

    @Test fun changingHostOnlyDoesNotCreateTwoCookiesWithTheSameRfcIdentity() {
        jar.saveFromResponse(url, listOf(cookie("host-only")))
        val domain = Cookie.Builder().name("auth").value("domain").domain(url.host).path("/api").secure().httpOnly().expiresAt(clock + 60_000).build()
        jar.saveFromResponse(url, listOf(domain))
        assertEquals("domain", jar.loadForRequest(url).single().value)
        assertFalse(jar.loadForRequest(url).single().hostOnly)
        jar.saveFromResponse(url, listOf(cookie("host-again")))
        assertEquals("host-again", jar.loadForRequest(url).single().value)
        assertTrue(jar.loadForRequest(url).single().hostOnly)
    }

    private class Browser : NativeBrowserCookieAccess {
        var cookies = emptyList<Cookie>()
        var partitioned = false
        val inspected = mutableListOf<HttpUrl>()
        override suspend fun set(url: HttpUrl, cookie: Cookie) {
            cookies = cookies.filterNot { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path } +
                listOf(cookie).filter { it.expiresAt > System.currentTimeMillis() }
        }
        override fun info(url: HttpUrl): List<String> {
            inspected += url
            return cookies.filter { it.matches(url) }.map { it.toString() } +
                if (partitioned) listOf("partitioned=private-fixture; Secure; HttpOnly; Path=/api; Partitioned") else emptyList()
        }
    }

    @Test fun bridgeUsesFullMetadataAndKeepsNewerHttpCookiesWithoutPersistingQueryLocators() = runBlocking<Unit> {
        jar.saveFromResponse(url, listOf(cookie("seed")))
        val browser = Browser()
        val bridge = NativeBrowserCookieBridge(privateOwner, browser)
        bridge.beforeRequest(Request.Builder().url(url).build(), relevant = true)
        assertEquals("seed", browser.cookies.single().value)
        browser.cookies = listOf(cookie("browser-login")); browser.partitioned = true
        bridge.finish()
        assertEquals("browser-login", jar.loadForRequest(url).single().value)
        assertTrue(browser.inspected.all { it.query == null && it.fragment == null })
        assertEquals(0L, storage.configuration(profile, owner))

        val another = NativeBrowserCookieBridge(privateOwner, browser)
        another.beforeRequest(Request.Builder().url(url).build(), relevant = true)
        jar.saveFromResponse(url, listOf(cookie("new-http")))
        browser.cookies = listOf(cookie("stale-browser"))
        another.finish()
        assertEquals("new-http", jar.loadForRequest(url).single().value)
    }

    @Test fun aRevokedBrowserBridgeCannotImportAnythingIntoAnotherProfile() = runBlocking<Unit> {
        val browser = Browser()
        val bridge = NativeBrowserCookieBridge(privateOwner, browser)
        bridge.beforeRequest(Request.Builder().url(url).build(), relevant = true)
        browser.cookies = listOf(cookie("late-login"))
        profile = "other"
        assertTrue(runCatching { bridge.finish() }.isFailure)
        storage.open(profile, owner).use { assertTrue(NativeSourceCookies(it, now = { clock }).loadForRequest(url).isEmpty()) }
    }

    @Test fun settingsLoginSeedsCurrentHttpStateAndExportsOnCancelledCloseWithoutBumpingConfiguration() = runBlocking<Unit> {
        jar.saveFromResponse(url, listOf(cookie("current-http")))
        val browser = Browser().apply { cookies = listOf(cookie("stale-browser")) }
        val closed = CancellationException("fixture settings close")
        val result = runCatching {
            NativeSettingsCookieVisit(privateOwner, browser).run(url.toString()) {
                assertEquals("current-http", browser.cookies.single().value)
                browser.cookies = listOf(cookie("new-browser-login"))
                throw closed
            }
        }
        assertSame(closed, result.exceptionOrNull())
        assertEquals("new-browser-login", jar.loadForRequest(url).single().value)
        assertEquals(0L, storage.configuration(profile, owner))
        assertTrue(browser.inspected.all { it.query == null && it.fragment == null })
    }

    @Test fun aLoggedOutHttpOwnerCannotBeReloggedByStaleSettingsBrowserCookies() = runBlocking<Unit> {
        val browser = Browser().apply { cookies = listOf(cookie("old-login")) }
        NativeSettingsCookieVisit(privateOwner, browser).run(url.toString()) { assertTrue(browser.cookies.isEmpty()) }
        assertTrue(jar.loadForRequest(url).isEmpty())
    }

    @Test fun failedSettingsActionRetainsItsFailureAndRevokedCleanupCannotImportIntoTheNextProfile() = runBlocking<Unit> {
        val browser = Browser()
        val failed = IllegalStateException("fixture settings action")
        val result = runCatching {
            NativeSettingsCookieVisit(privateOwner, browser).run(url.toString()) {
                browser.cookies = listOf(cookie("late-login")); profile = "other"; throw failed
            }
        }
        assertSame(failed, result.exceptionOrNull()); assertEquals(1, failed.suppressed.size)
        storage.open(profile, owner).use { assertTrue(NativeSourceCookies(it, now = { clock }).loadForRequest(url).isEmpty()) }
    }
}
