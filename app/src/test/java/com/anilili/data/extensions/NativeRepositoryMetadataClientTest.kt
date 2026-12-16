package com.anilili.data.extensions

import android.app.Application
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeRepositoryMetadataClientTest {
    private val repo = "https://repository.example/repo.json"
    private val list = "https://catalogue.example/plugins.json"
    private val requested = CopyOnWriteArrayList<Request>()
    private val responses = ConcurrentHashMap<String, (Request) -> Response>()
    private val client = NativeRepositoryMetadataClient(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request(); requested += request
        requireNotNull(responses[request.url.toString()]) { "Unexpected fixture request" }(request)
    }.build())

    private fun response(request: Request, text: String, status: Int = 200): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(status).body(text.toResponseBody()).build()
    private fun manifest() { responses[repo] = { response(it, """{"name":"Fixture","pluginLists":["$list"]}""") } }

    @Test fun nativeMetadataFetchUsesOnlyTheSelectedPublicRepositoryAndList() = runBlocking<Unit> {
        manifest()
        responses[list] = { response(it, """[{"internalName":"FixturePlugin","url":"https://download.example/fixture.cs3","version":7}]""") }
        val repository = client.cloudStreamManifest(repo)
        val offer = client.cloudStreamPlugins(repository, list).single()
        assertEquals("FixturePlugin", offer.internalName); assertEquals(listOf(repo, list), requested.map { it.url.toString() })
        requested.forEach { assertNull(it.header("Authorization")); assertNull(it.header("Cookie")); assertEquals("GET", it.method) }
    }

    @Test fun unrelatedListsAndUnsafeLocationsDoNotStartRequests() = runBlocking<Unit> {
        manifest(); val repository = client.cloudStreamManifest(repo)
        assertTrue(runCatching { client.cloudStreamPlugins(repository, "https://other.example/list.json") }.isFailure)
        assertTrue(runCatching { client.cloudStreamManifest("https://localhost/repo.json") }.isFailure)
        assertTrue(runCatching { client.cloudStreamManifest("https://repository.example/repo.json?token=private") }.isFailure)
        assertEquals(1, requested.size)
    }

    @Test fun redirectsAndRewrittenResponsesAreNotAcceptedAsThisRepository() = runBlocking<Unit> {
        responses[repo] = { response(it, "{}", 302).newBuilder().header("Location", list).build() }
        assertTrue(runCatching { client.cloudStreamManifest(repo) }.isFailure)
        responses[repo] = { response(it.newBuilder().url(list).build(), "{}") }
        assertTrue(runCatching { client.cloudStreamManifest(repo) }.isFailure)
        assertEquals(2, requested.size)
    }

    @Test fun oversizedDeclaredAndChunkedMetadataCloseTheResponse() = runBlocking<Unit> {
        for (declared in listOf(true, false)) {
            var closed = false
            val bytes = Buffer().write(ByteArray(1024 * 1024 + 1))
            val source = object : okio.ForwardingSource(bytes) {
                override fun close() { closed = true; super.close() }
            }.buffer()
            responses[repo] = { request -> Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body(object : ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = if (declared) 1024 * 1024 + 1L else -1L
                    override fun source(): BufferedSource = source
                }).build() }
            assertTrue(runCatching { client.cloudStreamManifest(repo) }.isFailure)
            assertTrue(closed)
        }
    }
}
