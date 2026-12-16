package com.anilili.data.extensions

import androidx.media3.common.C
import java.util.UUID
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Native-only ephemeral DRM metadata. Generic JSON cannot construct it. */
internal sealed class SourceVideoDrm {
    abstract val uuid: UUID
    open val parameters: Map<String, String> get() = emptyMap()
    open val metadataBytes: Long get() = extensionCanonical(JsonObject(parameters.mapValues { JsonPrimitive(it.value) })).size.toLong()
    companion object {
        fun parameters(values: Map<String, String>): Map<String, String> {
            require(values.size <= 32 && values.all { (key, value) -> key.length in 1..128 && value.length <= 8192
                && key.none { it < ' ' || it == '\u007f' } && value.none { it == '\u0000' } })
            val copy = values.toMap()
            require(extensionCanonical(JsonObject(copy.mapValues { JsonPrimitive(it.value) })).size <= 16384)
            return copy
        }
    }
}

internal class SourceLicenseDrm private constructor(override val uuid: UUID, val url: HttpUrl, val headers: Headers,
    parameters: Map<String, String>) : SourceVideoDrm() {
    override val parameters = parameters.toMap()
    override val metadataBytes: Long get() = super.metadataBytes + url.toString().toByteArray(Charsets.UTF_8).size + headers.byteCount()
    override fun toString() = "SourceLicenseDrm"
    companion object {
        fun fromNative(uuid: UUID, url: String, headers: Map<String, String>, parameters: Map<String, String>): SourceLicenseDrm {
            try {
                require(uuid in setOf(C.CLEARKEY_UUID, C.WIDEVINE_UUID, C.PLAYREADY_UUID) && url.length in 1..8192)
                val target = url.toHttpUrl().also(::requireSourceUrl)
                val checkedHeaders = sourceRequestHeaders(JsonObject(headers.toMap().mapValues { JsonPrimitive(it.value) }))
                return SourceLicenseDrm(uuid, target, checkedHeaders, SourceVideoDrm.parameters(parameters))
            } catch (_: Exception) { throw IllegalArgumentException("Native DRM license metadata is invalid") }
        }
    }
}
