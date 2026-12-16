package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import com.anilili.data.remote.readCancellable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Public metadata transport only. The default owns no app account/cookies and checks public DNS
 * on actual connections. Injected factories are trusted test routing, never an account client.
 * Registry refresh/CAS/cache and native code download/approval remain separate owners.
 */
internal class NativeRepositoryMetadataClient(private val calls: Call.Factory = anonymousCalls()) {
    suspend fun cloudStreamManifest(address: String): CloudStreamRepositoryManifest {
        val url = CloudStreamRepositoryFormat.repositoryUrl(address)
        return CloudStreamRepositoryFormat.manifest(url, read(url))
    }

    suspend fun cloudStreamPlugins(repository: CloudStreamRepositoryManifest, address: String): List<CloudStreamPluginOffer> {
        val url = CloudStreamRepositoryFormat.repositoryUrl(address)
        require(url in repository.pluginLists) { "Plugin list is not part of this repository" }
        return CloudStreamRepositoryFormat.plugins(repository, url, read(url))
    }

    private suspend fun read(url: String): ByteArray {
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache").header("User-Agent", "Anilife Sources").get().build()
        return calls.newCall(request).readCancellable { response ->
            if (response.code != 200 || response.request.url != request.url) throw IOException("Native repository request was refused or redirected")
            val body = response.body
            if (body.contentLength() > MAX_BYTES) throw IOException("Native repository metadata byte limit")
            val output = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES - output.size() + 1))
                    if (count == -1) break
                    if (count <= 0 || count > MAX_BYTES - output.size()) throw IOException("Native repository metadata byte limit")
                    output.write(buffer, 0, count)
                }
            }
            output.toByteArray()
        }
    }

    private companion object {
        const val MAX_BYTES = 1024 * 1024
        fun anonymousCalls(): Call.Factory = OkHttpClient.Builder().withLegacyTrustAnchors()
            .dns(SourceNetworkGuard(AppDns)).cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS).build()
    }
}
