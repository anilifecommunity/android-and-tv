package com.anilili.data.auth

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.anilili.BuildConfig
import com.anilili.diagnostics.DiagnosticsLog
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
internal data class MalTokens(
    val accessToken: String,
    val refreshToken: String,
    /** Epoch millis when the access token stops being usable. */
    val expiresAtMs: Long,
    /** Device login identity survives access/refresh token rotation in this encrypted record. */
    val sessionId: String = "",
)

@Serializable
private data class MalPendingAuth(val state: String, val verifier: String)

/**
 * MyAnimeList OAuth (Authorization Code + PKCE, `plain` — the only method MAL supports).
 * The login WebView intercepts the registered callback, then [exchangeCode] trades the code for
 * tokens. MAL is a public client for Android apps, so there is no client secret. Access tokens
 * expire and refresh tokens rotate on every refresh, so [freshAccessToken] must be used before
 * each API call.
 */
object MalAuthManager {
    val CLIENT_ID: String get() = BuildConfig.MAL_CLIENT_ID
    private val REDIRECT_URI: String get() = BuildConfig.MAL_REDIRECT_URI
    private const val AUTHORIZE_ENDPOINT = "https://myanimelist.net/v1/oauth2/authorize"
    private const val TOKEN_ENDPOINT = "https://myanimelist.net/v1/oauth2/token"

    /** Refresh this long before the reported expiry so in-flight calls never race it. */
    private const val EXPIRY_MARGIN_MS = 5L * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var tokenStore: SecureTokenStore
    private lateinit var pendingStore: SecureTokenStore
    private var httpClient: OkHttpClient? = null
    private val refreshMutex = Mutex()
    private var generation = 0L

    private val _tokens = MutableStateFlow<MalTokens?>(null)
    internal val tokens = _tokens.asStateFlow()

    /** UI-observable login state (token value itself stays internal). */
    val loggedIn = MutableStateFlow(false)

    @Synchronized
    fun init(context: Context, client: OkHttpClient) {
        tokenStore = SecureTokenStore(context.applicationContext, SecureTokenStore.KEY_MAL_TOKENS)
        pendingStore = SecureTokenStore(context.applicationContext, SecureTokenStore.KEY_MAL_PENDING_AUTH)
        httpClient = client
        val loaded = tokenStore.load()?.let { raw ->
            runCatching { json.decodeFromString(MalTokens.serializer(), raw) }.getOrNull()
        }
        val migrated = loaded?.let { if (it.sessionId.isBlank()) it.copy(sessionId = java.util.UUID.randomUUID().toString()) else it }
        if (migrated != loaded) tokenStore.save(json.encodeToString(MalTokens.serializer(), requireNotNull(migrated)))
        generation++
        _tokens.value = migrated
        loggedIn.value = _tokens.value != null
    }

    val isLoggedIn: Boolean get() = _tokens.value != null
    @Synchronized
    internal fun session(): TrackerSession? = _tokens.value?.let {
        TrackerSession(AccountService.MAL, trackerSessionKey(it.sessionId), generation)
    }

    @Synchronized
    private fun tokenSnapshot(): Pair<Long, MalTokens?> = generation to _tokens.value
    val isConfigured: Boolean get() = CLIENT_ID.isNotBlank() && REDIRECT_URI.isNotBlank()

    fun authorizeUrl(): String {
        check(isConfigured) { "MyAnimeList is not configured for this Anilife build." }
        val state = randomUrlSafe(24)
        // PKCE `plain`: the verifier IS the challenge. 32 random bytes → 43-char base64url,
        // inside MAL's required 43–128 length window.
        val verifier = randomUrlSafe(32)
        pendingStore.save(json.encodeToString(MalPendingAuth.serializer(), MalPendingAuth(state, verifier)))
        return Uri.parse(AUTHORIZE_ENDPOINT).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", verifier)
            .appendQueryParameter("code_challenge_method", "plain")
            .build()
            .toString()
    }

    /** True for an exact MAL callback carrying an authorization code. */
    fun isRedirect(url: String): Boolean {
        return oauthCallbackParameters(url, OAuthService.MAL) != null
    }

    fun extractCode(url: String): String? {
        return codeFrom(url, pendingAuthorization()?.state ?: return null)
    }

    /** PKCE material for a pairing, generated by the television that will use it. */
    fun newPkceVerifier(): String = randomUrlSafe(32)

    fun newOAuthState(): String = randomUrlSafe(24)

