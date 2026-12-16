package com.anilili.data.extensions

import android.util.Base64
import androidx.media3.common.C
import java.util.UUID
import kotlinx.serialization.json.*

/** Ephemeral exact native key material. Never serializable as source JSON, progress or diagnostics. */
internal class SourceInlineClearKey private constructor(private val response: ByteArray, override val parameters: Map<String, String>) : SourceVideoDrm() {
    override val uuid: UUID get() = C.CLEARKEY_UUID
    override val metadataBytes: Long get() = super.metadataBytes + response.size
    fun response(): ByteArray = response.copyOf()
    override fun toString() = "SourceInlineClearKey"
    companion object {
        fun fromNative(uuid: UUID, kid: String?, key: String?, keyType: String?, parameters: Map<String, String> = emptyMap()): SourceInlineClearKey {
            try {
                require(uuid == C.CLEARKEY_UUID && (keyType == null || keyType == "oct"))
                fun decode(value: String?): String {
                    val text = requireNotNull(value); require(text.length in 1..128)
                    val hex = if (text.matches(Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))) text.replace("-", "") else text
                    val bytes = if (hex.matches(Regex("[0-9a-fA-F]{32}"))) ByteArray(16) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
                        else {
                            require(text.matches(Regex("[A-Za-z0-9_+/=-]{22,24}")))
                            Base64.decode(text.replace('-', '+').replace('_', '/'), Base64.NO_WRAP)
                        }
                    require(bytes.size == 16)
                    return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                }
                val keyId = decode(kid); val value = decode(key)
                return SourceInlineClearKey(extensionCanonical(buildJsonObject {
                    put("keys", buildJsonArray { add(buildJsonObject { put("kty", "oct"); put("kid", keyId); put("k", value) }) })
                    put("type", "temporary")
                }), SourceVideoDrm.parameters(parameters))
            } catch (_: Exception) { throw IllegalArgumentException("Native ClearKey metadata is invalid") }
        }
    }
}
