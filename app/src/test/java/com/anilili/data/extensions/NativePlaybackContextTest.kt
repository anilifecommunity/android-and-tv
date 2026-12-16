package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import java.io.IOException
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativePlaybackContextTest {
    private var profile = "viewer"
    private val owner = "a".repeat(64)
    private val url = "https://video.example/video.mp4".toHttpUrl()
    private lateinit var preferences: NativeSourcePreferences
    private val transports = mutableListOf<SourceVideoTransport>()
    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        preferences = NativeSourcePreferences(context) { profile }
    }
    @After fun close() { transports.forEach { it.close() }; preferences.pause() }
    private fun source() = SourceVideoSource(url.toString(), "1080p", null, SourceVideoContainer.MP4,
        Headers.Builder().build(), SourceVideoAudio.UNKNOWN, null, emptyList(), null, null)
    private fun transport(packageKey: String = owner, answer: (Request) -> Response): SourceVideoTransport {
        val privateContext = NativePlaybackContext(preferences.open(profile, packageKey))
        val fixture = OkHttpClient.Builder().addInterceptor { answer(it.request()) }.build()
        return SourceVideoTransport(source(), {}, fixture, privateContext).also(transports::add)
    }
    private fun response(request: Request, cookie: String? = null) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(200).message("fixture").apply { cookie?.let { header("Set-Cookie", it) } }.body("media".toResponseBody()).build()

    @Test fun playbackReusesSdkCookiesAfterResolverClosesAndPersistsRotationWithoutReplacingExplicitHeaders() {
        preferences.open(profile, owner).use { context -> NativeSourceNetwork(context).use { resolver ->
            resolver.client.cookieJar.saveFromResponse(url, listOf(Cookie.Builder().name("session").value("first-private-fixture")
                .hostOnlyDomain(url.host).secure().path("/").build()))
        } }
        val observed = mutableListOf<String?>()
        val video = transport { request -> observed += request.header("Cookie"); response(request,
            "session=rotated-private-fixture; Path=/; Secure; HttpOnly") }
        repeat(2) { video.newCall(Request.Builder().url(url).build(), SourceVideoResource.MEDIA).execute().use { assertEquals("media", it.body.string()) } }
        video.newCall(Request.Builder().url(url).build(), SourceVideoResource.SUBTITLES,
            Headers.Builder().add("Cookie", "explicit-subtitle-fixture").build()).execute().close()
        assertEquals(listOf("session=first-private-fixture", "session=rotated-private-fixture", "explicit-subtitle-fixture"), observed)
        video.close()
        preferences.open(profile, owner).use { context -> NativeSourceNetwork(context).use {
            assertEquals("rotated-private-fixture", it.client.cookieJar.loadForRequest(url).single().value)
        } }
        assertFalse(RuntimeEnvironment.getApplication().getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all.toString().contains("rotated-private-fixture"))
    }

    @Test fun packageAndProfileIsolationDoNotBorrowAnotherSourcePlaybackCookies() {
        val seeded = transport { response(it, "session=private-fixture; Path=/; Secure") }
        seeded.newCall(Request.Builder().url(url).build()).execute().close(); seeded.close()
        val otherPackage = transport("b".repeat(64)) { assertNull(it.header("Cookie")); response(it) }
        otherPackage.newCall(Request.Builder().url(url).build()).execute().close(); otherPackage.close()
        profile = "other"
        val otherProfile = transport { assertNull(it.header("Cookie")); response(it) }
        otherProfile.newCall(Request.Builder().url(url).build()).execute().close()
    }

    @Test fun profileRevocationClosesTheActualPlaybackCallAndBufferedBody() {
        val video = transport { response(it) }
        val call = video.newCall(Request.Builder().url(url).build())
        val result = call.execute()
        assertEquals('m'.code.toByte(), result.body.source().readByte())
        preferences.pause()
        assertTrue(call.isCanceled())
        val closed = runCatching { result.body.string() }.exceptionOrNull()
        assertTrue(closed is IOException || closed is IllegalStateException)
        assertTrue(runCatching { video.newCall(Request.Builder().url(url).build()).execute() }.isFailure)
        result.close(); video.close()
    }

    @Test fun streamingUsesMediaBoundsInsteadOfTheSdkMetadataBodyLimit() {
        val size = 9L * 1024 * 1024
        val video = transport { request ->
            val input = object : okio.Source {
                var left = size
                val chunk = ByteArray(64 * 1024)
                override fun timeout() = okio.Timeout.NONE
                override fun close() { left = 0 }
                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                    if (byteCount == 0L) return 0
                    if (left == 0L) return -1
                    val count = minOf(left, byteCount, chunk.size.toLong()).toInt()
                    sink.write(chunk, 0, count); left -= count; return count.toLong()
                }
            }
            val buffered = input.buffer()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength() = size
                    override fun source() = buffered
                }).build()
        }
        video.newCall(Request.Builder().url(url).build(), SourceVideoResource.MEDIA).execute().use { result ->
            val scratch = okio.Buffer(); var total = 0L
            while (true) { val count = result.body.source().read(scratch, 64L * 1024); if (count < 0) break; total += count; scratch.clear() }
            assertEquals(size, total)
        }
    }
}
