package com.anilili.data.auth

import android.app.Application
import com.anilili.data.AppGraph
import com.anilili.data.remote.SimklClient
import com.anilili.data.storage.StaleAccountScopeException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SimklSessionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val clients = mutableListOf<OkHttpClient>()
    private var previousHttp: OkHttpClient? = null
    private var previousPostAt = 0L
    private val json = Json
    private fun client(interceptor: Interceptor = Interceptor { response(it.request(), "{}") }) =
        OkHttpClient.Builder().addInterceptor(interceptor).build().also { clients += it }
    private fun response(request: Request, body: String, code: Int = 200) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture").body(body.toResponseBody()).build()
    private fun tokenStore() = SecureTokenStore(context, SecureTokenStore.KEY_SIMKL_TOKENS)
    private fun pendingStore() = SecureTokenStore(context, SecureTokenStore.KEY_SIMKL_PENDING_AUTH)
    private suspend fun stopCallbacks() {
        val scope = ReflectionHelpers.getStaticField<CoroutineScope>(SimklAuthManager::class.java, "scope")
        scope.coroutineContext[Job]!!.children.toList().forEach { it.cancelAndJoin() }
    }
    @Before fun open() = runBlocking<Unit> {
        stopCallbacks()
        previousHttp = runCatching { AppGraph.httpClient }.getOrNull()
        previousPostAt = ReflectionHelpers.getStaticField(SimklClient::class.java, "lastPostAtMs")
        ReflectionHelpers.setStaticField(SimklClient::class.java, "lastPostAtMs", 0L)
        tokenStore().clear(); pendingStore().clear()
        SimklAuthManager.init(context, client())
    }
    @After fun close() = runBlocking<Unit> {
        stopCallbacks(); tokenStore().clear(); pendingStore().clear()
        SimklAuthManager.init(context, clients.first())
        ReflectionHelpers.setStaticField(AppGraph::class.java, "httpClient", previousHttp)
        ReflectionHelpers.setStaticField(SimklClient::class.java, "lastPostAtMs", previousPostAt)
        clients.forEach { it.connectionPool.evictAll(); it.dispatcher.executorService.shutdownNow() }
    }
    private fun seed(http: OkHttpClient, expired: Boolean = false, identity: String = "fixture-login") {
        tokenStore().save(json.encodeToString(SimklTokens("fixture-access", "fixture-refresh",
            System.currentTimeMillis() + if (expired) -1000 else 3_600_000, sessionId = identity)))
        SimklAuthManager.init(context, http)
    }
    private val refreshed = """{"access_token":"refreshed-access","refresh_token":"refreshed-grant","expires_in":3600}"""

    @Test fun legacyLoginIdentityIsMigratedOnceAndSurvivesColdLoadAndTokenRotation() = runBlocking<Unit> {
        val http = client(Interceptor { response(it.request(), refreshed) })
        seed(http, expired = true, identity = "")
        val original = requireNotNull(SimklAuthManager.session())
        assertTrue(json.decodeFromString(SimklTokens.serializer(), tokenStore().load()!!).sessionId.isNotBlank())
        assertEquals("refreshed-access", SimklAuthManager.freshAccessToken(original))
        assertEquals(original, SimklAuthManager.session())
        SimklAuthManager.init(context, http)
        assertEquals(original.key, SimklAuthManager.session()!!.key)
        try { original.requireCurrent(); fail("Old in-process epoch survived reopen") } catch (_: StaleAccountScopeException) {}
        assertEquals("SimklSession", original.toString())
    }

    @Test fun aLateSuccessfulRefreshCannotResurrectALogout() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val http = client(Interceptor {
            if (it.request().url.encodedPath.endsWith("/token")) {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); response(it.request(), refreshed)
            } else response(it.request(), "{}")
        })
        seed(http, expired = true)
        val original = requireNotNull(SimklAuthManager.session())
        val refresh = async(Dispatchers.IO) { runCatching { SimklAuthManager.freshAccessToken(original) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            SimklAuthManager.logout(); release.countDown()
            assertTrue(refresh.await().exceptionOrNull() is StaleAccountScopeException)
            assertFalse(SimklAuthManager.isLoggedIn); assertNull(tokenStore().load())
        } finally { release.countDown() }
    }

    @Test fun aLateRefreshRejectionCannotClearAReplacementLogin() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val http = client(Interceptor {
            entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            response(it.request(), """{"error":"invalid_grant"}""", 400)
        })
        seed(http, expired = true)
        val original = requireNotNull(SimklAuthManager.session())
        val refresh = async(Dispatchers.IO) { runCatching { SimklAuthManager.freshAccessToken(original) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            seed(http, identity = "replacement-login")
            val replacement = requireNotNull(SimklAuthManager.session())
            release.countDown()
            assertTrue(refresh.await().exceptionOrNull() is StaleAccountScopeException)
            assertTrue(SimklAuthManager.isLoggedIn)
            assertEquals(replacement, SimklAuthManager.session()); assertNotEquals(original.key, replacement.key)
            assertEquals("fixture-access", SimklAuthManager.freshAccessToken(replacement))
        } finally { release.countDown() }
    }

    @Test fun aDeviceCodeRequestedBeforeLogoutCannotLaterAdoptItsGrant() = runBlocking<Unit> {
        val polls = AtomicInteger()
        val http = client(Interceptor {
            when {
                it.request().url.encodedPath.endsWith("/device") -> response(it.request(), """{"device_code":"private-device-code","user_code":"TEST-CODE","expires_in":900,"interval":5}""")
                it.request().url.encodedPath.endsWith("/token") -> { polls.incrementAndGet(); response(it.request(), refreshed) }
                else -> response(it.request(), "{}")
            }
        })
        seed(http)
        val device = SimklAuthManager.startDeviceSignIn()
        assertEquals("SimklDeviceCode", device.toString())
        SimklAuthManager.logout()
        try { SimklAuthManager.awaitDeviceApproval(device.copy(intervalSeconds = 0)); fail("Spent device attempt adopted") }
        catch (_: StaleAccountScopeException) {}
        assertEquals(0, polls.get()); assertFalse(SimklAuthManager.isLoggedIn)
    }

    @Test fun aWrongBrowserStateCannotConsumeTheActualPendingAuthorization() = runBlocking<Unit> {
        val requests = AtomicInteger()
        SimklAuthManager.init(context, client(Interceptor { requests.incrementAndGet(); response(it.request(), refreshed) }))
        val pending = json.encodeToString(SimklPendingAuth("expected-state", "fixture-verifier"))
        pendingStore().save(pending)
        SimklAuthManager.handleRedirect("${SimklAuthManager.REDIRECT_URI}?state=wrong&code=fixture&iss=https%3A%2F%2Fsimkl.com")
        withTimeout(5000) { SimklAuthManager.signIn.first { it is SimklSignIn.Failed } }
        assertEquals(pending, pendingStore().load()); assertEquals(0, requests.get())
    }

    @Test fun aRateLimitedQueuedPostRechecksItsOriginAndAnOldResponseCannotBecomeSuccess() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val writes = AtomicInteger()
        val http = client(Interceptor {
            if (it.request().url.encodedPath.startsWith("/sync/")) {
                assertTrue(it.request().cacheControl.noStore)
                writes.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            }
            response(it.request(), "{}")
        })
        seed(http)
        ReflectionHelpers.setStaticField(AppGraph::class.java, "httpClient", http)
        val original = requireNotNull(SimklAuthManager.session())
        val first = async(Dispatchers.IO) { runCatching { withSimklSession(original) { SimklClient.addToHistory(buildJsonObject {}) } } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                runCatching { withSimklSession(original) { SimklClient.addToHistory(buildJsonObject {}) } }
            }
            assertFalse(queued.isCompleted)
            SimklAuthManager.logout(); release.countDown()
            assertTrue(first.await().exceptionOrNull() is StaleAccountScopeException)
            assertTrue(withTimeout(5000) { queued.await() }.exceptionOrNull() is StaleAccountScopeException)
            assertEquals(1, writes.get())
        } finally { release.countDown() }
    }

    @Test fun theSameLoginCannotSendQueuedWorkAfterItsLibraryScopeHasChanged() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val writes = AtomicInteger()
        val ownsLibrary = AtomicBoolean(true)
        val http = client(Interceptor {
            if (it.request().url.encodedPath.startsWith("/sync/")) {
                writes.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            }
            response(it.request(), "{}")
        })
        seed(http)
        ReflectionHelpers.setStaticField(AppGraph::class.java, "httpClient", http)
        val login = requireNotNull(SimklAuthManager.session())
        val verify = { if (!ownsLibrary.get()) throw StaleAccountScopeException() }
        val first = async(Dispatchers.IO) { runCatching { withSimklSession(login, verify) { SimklClient.addToHistory(buildJsonObject {}) } } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                runCatching { withSimklSession(login, verify) { SimklClient.addToHistory(buildJsonObject {}) } }
            }
            assertFalse(queued.isCompleted)
            ownsLibrary.set(false); release.countDown()
            assertTrue(first.await().exceptionOrNull() is StaleAccountScopeException)
            assertTrue(withTimeout(5000) { queued.await() }.exceptionOrNull() is StaleAccountScopeException)
            assertEquals(login, SimklAuthManager.session()); assertEquals(1, writes.get())
        } finally { release.countDown() }
    }

    @Test fun aSupersededNativeEventIsRecheckedAfterWaitingForTheActualPostGate() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val writes = AtomicInteger()
        val eventPending = AtomicBoolean(true)
        val http = client(Interceptor {
            if (it.request().url.encodedPath.startsWith("/sync/")) {
                writes.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            }
            response(it.request(), """{"added":{"shows":0,"episodes":0},"not_found":{"movies":[],"shows":[],"episodes":[]}}""")
        })
        seed(http); ReflectionHelpers.setStaticField(AppGraph::class.java, "httpClient", http)
        val login = requireNotNull(SimklAuthManager.session())
        val first = async(Dispatchers.IO) { withSimklSession(login) { SimklClient.addToHistory(buildJsonObject {}) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                runCatching { withSimklSession(login, verifyRequest = {
                    if (!eventPending.get()) throw StaleAccountScopeException()
                }) { SimklClient.addToHistory(buildJsonObject {}) } }
            }
            assertFalse(queued.isCompleted); eventPending.set(false); release.countDown()
            assertTrue(first.await())
            assertTrue(withTimeout(5000) { queued.await() }.exceptionOrNull() is StaleAccountScopeException)
            assertEquals(login, SimklAuthManager.session()); assertEquals(1, writes.get())
        } finally { release.countDown() }
    }
}
