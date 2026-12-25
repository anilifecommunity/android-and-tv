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

    private val releaseAsset = "https://release-assets.githubusercontent.com/github-production-release-asset/1429116396/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee?token=fixture"
    private fun redirect(from: String, to: String) {
        responses[from] = { response(it, "", 302).newBuilder().header("Location", to).build() }
    }

    @Test fun optionalAnimeDirectoryUsesExplicitMetadataReviewWithoutDownloadingCode() = runBlocking<Unit> {
        val url = videoRepositoryDirectory.single { it.name == "AnimesFHD" }.url
        val base = "https://raw.githubusercontent.com/animesfhd/cloudstream-extensions/main/builds"
        assertEquals("$base/repo.json", url)
        assertTrue(requested.isEmpty())
        responses[url] = { response(it, """{"manifestVersion":1,"name":"AnimesFHD","pluginLists":["$base/plugins.json"]}""") }
        responses["$base/plugins.json"] = { response(it, """[{"internalName":"AnimesFHD","language":"pt-br","version":2,
            "tvTypes":["Anime","AnimeMovie"],"url":"$base/AnimesFHD.cs3"}]""") }
        val repository = client.cloudStreamManifest(url)
        assertEquals(listOf(url), requested.map { it.url.toString() })
        val offer = client.cloudStreamPlugins(repository, repository.pluginLists.single()).single()
        assertEquals("pt-br", offer.language)
        assertEquals(listOf("Anime", "AnimeMovie"), offer.tvTypes)
        assertEquals(listOf(url, "$base/plugins.json"), requested.map { it.url.toString() })
    }

    @Test fun stableReplayMetadataUsesOneAnonymousHopAndKeepsOriginalOfferIdentity() = runBlocking<Unit> {
        val manifest = videoRepositoryDirectory.single { it.url == REPLAY_MANIFEST }.url
        val listAsset = releaseAsset.replace("aaaaaaaa", "bbbbbbbb")
        redirect(manifest, releaseAsset)
        redirect(REPLAY_LIST, listAsset)
        responses[releaseAsset] = { response(it, """{"manifestVersion":1,"pluginLists":["$REPLAY_LIST"]}""") }
        responses[listAsset] = { response(it, """[{"internalName":"TV5MONDEPlus","version":49,"tvTypes":["TvSeries","Movie"],
            "language":"fr","url":"https://download.example/TV5MONDEPlus.cs3"}]""") }
        val repository = client.cloudStreamManifest(manifest)
        val offer = client.cloudStreamPlugins(repository, repository.pluginLists.single()).single()
        assertEquals(manifest, offer.repositoryUrl)
        assertEquals(REPLAY_LIST, offer.listUrl)
        assertEquals(cloudStreamPackageKey(manifest, "TV5MONDEPlus"), offer.packageKey)
        assertEquals(listOf(manifest, releaseAsset, REPLAY_LIST, listAsset), requested.map { it.url.toString() })
        requested.forEach { assertNull(it.header("Authorization")); assertNull(it.header("Cookie")); assertNull(it.header("Referer")) }
    }

    @Test fun replayRedirectGrantIsBoundToRepositoryHostAssetPathAndOneHop() = runBlocking<Unit> {
        for (target in listOf(releaseAsset.replace("https:", "http:"), releaseAsset.replace("1429116396", "123"),
            releaseAsset.replace(".com/", ".com.example/"), releaseAsset.replace(".com/", ".com:444/"),
            releaseAsset.replace("aaaaaaaa", "other"), "$releaseAsset#fragment")) {
            requested.clear()
            redirect(REPLAY_MANIFEST, target)
            assertTrue(runCatching { client.cloudStreamManifest(REPLAY_MANIFEST) }.isFailure)
            assertEquals(listOf(REPLAY_MANIFEST), requested.map { it.url.toString() })
        }
        requested.clear()
        redirect(REPLAY_MANIFEST, releaseAsset)
        redirect(releaseAsset, releaseAsset.replace("aaaaaaaa", "bbbbbbbb"))
        assertTrue(runCatching { client.cloudStreamManifest(REPLAY_MANIFEST) }.isFailure)
        assertEquals(listOf(REPLAY_MANIFEST, releaseAsset), requested.map { it.url.toString() })

        requested.clear()
        responses[repo] = { response(it, """{"pluginLists":["$REPLAY_LIST"]}""") }
        redirect(REPLAY_LIST, releaseAsset)
        assertTrue(runCatching { client.cloudStreamPlugins(client.cloudStreamManifest(repo), REPLAY_LIST) }.isFailure)
        assertEquals(listOf(repo, REPLAY_LIST), requested.map { it.url.toString() })
    }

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

    @Test fun comicsCataloguesUseAnonymousBoundedTransportWithoutFetchingCodeOrSourceSites() = runBlocking<Unit> {
        val index = "https://repository.example/index.json"
        responses[index] = { response(it, """[{"name":"Fixture","pkg":"example.extension.fixture","apk":"fixture.apk","version":"1.4.1","code":1,"nsfw":0,"sources":[{"id":"9124545289113350724","name":"Fixture","lang":"en"}]}]""") }
        val offer = client.mihonCatalog(index).offers.single()
        assertEquals("9124545289113350724", offer.sources.single().id)
        assertEquals(listOf(index), requested.map { it.url.toString() })
        assertNull(requested.single().header("Authorization")); assertNull(requested.single().header("Cookie"))
        assertTrue(runCatching { client.mihonCatalog("https://localhost/index.json") }.isFailure)
        assertEquals(1, requested.size)
        responses[index] = { response(it, "[]", 302).newBuilder().header("Location", list).build() }
        assertTrue(runCatching { client.mihonCatalog(index) }.isFailure)
    }

    @Test fun redirectsAndRewrittenResponsesAreNotAcceptedAsThisRepository() = runBlocking<Unit> {
        responses[repo] = { response(it, "{}", 302).newBuilder().header("Location", list).build() }
        assertTrue(runCatching { client.cloudStreamManifest(repo) }.isFailure)
        responses[repo] = { response(it.newBuilder().url(list).build(), "{}") }
        assertTrue(runCatching { client.cloudStreamManifest(repo) }.isFailure)
        assertEquals(2, requested.size)
    }

    @Test fun oversizedDeclaredAndChunkedMetadataCloseTheResponse() = runBlocking<Unit> {
        for (comics in listOf(false, true)) for (declared in listOf(true, false)) {
            val limit = if (comics) MihonRepositoryFormat.MAX_METADATA else 1024 * 1024
            var closed = false
            val bytes = Buffer().write(ByteArray(limit + 1))
            val source = object : okio.ForwardingSource(bytes) {
                override fun close() { closed = true; super.close() }
            }.buffer()
            responses[repo] = { request -> Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body(object : ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = if (declared) limit + 1L else -1L
                    override fun source(): BufferedSource = source
                }).build() }
            assertTrue(runCatching { if (comics) client.mihonCatalog(repo) else client.cloudStreamManifest(repo) }.isFailure)
            assertTrue(closed)
        }
    }
}
