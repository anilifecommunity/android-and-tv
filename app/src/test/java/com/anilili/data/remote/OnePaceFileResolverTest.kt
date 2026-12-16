package com.anilili.data.remote

import java.io.IOException
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class OnePaceFileResolverTest {
    private val requests = mutableListOf<Request>()
    private fun resolver(location: String) = OnePaceFileResolver(OkHttpClient.Builder().addInterceptor { chain ->
        requests += chain.request()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Found")
            .header("Location", location).body("".toResponseBody()).build()
    }.build())
    private val file = OnePaceFile(resolution = 1080, href = "/go/orange-town-01?lang=en&res=1080&type=sub")

    @Test fun resolvesThePublishedEpisodeRedirectWithoutRequestingTheFilePageOrVideo() {
        val resolved = resolver("https://pixeldrain.net/u/Jw3EnidT").resolve(file)
        assertEquals("Jw3EnidT", resolved.id)
        assertEquals(1080, resolved.resolution)
        assertEquals(1, requests.size)
        assertEquals("HEAD", requests.single().method)
        assertEquals("onepace.net", requests.single().url.host)
        assertEquals(OnePaceProvider.USER_AGENT, requests.single().header("User-Agent"))
        assertEquals("https://pixeldrain.net/api/file/Jw3EnidT", OnePaceParser.streams(OnePaceFileGroup(files = listOf(resolved))).single().url)
    }

    @Test fun existingFileIdsNeedNoRedirectAndBothPublishedPixeldrainDomainsAreAccepted() {
        val resolver = resolver("https://pixeldrain.com/u/Jw3EnidT")
        assertEquals("Jw3EnidT", resolver.resolve(OnePaceFile("Jw3EnidT", 720)).id)
        assertTrue(requests.isEmpty())
        assertEquals("Jw3EnidT", resolver.resolve(file).id)
    }

    @Test fun redirectsCannotEscapeTheEpisodeAndFilePageAllowlist() {
        for (location in listOf("https://untrusted.example/u/Jw3EnidT", "http://pixeldrain.net/u/Jw3EnidT",
            "https://user@pixeldrain.net/u/Jw3EnidT", "https://pixeldrain.net:444/u/Jw3EnidT",
            "https://pixeldrain.net/l/MAwZejPC", "https://pixeldrain.net/u/Jw3EnidT?token=private", "https://127.0.0.1/u/Jw3EnidT")) {
            requests.clear()
            try { resolver(location).resolve(file); fail("Untrusted redirect accepted") } catch (_: IOException) { }
            assertEquals(1, requests.size)
            assertEquals("onepace.net", requests.single().url.host)
        }
    }

    @Test fun redirectLoopsAreBounded() {
        try { resolver(file.href!!).resolve(file); fail("Loop accepted") } catch (_: IOException) { }
        assertEquals(5, requests.size)
    }
}
