package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

/** Exact signed-feed package bytes, real JNI/broker, synthetic documents and no live content. */
class OfficialQuickJsSourcesTest {
    private fun resource(name: String): ByteArray = javaClass.classLoader!!
        .getResourceAsStream("extension-contract/$name")!!.use { it.readBytes() }

    private suspend fun withSource(id: String, documents: Map<String, String>, block: suspend (QuickJsSourceSession, ExtensionPackage) -> Unit) {
        val envelope = Json.parseToJsonElement(resource("official-feed-sequence-3.json").toString(Charsets.UTF_8)).jsonObject
        val feed = Json.parseToJsonElement(Base64.getUrlDecoder().decode(envelope.getValue("payload").jsonPrimitive.content).toString(Charsets.UTF_8)).jsonObject
        val entry = feed.getValue("packages").jsonArray.map { it.jsonObject }.single { it["sourceId"] == JsonPrimitive(id) }
        fun artifact(value: JsonElement): ExtensionArtifact = value.jsonObject.let {
            ExtensionArtifact(it.getValue("url").jsonPrimitive.content, it.getValue("bytes").jsonPrimitive.int, it.getValue("sha256").jsonPrimitive.content)
        }
        fun strings(key: String) = entry.getValue(key).jsonArray.map { it.jsonPrimitive.content }
        val licence = entry.getValue("licence").jsonObject
        val source = ExtensionPackage(id, entry.getValue("name").jsonPrimitive.content, entry.getValue("version").jsonPrimitive.content,
            entry.getValue("versionCode").jsonPrimitive.long, entry.getValue("hostApi").jsonPrimitive.long,
            entry.getValue("minAppVersionCode").jsonPrimitive.long, entry.getValue("minAndroidApi").jsonPrimitive.int,
            strings("abis").toSet(), strings("capabilities").toSet(), strings("contentKinds").map(MediaKind::valueOf).toSet(),
            strings("humanLanguages"), entry.getValue("visibility").jsonPrimitive.content, artifact(entry.getValue("package")),
            licence.getValue("id").jsonPrimitive.content, artifact(licence.getValue("artifact")), artifact(entry.getValue("provenance")),
            entry.getValue("sourceRevision").jsonPrimitive.content, extensionSha256(entry.toString().toByteArray()))
        assertEquals(ExtensionCompatibility.APP_VERSION, source.compatibility(6, 22, "arm64-v8a"))
        assertNull(source.compatibility(7, 22, "arm64-v8a"))
        ExtensionFeedVerifier.verifyArtifact(resource("official-sources-LICENSE.txt"), source.licence)
        val server = MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = documents[request.path!!.substringBefore('?')]
                    ?.let { MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(it) }
                    ?: MockResponse().setResponseCode(404)
            }
            start()
        }
        val site = if (id == "gutenberg") "www.gutenberg.org" else "mangapill.com"
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            check(original.url.host == site)
            check(original.header("Referer") == "https://$site/")
            val target = server.url(original.url.encodedPath + (original.url.encodedQuery?.let { "?$it" } ?: ""))
                .newBuilder().host("127.0.0.1").build()
            chain.proceed(original.newBuilder().url(target).build()).newBuilder().request(original).build()
        }.build()
        val host = QuickJsHostBroker(id, SourceHttpBroker(transport))
        val runtime = QuickJsSourceSession(source, resource("official-$id.js"),
            File("src/main/assets/extensions/predecessor-bootstrap.js").readText(), host = host)
        try {
            assertEquals(JsonPrimitive(source.version), runtime.call(SourceMethod.INFO).jsonObject["version"])
            block(runtime, source)
            assertTrue(server.requestCount > 0)
        } finally { runtime.close(); server.shutdown() }
    }

    @Test fun publishedNovelPackageSearchDetailChaptersAndTextRunOnNativeEngine() = runBlocking {
        val bookUrl = "https://www.gutenberg.org/ebooks/123"
        withSource("gutenberg", mapOf(
            "/ebooks/search/" to """<li class="booklink"><a href="/ebooks/123"><span class="title">Fixture Book</span><span class="subtitle">Fixture Author</span></a></li>""",
            "/ebooks/123" to """<table><td itemprop="headline">Fixture Book</td></table><a itemprop="creator">Fixture Author</a>""",
            "/cache/epub/123/pg123-images.html" to "<html><body>Leading<h2>Fixture chapter</h2><p>Only synthetic text &amp;lt;script&amp;gt; &lt;literal&gt; 😀.</p><ScRiPt>privateScript()</SCRIPT ><style>privateStyle{}</style ><p>Final<br>line.</p></body></html>",
        )) { runtime, source ->
            val origin = SourceCatalogOrigin(ExtensionRepositoryTrust.Official.baseUrl, source)
            val found = runtime.call(SourceMethod.SEARCH, buildJsonArray { add("fixture"); add(1) }).jsonArray.single().jsonObject
            val typed = decodeSourceMediaPage(origin, JsonArray(listOf(found))).items.single()
            assertEquals(MediaKind.NOVEL, typed.ref.kind)
            assertEquals(JsonPrimitive("Fixture Book"), found["title"])
            assertEquals(JsonPrimitive("novel"), found["type"])
            val detail = runtime.call(SourceMethod.DETAIL, buildJsonArray { add(bookUrl) }).jsonObject
            val typedDetail = decodeSourceMediaDetail(origin, detail, typed.ref)
            assertEquals("Fixture Author", typedDetail.author)
            assertEquals(JsonPrimitive("Fixture Author"), detail["author"])
            val chapters = runtime.call(SourceMethod.CHAPTERS, buildJsonArray { add(bookUrl) }).jsonArray
            assertEquals(detail["chapters"], chapters)
            assertEquals(1, chapters.size)
            assertEquals(typedDetail.units!!.map { it.ref }, decodeSourceMediaUnits(origin, typed.ref, chapters).map { it.ref })
            val content = runtime.call(SourceMethod.TEXT, buildJsonArray { add(chapters.single().jsonObject.getValue("url")) }).jsonObject
            assertEquals(JsonPrimitive("Leading\n\nFixture chapter\n\nOnly synthetic text &lt;script&gt; <literal> 😀.\n\nFinal\nline."), content["text"])
            assertEquals(JsonPrimitive(""), content["nextUrl"])
            assertEquals(content.getValue("text").jsonPrimitive.content, decodeSourceChapterText(content).text)
            assertTrue(runtime.call(SourceMethod.SETTINGS).jsonArray.isNotEmpty())
        }
    }

    @Test fun publishedMangaPackagePreservesChapterOrderingPageUrlsAndHeaders() = runBlocking {
        val mangaUrl = "https://mangapill.com/manga/1/fixture"
        val chapterUrl = "https://mangapill.com/chapters/1-1000/fixture"
        val detail = """<h1>Fixture Manga</h1><img class="rounded cover" src="https://images.example/cover.jpg"><p class="text-sm">Synthetic description.</p><a href="/chapters/1-1000/fixture"><div>Chapter 1</div></a>"""
        withSource("mangapill", mapOf(
            "/search" to """<a href="/manga/1/fixture"><figure><img src="https://images.example/cover.jpg"></figure></a><a href="/manga/1/fixture"><div class="line-clamp-2">Fixture Manga</div></a>""",
            "/manga/1/fixture" to detail,
            "/chapters/1-1000/fixture" to """<img class="js-page" data-src="https://images.example/page-1.jpg"><img class="js-page" data-src="https://images.example/page-2.jpg">""",
        )) { runtime, source ->
            val origin = SourceCatalogOrigin(ExtensionRepositoryTrust.Official.baseUrl, source)
            val found = runtime.call(SourceMethod.SEARCH, buildJsonArray { add("fixture"); add(1) }).jsonArray.single().jsonObject
            val typed = decodeSourceMediaPage(origin, JsonArray(listOf(found))).items.single()
            assertEquals(MediaKind.MANGA, typed.ref.kind)
            assertEquals(JsonPrimitive("Fixture Manga"), found["title"])
            val result = runtime.call(SourceMethod.DETAIL, buildJsonArray { add(mangaUrl) }).jsonObject
            val typedDetail = decodeSourceMediaDetail(origin, result, typed.ref)
            assertEquals(JsonPrimitive("manga"), result["type"])
            val chapters = runtime.call(SourceMethod.CHAPTERS, buildJsonArray { add(mangaUrl) }).jsonArray
            assertEquals(result["chapters"], chapters)
            assertEquals(JsonPrimitive(chapterUrl), chapters.single().jsonObject["url"])
            assertEquals(typedDetail.units!!.single().ref, decodeSourceMediaUnits(origin, typed.ref, chapters).single().ref)
            val pages = runtime.call(SourceMethod.PAGES, buildJsonArray { add(chapterUrl) }).jsonArray
            assertEquals(listOf("https://images.example/page-1.jpg", "https://images.example/page-2.jpg"), pages.map { it.jsonObject.getValue("url").jsonPrimitive.content })
            assertEquals(listOf(0, 1), pages.map { it.jsonObject.getValue("index").jsonPrimitive.int })
            assertTrue(pages.all { it.jsonObject.getValue("headers").jsonObject["Referer"] == JsonPrimitive("https://mangapill.com/") })
            assertEquals(listOf("https://images.example/page-1.jpg", "https://images.example/page-2.jpg"), decodeSourcePages(pages).map { it.url })
            try { runtime.call(SourceMethod.SETTINGS); fail("Undeclared settings") } catch (_: SourceMethodUnavailable) { }
        }
    }
}
