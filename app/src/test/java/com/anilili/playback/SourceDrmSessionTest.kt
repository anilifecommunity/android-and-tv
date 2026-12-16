package com.anilili.playback

import android.app.Application
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.*
import com.anilili.data.extensions.*
import kotlinx.serialization.json.*
import okhttp3.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceDrmSessionTest {
    @After fun close() { LocalStreamProxy.shutdown() }
    private fun drm() = SourceInlineClearKey.fromNative(C.CLEARKEY_UUID, "a".repeat(32), "b".repeat(32), "oct")
    private fun source(drm: SourceInlineClearKey?) = SourceVideoSource("https://video.example/manifest.mpd", null, null, SourceVideoContainer.DASH,
        Headers.Builder().build(), SourceVideoAudio.UNKNOWN, null, emptyList(), null, null, drm)

    @Test fun keyNormalizationAndResponseCopiesAreBoundedAndDoNotPrintKeyMaterial() {
        val first = drm(); val bytes = first.response(); val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        val expectedKid = Base64.encodeToString(ByteArray(16) { 0xaa.toByte() }, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        assertEquals(expectedKid, root.getValue("keys").jsonArray.single().jsonObject.getValue("kid").jsonPrimitive.content)
        bytes.fill(0); assertFalse(first.response().all { it == 0.toByte() })
        val encodedKey = Base64.encodeToString(ByteArray(16) { 0xbb.toByte() }, Base64.DEFAULT).trim()
        assertArrayEquals(first.response(), SourceInlineClearKey.fromNative(C.CLEARKEY_UUID, expectedKid, encodedKey, null).response())
        assertEquals("SourceInlineClearKey", first.toString())
        for (key in listOf("short", "!".repeat(32), "x".repeat(1024))) {
            val failure = runCatching { SourceInlineClearKey.fromNative(C.CLEARKEY_UUID, "a".repeat(32), key, "oct") }.exceptionOrNull()
            assertEquals("Native ClearKey metadata is invalid", failure?.message); assertNull(failure?.cause)
        }
        assertTrue(runCatching { SourceInlineClearKey.fromNative(C.WIDEVINE_UUID, "a".repeat(32), "b".repeat(32), "oct") }.isFailure)
    }

    @Test fun actualMedia3CallbackUsesOwnedInlineResponseAndRejectsRevokedWrongSchemeAndProvisioning() {
        var valid = true
        val client = OkHttpClient.Builder().addInterceptor { error("Inline DRM attempted network") }.build()
        val transport = SourceVideoTransport(source(drm()), { check(valid) }, client)
        val relay = LocalStreamProxy.publishSource("https://video.example/manifest.mpd", SourceVideoResource.DASH_MANIFEST, transport)
        try {
            val configuration = LocalStreamProxy.sourceDrmConfiguration(relay.key, relay.url)!!
            assertEquals(C.CLEARKEY_UUID, configuration.scheme); assertNull(configuration.licenseUri); assertTrue(configuration.licenseRequestHeaders.isEmpty())
            assertTrue(LocalStreamProxy.sourceDrmManager(relay.key, relay.url) is DefaultDrmSessionManager)
            val callback = sourceDrmCallback(transport, relay.url)
            val request = ExoMediaDrm.KeyRequest("fixture".toByteArray(), "file:///private-license-fixture")
            assertArrayEquals(drm().response(), callback.executeKeyRequest(C.CLEARKEY_UUID, request))
            assertTrue(runCatching { callback.executeKeyRequest(C.WIDEVINE_UUID, request) }.exceptionOrNull() is MediaDrmCallbackException)
            assertTrue(runCatching { callback.executeProvisionRequest(C.CLEARKEY_UUID, ExoMediaDrm.ProvisionRequest(byteArrayOf(), "https://private.example")) }.exceptionOrNull() is MediaDrmCallbackException)
            valid = false
            val failure = runCatching { callback.executeKeyRequest(C.CLEARKEY_UUID, request) }.exceptionOrNull() as MediaDrmCallbackException
            assertEquals(relay.url, failure.dataSpec.uri.toString()); assertTrue(failure.responseHeaders.isEmpty())
            assertFalse(failure.toString().contains("private-license")); assertFalse(failure.toString().contains("b".repeat(32)))
        } finally { relay.close() }
        assertTrue(runCatching { LocalStreamProxy.sourceDrmConfiguration(relay.key, relay.url) }.isFailure)
    }

    @Test fun plainSourceHasNoDrmConfigurationOrDefaultLicenseNetworkFallback() {
        val transport = SourceVideoTransport(source(null), {})
        val relay = LocalStreamProxy.publishSource("https://video.example/manifest.mpd", SourceVideoResource.DASH_MANIFEST, transport)
        try {
            assertNull(LocalStreamProxy.sourceDrmConfiguration(relay.key, relay.url))
            assertSame(DrmSessionManager.DRM_UNSUPPORTED, LocalStreamProxy.sourceDrmManager(relay.key, relay.url))
            assertTrue(runCatching { LocalStreamProxy.sourceDrmManager(relay.key, "https://video.example/manifest.mpd") }.isFailure)
        } finally { relay.close() }
    }
}
