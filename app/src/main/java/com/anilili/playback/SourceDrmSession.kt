package com.anilili.playback

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.drm.*
import com.anilili.data.extensions.SourceVideoTransport
import com.anilili.data.extensions.SourceInlineClearKey
import com.anilili.data.extensions.SourceLicenseDrm
import java.io.IOException
import java.util.UUID

/** Only typed SDK DRM metadata enters this callback. No key or license URL enters MediaItem. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun sourceDrmCallback(source: SourceVideoTransport, opaqueUri: String): MediaDrmCallback = object : MediaDrmCallback {
    private fun unavailable(): MediaDrmCallbackException {
        val uri = Uri.parse(opaqueUri)
        return MediaDrmCallbackException(DataSpec(uri), uri, emptyMap(), 0L, IOException("Source DRM session unavailable"))
    }
    override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): ByteArray {
        try {
            val drm = requireNotNull(source.drm() as? SourceLicenseDrm)
            require(uuid == drm.uuid)
            return source.provisionResponse(drm, request.defaultUrl, request.data)
        } catch (_: Exception) { throw unavailable() }
    }
    override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): ByteArray {
        var result: ByteArray? = null
        try {
            val drm = requireNotNull(source.drm())
            require(uuid == drm.uuid && request.data.size <= 65536)
            result = when (drm) {
                is SourceInlineClearKey -> drm.response()
                is SourceLicenseDrm -> source.licenseResponse(drm, request.data)
            }
            source.requireCurrent()
            return result
        } catch (_: Exception) { result?.fill(0); throw unavailable() }
    }
    override fun toString() = "SourceDrmCallback"
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun sourceDrmSessionManager(source: SourceVideoTransport, opaqueUri: String): DrmSessionManager {
    val drm = source.drm() ?: return DrmSessionManager.DRM_UNSUPPORTED
    return DefaultDrmSessionManager.Builder().setUuidAndExoMediaDrmProvider(drm.uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
        .setKeyRequestParameters(drm.parameters).setPlayClearSamplesWithoutKeys(false).build(sourceDrmCallback(source, opaqueUri))
}