    /**
     * An authorization run on the phone on behalf of a *paired television*, using the verifier the
     * television generated. Under `plain` — the only method MAL supports — the challenge is that
     * verifier, so this is not secret from the phone; the point is that the television performs
     * the exchange and ends up with a token pair of its own. MAL rotates refresh tokens, and two
     * devices sharing one pair would log each other out.
     */
    fun pairingAuthorizeUrl(state: String, challenge: String): String =
        Uri.parse(AUTHORIZE_ENDPOINT).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "plain")
            .build()
            .toString()

    fun extractPairingCode(url: String, state: String): String? = codeFrom(url, state)

    /** Trades the authorization code for the first token pair; throws on failure. */
    suspend fun exchangeCode(code: String) {
        val pending = requireNotNull(pendingAuthorization()) { "No MAL login in progress" }
        exchangeCodeWithVerifier(code, pending.verifier)
        pendingStore.clear()
    }

    /**
     * The same exchange, with a verifier supplied by the caller — the path a television takes for
     * a code its phone obtained on its behalf.
     */
    suspend fun exchangeCodeWithVerifier(code: String, verifier: String) {
        val origin = tokenSnapshot().first
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("client_id", CLIENT_ID)
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", REDIRECT_URI)
                .add("code_verifier", verifier)
                .build()
            val fresh = requestTokens(body)
            currentCoroutineContext().ensureActive()
            store(fresh, origin, newSession = true)
            DiagnosticsLog.event("MAL login: token exchange succeeded")
        }
    }

    private fun codeFrom(url: String, expectedState: String): String? {
        return validatedOAuthResult(url, OAuthService.MAL, expectedState, "code")
    }

    /**
     * A currently valid access token, refreshing (and rotating the refresh token) if the stored
     * one is within [EXPIRY_MARGIN_MS] of expiry. Null when not logged in; on a failed refresh
     * with an expired access token the session is cleared (MAL refresh tokens do die).
     */
    suspend fun freshAccessToken(): String? {
        val current = tokenSnapshot().second ?: return null
        val now = System.currentTimeMillis()
        if (now < current.expiresAtMs - EXPIRY_MARGIN_MS) return current.accessToken
        return refreshMutex.withLock {
            val (origin, held) = tokenSnapshot()
            val latest = held ?: return@withLock null
            if (System.currentTimeMillis() < latest.expiresAtMs - EXPIRY_MARGIN_MS) {
                return@withLock latest.accessToken
            }
            withContext(Dispatchers.IO) {
                val body = FormBody.Builder()
                    .add("client_id", CLIENT_ID)
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", latest.refreshToken)
                    .build()
                runCatching { requestTokens(body) }
                    .onSuccess { store(it.copy(sessionId = latest.sessionId), origin, newSession = false) }
                    .onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException || error is com.anilili.data.storage.StaleAccountScopeException) throw error
                        DiagnosticsLog.throwable("MAL token refresh failed", error)
                        // Only drop the session when the old access token is truly dead;
                        // a transient network failure keeps the session for a later retry.
                        if (System.currentTimeMillis() >= latest.expiresAtMs) logoutIfCurrent(origin)
                    }
                val after = tokenSnapshot()
                if (after.first != origin) throw com.anilili.data.storage.StaleAccountScopeException()
                after.second?.accessToken
            }
        }
    }

    @Synchronized
    fun logout() {
        tokenStore.clear()
        pendingStore.clear()
        _tokens.value = null
        generation++
        loggedIn.value = false
    }

    fun cancelPendingAuthorization() = pendingStore.clear()

    private fun pendingAuthorization(): MalPendingAuth? = pendingStore.load()?.let { raw ->
        runCatching { json.decodeFromString(MalPendingAuth.serializer(), raw) }.getOrNull()
    }

    private fun requestTokens(body: FormBody): MalTokens {
        val client = requireNotNull(httpClient) { "MalAuthManager not initialised" }
        val request = Request.Builder().url(TOKEN_ENDPOINT).post(body).build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("MAL token endpoint HTTP ${response.code}: ${text.take(200)}")
            val parsed = json.decodeFromString(MalTokenResponse.serializer(), text)
            return MalTokens(
                accessToken = parsed.accessToken,
                refreshToken = parsed.refreshToken,
                expiresAtMs = System.currentTimeMillis() + parsed.expiresIn * 1000,
            )
        }
    }

    @Synchronized
    private fun logoutIfCurrent(origin: Long) { if (generation == origin) logout() }

    @Synchronized
    private fun store(fresh: MalTokens, origin: Long, newSession: Boolean) {
        if (generation != origin) throw com.anilili.data.storage.StaleAccountScopeException()
        val stored = if (newSession || fresh.sessionId.isBlank()) fresh.copy(sessionId = java.util.UUID.randomUUID().toString()) else fresh
        tokenStore.save(json.encodeToString(MalTokens.serializer(), stored))
        if (newSession) generation++
        _tokens.value = stored
        loggedIn.value = true
    }

    private fun randomUrlSafe(bytes: Int): String = ByteArray(bytes)
        .also(SecureRandom()::nextBytes)
        .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }
}

@Serializable
private data class MalTokenResponse(
    @kotlinx.serialization.SerialName("access_token") val accessToken: String,
    @kotlinx.serialization.SerialName("refresh_token") val refreshToken: String,
    @kotlinx.serialization.SerialName("expires_in") val expiresIn: Long = 3600,
)
