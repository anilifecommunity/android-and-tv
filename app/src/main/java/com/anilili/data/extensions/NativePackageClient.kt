package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Reviewed metadata for still-unapproved bytes. Closing a candidate removes its staging file. */
internal class NativeCloudStreamCandidate internal constructor(val offer: CloudStreamPluginOffer,
    val staged: NativeExtensionFiles.Staged, val archive: CloudStreamArchive) : Closeable {
    override fun close() = staged.close()
    override fun toString() = "NativeCloudStreamCandidate"
}

/** Anonymous native code staging only. No publication, class loading, consent or registry writes. */
internal class NativePackageClient(private val files: NativeExtensionFiles, private val calls: Call.Factory = anonymousCalls()) {
    suspend fun cloudStream(offer: CloudStreamPluginOffer, requireCurrent: suspend () -> Unit): NativeCloudStreamCandidate {
        var stage: NativeExtensionFiles.Staged? = null
        try {
            return withTimeout(120_000) {
                requireCurrent()
                var target = publicUrl(offer.downloadUrl)
                val visited = hashSetOf<String>()
                for (hop in 0..5) {
                    require(visited.add(target.toString())) { "Native download redirect loop" }
                    requireCurrent(); ensureActive()
                    val current = target
                    val redirect = response(current) { reply ->
                        require(reply.request.url == current) { "Native download response origin changed" }
                        if (reply.code in setOf(301, 302, 303, 307, 308)) {
                            require(hop < 5) { "Native download redirect limit" }
                            // Follow only bounded public HTTPS locations. Never forward credentials or
                            // treat a redirect target as publisher identity. Signed v1 is unchanged.
                            val next = requireNotNull(reply.header("Location")?.let(current::resolve)) { "Invalid native redirect" }
                            publicUrl(next.toString())
                        } else {
                            if (reply.code != 200) throw IOException("Native package download failed")
                            val declared = reply.body.contentLength()
                            require(declared == -1L || declared in 1..MAX_NATIVE_EXTENSION_BYTES) { "Native package byte limit" }
                            stage = files.stageUnreviewed(if (declared >= 1) declared else MAX_NATIVE_EXTENSION_BYTES) { reply.body.byteStream() }
                            require(declared == -1L || stage!!.artifact.bytes == declared) { "Native package size mismatch" }
                            null
                        }
                    }
                    if (redirect != null) { target = redirect; continue }
                    val prepared = requireNotNull(stage)
                    val archive = CloudStreamArchive.inspectStaged(files, prepared)
                    if (offer.declaredVersion != null && offer.declaredVersion >= 0 && archive.pluginVersion != null && archive.pluginVersion >= 0)
                        require(offer.declaredVersion == archive.pluginVersion) { "Native package version differs from its offer" }
                    requireCurrent(); ensureActive()
                    return@withTimeout NativeCloudStreamCandidate(offer, prepared, archive)
                }
                error("Native package redirect limit")
            }
        } catch (failure: Throwable) {
            // Also covers prompt cancellation after the timeout block produced a candidate.
            try { stage?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            // Closing a cancelled socket may throw IOException from the blocking IO thread.
            // Preserve the caller's cancellation instead of failing its parent scope.
            currentCoroutineContext().ensureActive()
            throw failure
        }
    }

    private suspend fun <T> response(url: HttpUrl, read: suspend (Response) -> T): T = coroutineScope {
        val request = Request.Builder().url(url).header("User-Agent", "Anilife Sources").get().build()
        val call = calls.newCall(request)
        // Remains alive through streamed disk staging, so cancellation interrupts a blocked read.
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try { call.awaitResponse().use { read(it) } }
        finally { withContext(NonCancellable) { cancellation.cancelAndJoin() } }
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { pending ->
        pending.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, failure: IOException) {
                if (pending.isActive) pending.resumeWith(Result.failure(IOException("Native package request failed")))
            }
            override fun onResponse(call: Call, response: Response) {
                pending.resume(response, onCancellation = { _, resource, _ -> resource.close() })
            }
        })
    }

    private companion object {
        fun publicUrl(value: String): HttpUrl = requireNotNull(value.toHttpUrlOrNull()) { "Invalid native package URL" }.also(::requireSourceUrl)
        fun anonymousCalls(): Call.Factory = OkHttpClient.Builder().withLegacyTrustAnchors()
            .dns(SourceNetworkGuard(AppDns)).cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build()
    }
}
