package com.anilili.data.remote

import android.app.Application
import com.anilili.data.cache.AppCache
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class OnePaceProviderTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private lateinit var cache: AppCache
    private val requests = mutableListOf<Request>()
    private val flight = """0:{"timeline":{"segments":[{"slug":"orange-town","parts":[{"slug":"orange-town-01","part":1,"fileGroups":[{"sub":"en","dub":"ja","items":[{"href":"/go/orange-town-01?lang=en&type=sub&res=1080","resolution":1080}]}]}]}]}}"""
    @Before fun open() = runBlocking<Unit> {
        cache = AppCache(RuntimeEnvironment.getApplication(), json)
        cache.clearAll()
    }
    @After fun close() = runBlocking<Unit> { cache.clearAll() }
    private fun provider(body: String): OnePaceProvider {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture").apply {
                if (request.url.encodedPath == "/en/watch") code(200).body(body.toResponseBody())
                else if (request.url.queryParameter("res") == "480") code(404).body("".toResponseBody())
                else code(302).header("Location", "https://pixeldrain.net/u/Jw3EnidT").body("".toResponseBody())
            }.build()
        }.build()
        return OnePaceProvider(client, json, cache)
    }

    @Test fun currentWatchPageToNativeSourceWorksForFlightAndCachedHtml() = runBlocking<Unit> {
        for (body in listOf(flight, "<!DOCTYPE html><script>self.__next_f.push([1,${JsonPrimitive(flight)}])</script>")) {
            requests.clear()
            val provider = provider(body)
            assertEquals("orange-town-01", provider.catalogue(force = true).single().slug)
            val streams = provider.sources("sub", 1).streams
            assertEquals("https://pixeldrain.net/api/file/Jw3EnidT", streams.single().url)
            assertEquals(1080, streams.single().height)
            assertEquals(2, requests.size)
            assertEquals("1", requests.first().header("RSC"))
            assertEquals("anilife", requests.first().url.queryParameter("_rsc"))
            assertEquals("HEAD", requests.last().method)
        }
    }

    @Test fun oversizedAndNonCatalogueResponsesCannotReplaceTheCachedCatalogue() = runBlocking<Unit> {
        val good = provider(flight).catalogue(force = true)
        for (body in listOf("x".repeat(8 * 1024 * 1024 + 1), "<html>No catalogue</html>")) {
            assertEquals(good, provider(body).catalogue(force = true))
            cache.clearAll()
            try { provider(body).catalogue(force = true); fail("Invalid catalogue accepted") }
            catch (_: IOException) { }
            catch (_: IllegalStateException) { }
            assertEquals(good, provider(flight).catalogue(force = true))
        }
    }

    @Test fun anUnavailableRenditionDoesNotDiscardThePlayableQuality() = runBlocking<Unit> {
        val body = flight.replace("\"items\":[", "\"items\":[{\"href\":\"/go/orange-town-01?lang=en&type=sub&res=480\",\"resolution\":480},")
        val provider = provider(body)
        provider.catalogue(force = true)
        assertEquals(listOf(1080), provider.sources("sub", 1).streams.map { it.height })
        assertEquals(3, requests.size)
    }
}
