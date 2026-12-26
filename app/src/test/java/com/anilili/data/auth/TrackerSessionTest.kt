package com.anilili.data.auth

import android.app.Application
import android.content.Context
import com.anilili.data.remote.AniListClient
import com.anilili.data.remote.MalClient
import com.anilili.data.storage.StaleAccountScopeException
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class TrackerSessionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val clients = mutableListOf<OkHttpClient>()
    private lateinit var server: MockWebServer
    private fun client(interceptor: Interceptor? = null): OkHttpClient = OkHttpClient.Builder()
        .apply { if (interceptor != null) addInterceptor(interceptor) }.build().also { clients += it }
    @Before fun open() {
        server = MockWebServer(); server.start()
        assertTrue(context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit())
        AuthManager.init(context); MalAuthManager.init(context, client())
    }
    @After fun close() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        AuthManager.init(context); MalAuthManager.init(context, clients.first())
        server.shutdown()
        clients.forEach { it.connectionPool.evictAll(); it.dispatcher.executorService.shutdownNow() }
    }
    private fun aniList(token: String) {
        SecureTokenStore(context).save(token); AuthManager.init(context)
    }
    private fun mal(tokens: MalTokens, http: OkHttpClient) {
        SecureTokenStore(context, SecureTokenStore.KEY_MAL_TOKENS).save(json.encodeToString(tokens))
        MalAuthManager.init(context, http)
    }
    private fun response(request: Request) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body("""{"access_token":"fixture-refreshed","refresh_token":"fixture-rotated","expires_in":3600}""".toResponseBody()).build()

    @Test fun bothConnectedProvidersRetainIndependentSessionsAndActualRequestTokens() = runBlocking<Unit> {
        aniList("fixture-anilist-destination")
        mal(MalTokens("fixture-mal-destination", "fixture-mal-refresh", System.currentTimeMillis() + 3_600_000), clients.first())
        val ani = requireNotNull(AccountService.captureSession(AccountService.ANILIST))
        val mal = requireNotNull(AccountService.captureSession(AccountService.MAL))
        assertEquals(ani, AccountService.captureSession())
        assertEquals(setOf(ani, mal), AccountService.connectedSessions().toSet())
        ani.requireCurrent(); mal.requireCurrent()
        server.enqueue(MockResponse().setBody("""{"id":22,"name":"MAL destination"}"""))
        val malApi = MalClient(client(), json, server.url("/v2").toString())
        assertEquals(22, withTrackerSession(mal) { malApi.viewer() }.id)
        assertEquals("Bearer fixture-mal-destination", withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }!!.getHeader("Authorization"))
        server.enqueue(MockResponse().setBody("""{"data":{"Viewer":{"id":11,"name":"AniList destination"}}}"""))
        val aniApi = AniListClient(client(), json, server.url("/graphql").toString())
        assertEquals(11, requireNotNull(withTrackerSession(ani) { aniApi.viewer() }).id)
        assertEquals("Bearer fixture-anilist-destination", withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }!!.getHeader("Authorization"))
    }

    @Test fun secondaryReplacementLogoutAndWrongProviderContextCannotBorrowAnotherProvidersCredential() = runBlocking<Unit> {
        aniList("fixture-anilist-destination")
        mal(MalTokens("fixture-mal-first", "fixture-mal-refresh", System.currentTimeMillis() + 3_600_000), clients.first())
        val ani = requireNotNull(AccountService.captureSession(AccountService.ANILIST))
        val oldMal = requireNotNull(AccountService.captureSession(AccountService.MAL))
        mal(MalTokens("fixture-mal-replacement", "fixture-mal-next", System.currentTimeMillis() + 3_600_000), clients.first())
        ani.requireCurrent()
        try { withTrackerSession(oldMal) { fail("Old secondary login ran") }; fail("Old secondary login accepted") } catch (_: StaleAccountScopeException) {}
        val currentMal = requireNotNull(AccountService.captureSession(AccountService.MAL))
        val malApi = MalClient(client(), json, server.url("/v2").toString())
        try { withTrackerSession(ani) { malApi.viewer() }; fail("MAL borrowed AniList context") } catch (_: StaleAccountScopeException) {}
        try { withTrackerSession(null) { fail("Guest adopted a linked provider") }; fail("Guest request accepted") } catch (_: StaleAccountScopeException) {}
        assertEquals(0, server.requestCount)
        MalAuthManager.logout(); ani.requireCurrent()
        try { currentMal.requireCurrent(); fail("Disconnected secondary session accepted") } catch (_: StaleAccountScopeException) {}
        assertEquals(listOf(ani), AccountService.connectedSessions())
    }

    @Test fun disablingOneDestinationsAdmissionBeforeTransportKeepsItsEventUnsentAndDoesNotBlockTheOtherProvider() = runBlocking<Unit> {
        aniList("fixture-independent-anilist")
        mal(MalTokens("fixture-independent-mal", "fixture-independent-refresh", System.currentTimeMillis() + 3_600_000), clients.first())
        val mal = requireNotNull(AccountService.captureSession(AccountService.MAL))
        val ani = requireNotNull(AccountService.captureSession(AccountService.ANILIST))
        val enabled = kotlinx.coroutines.flow.MutableStateFlow(true)
        val queued = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val malApi = MalClient(client(), json, server.url("/v2").toString())
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { withTrackerSession(mal, admission = { if (!enabled.value) throw StaleAccountScopeException() }) {
                queued.complete(Unit); release.await(); malApi.viewer()
            } }
        }
        queued.await(); enabled.value = false; release.complete(Unit)
        assertTrue(pending.await().exceptionOrNull() is StaleAccountScopeException)
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody("""{"data":{"Viewer":{"id":11,"name":"Unaffected destination"}}}"""))
        assertEquals(11, requireNotNull(withTrackerSession(ani) { AniListClient(client(), json, server.url("/graphql").toString()).viewer() }).id)
        assertEquals(1, server.requestCount)
    }

    @Test fun incompleteSnapshotsNeverStartAProgressMutation() = runBlocking<Unit> {
        aniList("fixture-progress-owner")
        val api = AniListClient(client(), json, server.url("/graphql").toString())
        val session = requireNotNull(AccountService.captureSession())
        val partial = listOf("{}", """{"mediaListEntry":{"id":9,"status":"CURRENT","repeat":0}}""",
            """{"mediaListEntry":{"id":9,"status":"REPEATING","progress":11}}""")
        for (media in partial) {
            server.enqueue(MockResponse().setBody("""{"data":{"Media":$media}}"""))
            try { withTrackerSession(session) { api.syncMediaListProgress(42, 3, 12) }; fail("Partial snapshot accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(partial.size, server.requestCount)
        server.enqueue(MockResponse().setBody("""{"data":{"Media":{"mediaListEntry":null}}}"""))
        server.enqueue(MockResponse().setBody("""{"data":{"SaveMediaListEntry":{"id":9,"status":"CURRENT","progress":3}}}"""))
        assertEquals(3, withTrackerSession(session) { api.syncMediaListProgress(42, 3, 12) }?.progress)
        assertEquals(partial.size + 2, server.requestCount)
    }

    @Test fun listMovesAndWatchedMarksRequireConfirmation() = runBlocking<Unit> {
        aniList("fixture-progress-owner")
        val api = AniListClient(client(), json, server.url("/graphql").toString())
        val session = requireNotNull(AccountService.captureSession())
        server.enqueue(MockResponse().setBody("""{"data":{"SaveMediaListEntry":null}}"""))
        try { withTrackerSession(session) { api.updateMediaListStatus(42, "PAUSED") }; fail("Missing status accepted") }
        catch (_: IllegalStateException) { }
        server.enqueue(MockResponse().setBody("""{"data":{"Media":{"mediaListEntry":null}}}"""))
        server.enqueue(MockResponse().setBody("""{"data":{"SaveMediaListEntry":{"status":"COMPLETED","progress":2}}}"""))
        try { withTrackerSession(session) { api.setWatched(42, 12) }; fail("Wrong episode count accepted") }
        catch (_: IllegalStateException) { }
    }

    @Test fun aniListProgressRequiresTheActualMutationResponseBeforeAcknowledgingDelivery() = runBlocking<Unit> {
        aniList("fixture-progress-owner")
        var confirmedProgress = "1"
        var confirmedStatus = "CURRENT"
        val requests = AtomicInteger()
        val http = client(Interceptor { chain ->
            requests.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":{"Media":{"mediaListEntry":{"id":9,"status":"CURRENT","progress":1,"repeat":0}},"SaveMediaListEntry":{"id":9,"progress":$confirmedProgress,"status":"$confirmedStatus"}}}""".toResponseBody()).build()
        })
        val api = AniListClient(http, json)
        val origin = requireNotNull(AccountService.captureSession())
        try { withTrackerSession(origin) { api.syncMediaListProgress(42, 3, 12) }; fail("Unconfirmed progress was acknowledged") }
        catch (_: IllegalStateException) { }
        confirmedProgress = "null"
        try { withTrackerSession(origin) { api.syncMediaListProgress(42, 3, 12) }; fail("Missing progress was acknowledged") }
        catch (_: IllegalStateException) { }
        confirmedProgress = "4"
        assertEquals(4, requireNotNull(withTrackerSession(origin) { api.syncMediaListProgress(42, 3, 12) }).progress)
        confirmedProgress = "12"
        try { withTrackerSession(origin) { api.syncMediaListProgress(42, 12, 12) }; fail("Unconfirmed finale status was acknowledged") }
        catch (_: IllegalStateException) { }
        confirmedStatus = "COMPLETED"
        assertEquals("COMPLETED", requireNotNull(withTrackerSession(origin) { api.syncMediaListProgress(42, 12, 12) }).status)
        assertEquals(10, requests.get())
    }

    @Test fun replacingAniListCredentialsRejectsOldActionsAndDoesNotExposeTheTokenInTheTicket() = runBlocking<Unit> {
        aniList("fixture-anilist-first")
        val origin = requireNotNull(AccountService.captureSession())
        assertEquals("fixture-anilist-first", AuthManager.currentForSession(origin))
        assertEquals("TrackerSession", origin.toString())
        aniList("fixture-anilist-replacement")
        var invoked = false
        try { withTrackerSession(origin) { invoked = true }; fail("Old account action ran") } catch (_: StaleAccountScopeException) { }
        try { AuthManager.currentForSession(origin); fail("Old ticket obtained a replacement token") } catch (_: StaleAccountScopeException) { }
        assertFalse(invoked); assertEquals("fixture-anilist-replacement", AuthManager.current())
    }

    @Test fun malLegacyTokenRecordGetsOnePersistentIdentityAndRefreshKeepsItsLogicalSession() = runBlocking<Unit> {
        val http = client(Interceptor { response(it.request()) })
        mal(MalTokens("fixture-old", "fixture-refresh", System.currentTimeMillis() - 1), http)
        val before = requireNotNull(AccountService.captureSession())
        val migratedId = requireNotNull(MalAuthManager.tokens.value).sessionId
        assertTrue(migratedId.isNotBlank())
        assertEquals("fixture-refreshed", MalAuthManager.freshAccessToken())
        assertEquals(before, AccountService.captureSession()); before.requireCurrent()
        assertEquals(migratedId, MalAuthManager.tokens.value!!.sessionId)
        MalAuthManager.init(context, http)
        val reopened = requireNotNull(AccountService.captureSession())
        assertEquals(before.key, reopened.key); assertNotEquals(before, reopened)
        assertEquals(migratedId, MalAuthManager.tokens.value!!.sessionId)
    }

    @Test(timeout = 30000) fun lateMalRefreshCannotResurrectOrOverwriteAReplacementLogin() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CountDownLatch(1)
        val http = client(Interceptor {
            entered.complete(Unit); check(release.await(10, TimeUnit.SECONDS)); response(it.request())
        })
        mal(MalTokens("fixture-old", "fixture-refresh", 1, "old-login"), http)
        val pending = async(Dispatchers.IO) { runCatching { MalAuthManager.freshAccessToken() } }
        try {
            withTimeout(5000) { entered.await() }
            MalAuthManager.logout()
            mal(MalTokens("fixture-new", "fixture-new-refresh", System.currentTimeMillis() + 3_600_000, "new-login"), http)
            val replacement = AccountService.captureSession()
            release.countDown()
            assertTrue(pending.await().exceptionOrNull() is StaleAccountScopeException)
            assertEquals(replacement, AccountService.captureSession())
            assertEquals("fixture-new", MalAuthManager.freshAccessToken())
        } finally { release.countDown() }
    }

    @Test(timeout = 30000) fun aniListRateLimitedMutationCannotRetryWithTheNextAccountsToken() = runBlocking<Unit> {
        aniList("fixture-anilist-first")
        val api = AniListClient(client(), json, server.url("/graphql").toString())
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5"))
        server.enqueue(MockResponse().setBody("""{"data":{"SaveMediaListEntry":{"id":1,"score":8}}}"""))
        val pending = async { runCatching { api.updateMediaListScore(42, 8) } }
        val first = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertNotNull(first); assertEquals("Bearer fixture-anilist-first", first!!.getHeader("Authorization"))
        withTimeout(5000) { while (ReflectionHelpers.getField<Int>(api, "rateRemaining") != 0) delay(10) }
        aniList("fixture-anilist-replacement")
        assertTrue(pending.await().exceptionOrNull() is StaleAccountScopeException)
        assertEquals(1, server.requestCount)
    }

    @Test(timeout = 30000) fun cancelledMalCodeExchangeCannotSignTheDeviceInAfterTheDialogLeaves() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CountDownLatch(1)
        val http = client(Interceptor {
            entered.complete(Unit); check(release.await(10, TimeUnit.SECONDS)); response(it.request())
        })
        MalAuthManager.init(context, http)
        val pending = async(Dispatchers.IO) { MalAuthManager.exchangeCodeWithVerifier("fixture-code", "v".repeat(43)) }
        try {
            withTimeout(5000) { entered.await() }
            pending.cancel(); release.countDown(); pending.join()
            assertFalse(MalAuthManager.isLoggedIn)
            assertNull(SecureTokenStore(context, SecureTokenStore.KEY_MAL_TOKENS).load())
        } finally { release.countDown() }
    }

    @Test(timeout = 30000) fun lateMalCodeExchangeCannotReplaceAChangedLogin() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CountDownLatch(1)
        val http = client(Interceptor {
            entered.complete(Unit); check(release.await(10, TimeUnit.SECONDS)); response(it.request())
        })
        MalAuthManager.init(context, http)
        val pending = async(Dispatchers.IO) { runCatching { MalAuthManager.exchangeCodeWithVerifier("fixture-code", "v".repeat(43)) } }
        try {
            withTimeout(5000) { entered.await() }
            MalAuthManager.logout()
            mal(MalTokens("fixture-chosen", "fixture-chosen-refresh", System.currentTimeMillis() + 3_600_000, "chosen"), http)
            release.countDown()
            assertTrue(pending.await().exceptionOrNull() is StaleAccountScopeException)
            assertEquals("fixture-chosen", MalAuthManager.freshAccessToken())
        } finally { release.countDown() }
    }

    @Test fun malCannotUseAReplacementTokenObtainedWhileTheOriginalRequestWasWaiting() = runBlocking<Unit> {
        val requests = AtomicInteger()
        val http = client(Interceptor { requests.incrementAndGet(); response(it.request()) })
        mal(MalTokens("fixture-first", "fixture-refresh", System.currentTimeMillis() + 3_600_000, "first"), http)
        val origin = AccountService.captureSession()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val api = MalClient(http, json, accessTokenProvider = {
            entered.complete(Unit); release.await(); MalAuthManager.freshAccessToken()
        })
        val pending = async { runCatching { withTrackerSession(origin) { api.viewer() } } }
        withTimeout(5000) { entered.await() }
        mal(MalTokens("fixture-replacement", "fixture-other-refresh", System.currentTimeMillis() + 3_600_000, "replacement"), http)
        release.complete(Unit)
        assertTrue(pending.await().exceptionOrNull() is StaleAccountScopeException)
        assertEquals(0, requests.get())
    }
}
