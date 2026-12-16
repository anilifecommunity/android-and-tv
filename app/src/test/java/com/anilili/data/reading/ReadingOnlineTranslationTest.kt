package com.anilili.data.reading

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22], manifest = Config.NONE, application = Application::class)
class ReadingOnlineTranslationTest {
    private val clients = mutableListOf<OkHttpClient>()
    private val requests = mutableListOf<Request>()
    private lateinit var credentials: ReadingTranslationCredentials
    @Before fun setup() {
        RuntimeEnvironment.getApplication().getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        credentials = ReadingTranslationCredentials(RuntimeEnvironment.getApplication())
    }
    @After fun stop() { clients.forEach { it.dispatcher.cancelAll(); it.connectionPool.evictAll(); it.dispatcher.executorService.shutdownNow() } }
    private fun service(body: String, code: Int = 200): ReadingOnlineTranslation {
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            synchronized(requests) { requests += chain.request() }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build().also(clients::add)
        return ReadingOnlineTranslation(credentials, client)
    }
    private suspend fun translate(service: ReadingOnlineTranslation, provider: ReadingOnlineTranslationProvider,
        texts: List<String> = listOf("日本語"), consent: Boolean = true, verify: suspend () -> Unit = {}) =
        service.translate(provider, texts, "ja", "en", consent, verify)
    private fun groq(content: String) = buildJsonObject {
        put("choices", buildJsonArray { add(buildJsonObject { put("message", buildJsonObject { put("content", content) }) }) })
    }.toString()

