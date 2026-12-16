package com.anilili.playback

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.*
import com.anilili.data.extensions.*
import java.util.UUID
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceLicenseDrmTest {
    private val license = "https://license.example/keys?token=private-fixture"
    private fun metadata(uuid: UUID = C.WIDEVINE_UUID) = SourceLicenseDrm.fromNative(uuid, license,
        mapOf("Authorization" to "license-private-fixture"), mapOf("customData" to "private-parameter"))
    private fun source(drm: SourceVideoDrm) = SourceVideoSource("https://video.example/manifest.mpd", null, null, SourceVideoContainer.DASH,
        Headers.Builder().add("Cookie", "media-private-fixture").build(), SourceVideoAudio.UNKNOWN, null, emptyList(), null, null, drm)
    private fun response(request: Request, body: ByteArray = "license-fixture".toByteArray(), code: Int = 200, location: String? = null) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { location?.let { header("Location", it) } }.body(body.toResponseBody()).build()

    @Test fun supportedLicenseSchemesUseExactTypedEndpointHeadersBodyAndCurrentAuthority() {
        for ((uuid, contentType) in listOf(C.WIDEVINE_UUID to "application/octet-stream", C.CLEARKEY_UUID to "application/json", C.PLAYREADY_UUID to "text/xml")) {
            var valid = true; var calls = 0
            val drm = metadata(uuid)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls++; val request = chain.request()
                assertEquals(license, request.url.toString()); assertEquals("POST", request.method)
                assertEquals("license-private-fixture", request.header("Authorization")); assertNull(request.header("Cookie"))
                assertEquals(contentType, request.header("Content-Type"))
                assertEquals(uuid == C.PLAYREADY_UUID, request.header("SOAPAction") != null)
                val buffer = Buffer(); request.body!!.writeTo(buffer); assertEquals("challenge-fixture", buffer.readUtf8())
                assertEquals(SourceVideoResource.DRM, request.tag(SourceVideoResource::class.java))
                response(request)
            }.build()
            SourceVideoTransport(source(drm), { check(valid) }, client).use { transport ->
                val callback = sourceDrmCallback(transport, "http://127.0.0.1/opaque-fixture")
                val request = ExoMediaDrm.KeyRequest("challenge-fixture".toByteArray(), "https://unapproved.example/key?secret=private")
                assertEquals("license-fixture", callback.executeKeyRequest(uuid, request).decodeToString())
                assertTrue(runCatching { callback.executeKeyRequest(uuid, ExoMediaDrm.KeyRequest(ByteArray(65537), "")) }.exceptionOrNull() is MediaDrmCallbackException)
                valid = false
                assertTrue(runCatching { callback.executeKeyRequest(uuid, request) }.exceptionOrNull() is MediaDrmCallbackException)
                assertEquals(1, calls)
            }
        }
    }

    @Test fun genericPostAndForgedDrmOwnerCannotUseTheLicenseChannel() {
        val drm = metadata(); var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { calls++; response(it.request()) }.build()
        SourceVideoTransport(source(drm), {}, client).use { transport ->
            assertTrue(runCatching { transport.newCall(Request.Builder().url(license).post(byteArrayOf(1).toRequestBody()).build()).execute() }.isFailure)
            assertTrue(runCatching { transport.licenseResponse(metadata(), byteArrayOf(1)) }.isFailure)
            assertEquals(0, calls)
        }
    }

    @Test fun licenseResponseAndRedirectsRemainBoundedAndFailuresContainOnlyOpaquePlayerReference() {
        val drm = metadata(); var mode = 0; var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            when (mode) {
                0 -> response(chain.request(), ByteArray(1024 * 1024 + 1))
                1 -> response(chain.request(), code = 307, location = "https://other.example/keys")
                2 -> response(chain.request(), code = 302, location = "/another")
                else -> if (chain.request().url.encodedPath == "/keys") response(chain.request(), code = 307, location = "/approved-redirect") else response(chain.request())
            }
        }.build()
        SourceVideoTransport(source(drm), {}, client).use { transport ->
            val callback = sourceDrmCallback(transport, "http://127.0.0.1/opaque-fixture")
            val request = ExoMediaDrm.KeyRequest(byteArrayOf(1), "")
            repeat(3) {
                mode = it
                val failure = runCatching { callback.executeKeyRequest(C.WIDEVINE_UUID, request) }.exceptionOrNull() as MediaDrmCallbackException
                assertEquals("http://127.0.0.1/opaque-fixture", failure.dataSpec.uri.toString())
                assertFalse(failure.toString().contains("license.example")); assertFalse(failure.toString().contains("private"))
            }
            assertEquals(3, calls); mode = 3
            assertEquals("license-fixture", callback.executeKeyRequest(C.WIDEVINE_UUID, request).decodeToString()); assertEquals(5, calls)
        }
    }

    @Test fun frameworkProvisioningUsesAnonymousPublicEndpointAndRejectsLocalTargets() {
        val drm = metadata(); var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++; assertEquals("provision.example", chain.request().url.host)
            assertEquals("fixture-request", chain.request().url.queryParameter("signedRequest")); assertEquals("POST", chain.request().method)
            assertNull(chain.request().header("Authorization")); assertNull(chain.request().header("Cookie"))
            response(chain.request())
        }.build()
        SourceVideoTransport(source(drm), {}, client).use { transport ->
            val callback = sourceDrmCallback(transport, "http://127.0.0.1/opaque-fixture")
            val request = ExoMediaDrm.ProvisionRequest("fixture-request".toByteArray(), "https://provision.example/cert?api=fixture")
            assertEquals("license-fixture", callback.executeProvisionRequest(C.WIDEVINE_UUID, request).decodeToString())
            assertTrue(runCatching { callback.executeProvisionRequest(C.WIDEVINE_UUID,
                ExoMediaDrm.ProvisionRequest(byteArrayOf(1), "https://localhost/cert?api=fixture")) }.isFailure)
            assertEquals(1, calls)
        }
        for (bad in listOf("http://license.example/key", "https://localhost/key", "https://user:password@license.example/key"))
            assertTrue(runCatching { SourceLicenseDrm.fromNative(C.WIDEVINE_UUID, bad, emptyMap(), emptyMap()) }.isFailure)
    }
}
