package com.anilili.data.extensions

import com.anilili.data.remote.readCancellable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The registry must atomically commit these bytes/state before exposing the generation. */
data class ExtensionFeedCandidate(val feed: AcceptedExtensionFeed, val envelope: ByteArray)

/** Uses an account-free public transport; source/runtime requests have a separate broker. */
class ExtensionFeedClient internal constructor(transport: OkHttpClient = OkHttpClient()) {
    private val client = transport.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun fetchFeed(trust: ExtensionRepositoryTrust, now: Long, previous: ExtensionFeedState? = null): ExtensionFeedCandidate =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(trust.baseUrl + "manifest.json").header("Cache-Control", "no-cache").get().build()
            val bytes = download(request, MAX_EXTENSION_ENVELOPE_BYTES)
            ExtensionFeedCandidate(ExtensionFeedVerifier.accept(bytes, trust, now, previous), bytes)
        }

    suspend fun fetchArtifact(trust: ExtensionRepositoryTrust, artifact: ExtensionArtifact): ByteArray = withContext(Dispatchers.IO) {
        require(artifact.bytes in 1..MAX_EXTENSION_PAYLOAD_BYTES && EXTENSION_HASH.matches(artifact.sha256))
        val paths = listOf("packages/${artifact.sha256}.js", "licences/${artifact.sha256}.txt", "provenance/${artifact.sha256}.json")
        require(paths.any { artifact.url == trust.baseUrl + it }) { "Unsafe extension artifact URL" }
        val request = Request.Builder().url(artifact.url).get().build()
        download(request, artifact.bytes).also { ExtensionFeedVerifier.verifyArtifact(it, artifact) }
    }

    private suspend fun download(request: Request, limit: Int): ByteArray {
        return client.newCall(request).readCancellable { response -> read(response, request.url.toString(), limit) }
    }

    private fun read(response: Response, expectedUrl: String, limit: Int): ByteArray {
        if (response.code != 200 || response.request.url.toString() != expectedUrl) throw IOException("Extension request was refused or redirected")
        val body = response.body
        if (body.contentLength() > limit) throw IOException("Extension response exceeds byte limit")
        val output = ByteArrayOutputStream()
        body.byteStream().use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > limit) throw IOException("Extension response exceeds byte limit")
            }
        }
        return output.toByteArray()
    }
}