    @Test fun keysAreEncryptedIndependentTrimmedAndRemovableWithoutTouchingLoginSlots() {
        val context = RuntimeEnvironment.getApplication()
        val login = SecureTokenStore(context); login.save("existing-login")
        credentials.save(ReadingOnlineTranslationProvider.GEMINI, "  fixture-gemini-secret  ")
        credentials.save(ReadingOnlineTranslationProvider.GROQ, "fixture-groq-secret")
        val reopened = ReadingTranslationCredentials(context)
        assertEquals("fixture-gemini-secret", reopened.read(ReadingOnlineTranslationProvider.GEMINI))
        assertTrue(reopened.isConfigured(ReadingOnlineTranslationProvider.GROQ))
        val stored = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all
        assertFalse(stored.values.any { it.toString().contains("fixture-gemini-secret") || it.toString().contains("fixture-groq-secret") })
        reopened.remove(ReadingOnlineTranslationProvider.GEMINI)
        assertNull(reopened.read(ReadingOnlineTranslationProvider.GEMINI)); assertEquals("fixture-groq-secret", reopened.read(ReadingOnlineTranslationProvider.GROQ))
        assertEquals("existing-login", login.load()); assertNull(reopened.read(ReadingOnlineTranslationProvider.GOOGLE))
        for ((provider, key) in listOf(ReadingOnlineTranslationProvider.GEMINI to " ", ReadingOnlineTranslationProvider.GROQ to "key\nheader",
            ReadingOnlineTranslationProvider.GOOGLE to "key", ReadingOnlineTranslationProvider.GEMINI to "a".repeat(4097))) {
            try { reopened.save(provider, key); fail("Invalid key stored") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun googleUsesExactTextOnlyParametersAndOrderedSegments() = runBlocking<Unit> {
        val api = service("""[[["Hello ","a"],["world","b"]],null,"ja"]""")
        assertEquals(listOf("Hello world"), translate(api, ReadingOnlineTranslationProvider.GOOGLE))
        val request = requests.single()
        assertEquals("translate.googleapis.com", request.url.host); assertEquals("/translate_a/single", request.url.encodedPath)
        assertEquals(setOf("client", "sl", "tl", "dt", "q"), request.url.queryParameterNames)
        assertEquals("dict-chrome-ex", request.url.queryParameter("client")); assertEquals("日本語", request.url.queryParameter("q"))
        assertEquals("ja", request.url.queryParameter("sl")); assertEquals("en", request.url.queryParameter("tl"))
        assertNull(request.header("Authorization")); assertNull(request.body)
    }

    @Test fun geminiBatchesOnlyTextWithKeyInHeaderAndStructuredResponseContract() = runBlocking<Unit> {
        credentials.save(ReadingOnlineTranslationProvider.GEMINI, "fixture-key")
        val api = service("""{"candidates":[{"content":{"parts":[{"text":"{\"translations\":[\"Hello\",\"Goodbye\"]}"}]}}]}""")
        assertEquals(listOf("Hello", "Goodbye"), translate(api, ReadingOnlineTranslationProvider.GEMINI, listOf("こんにちは", "さようなら")))
        val request = requests.single()
        assertEquals("generativelanguage.googleapis.com", request.url.host)
        assertEquals("/v1beta/models/gemini-3.5-flash-lite:generateContent", request.url.encodedPath)
        assertNull(request.url.encodedQuery); assertEquals("fixture-key", request.header("x-goog-api-key"))
        val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
        val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertTrue(body.getValue("contents").toString().contains("こんにちは"))
        assertEquals("application/json", body.getValue("generationConfig").jsonObject.getValue("responseMimeType").jsonPrimitive.content)
        assertTrue(body.getValue("generationConfig").jsonObject.containsKey("responseJsonSchema"))
        assertFalse(body.toString().contains("filePath")); assertFalse(body.toString().contains("https://")); assertFalse(body.toString().contains("fixture-key"))
    }

    @Test fun groqBatchesInOrderAndUsesBearerHeaderOnly() = runBlocking<Unit> {
        credentials.save(ReadingOnlineTranslationProvider.GROQ, "fixture-key")
        val api = service(groq("""{"translations":["Hello","Thanks"]}"""))
        assertEquals(listOf("Hello", "Thanks"), translate(api, ReadingOnlineTranslationProvider.GROQ, listOf("こんにちは", "ありがとう")))
        val request = requests.single(); assertEquals("https://api.groq.com/openai/v1/chat/completions", request.url.toString())
        assertEquals("Bearer fixture-key", request.header("Authorization"))
        val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
        val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertEquals("openai/gpt-oss-20b", body.getValue("model").jsonPrimitive.content)
        assertEquals("json_object", body.getValue("response_format").jsonObject.getValue("type").jsonPrimitive.content)
        assertTrue(body.getValue("messages").toString().contains("ありがとう"))
    }

    @Test fun consentMissingKeysInvalidInputAndStaleAuthorityNeverMakeRequests() = runBlocking<Unit> {
        val api = service("{}")
        try { translate(api, ReadingOnlineTranslationProvider.GOOGLE, consent = false); fail("No consent") }
        catch (error: ReadingTranslationException) { assertEquals("online_consent_required", error.code) }
        try { translate(api, ReadingOnlineTranslationProvider.GROQ); fail("No key") }
        catch (error: ReadingTranslationException) { assertEquals("missing_api_key", error.code) }
        try { translate(api, ReadingOnlineTranslationProvider.GOOGLE, verify = { error("retired") }); fail("Stale authority") }
        catch (_: IllegalStateException) { }
        try { translate(api, ReadingOnlineTranslationProvider.GOOGLE, listOf("a".repeat(16385))); fail("Unbounded text") }
        catch (_: IllegalArgumentException) { }
        assertTrue(translate(api, ReadingOnlineTranslationProvider.GOOGLE, emptyList(), consent = false).isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test fun malformedCountTypeSizeAndBlockedResponsesCannotBecomeTranslatedText() = runBlocking<Unit> {
        credentials.save(ReadingOnlineTranslationProvider.GROQ, "fixture-key")
        for (body in listOf("not-json", "<html>blocked</html>", groq("{}"), groq("""{"translations":[]}"""),
            groq("""{"translations":[7]}"""), groq(buildJsonObject { put("translations", buildJsonArray { add("a".repeat(32769)) }) }.toString()),
            "a".repeat(1024 * 1024 + 1))) {
            try { translate(service(body), ReadingOnlineTranslationProvider.GROQ); fail("Invalid response accepted") }
            catch (error: ReadingTranslationException) { assertEquals("invalid_translation_response", error.code); assertNull(error.cause) }
        }
        for (body in listOf("[]", "[[]]", "[[[null]]]", "[[[7]]]")) {
            try { translate(service(body), ReadingOnlineTranslationProvider.GOOGLE); fail("Invalid Google response") }
            catch (error: ReadingTranslationException) { assertEquals("invalid_translation_response", error.code) }
        }
    }

    @Test fun providerErrorsNeverExposeResponseTextKeysOrRequestLocators() = runBlocking<Unit> {
        credentials.save(ReadingOnlineTranslationProvider.GEMINI, "fixture-private-key")
        for ((status, code) in listOf(401 to "invalid_api_key", 403 to "invalid_api_key", 402 to "provider_rate_limited",
            429 to "provider_rate_limited", 503 to "provider_unavailable", 302 to "provider_unavailable")) {
            try { translate(service("Rejected 日本語 with fixture-private-key", status), ReadingOnlineTranslationProvider.GEMINI); fail("Error accepted") }
            catch (error: ReadingTranslationException) {
                assertEquals(code, error.code); assertNull(error.cause)
                assertFalse(error.toString().contains("日本語")); assertFalse(error.toString().contains("fixture-private-key"))
                assertFalse(error.toString().contains("https://"))
            }
        }
    }

    @Test fun cancellationClosesTheActualHttpCallAndRetirementCannotPublishAResponse() = runBlocking<Unit> {
        val server = MockWebServer(); server.start()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url("/translation")).build())
        }.build().also(clients::add)
        val api = ReadingOnlineTranslation(credentials, client)
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = async { translate(api, ReadingOnlineTranslationProvider.GOOGLE) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
            job.cancelAndJoin()
            withTimeout(5000) { while (client.dispatcher.runningCallsCount() != 0) delay(10) }
            var verifies = 0
            server.enqueue(MockResponse().setBody("""[[["Hello","a"]]]"""))
            try { translate(api, ReadingOnlineTranslationProvider.GOOGLE, verify = { verifies++; check(verifies < 4) { "retired" } }); fail("Retired response published") }
            catch (_: IllegalStateException) { }
            assertEquals(4, verifies)
        } finally { server.shutdown() }
    }
}
