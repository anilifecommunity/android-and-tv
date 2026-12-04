package com.anilili.data.extensions

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.decodeHex

/** One broker per approved source session; no app accounts, files or diagnostic channels. */
internal class QuickJsHostBroker(private val sourceId: String, private val http: SourceHttpBroker = SourceHttpBroker()) : QuickJsSourceHost {
    private val timers = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile private var closed = false

    init { require(EXTENSION_ID.matches(sourceId)) }

    override suspend operator fun invoke(method: String, arguments: JsonElement): JsonElement = withContext(Dispatchers.Default) {
        check(!closed) { "Source host broker is closed" }
        val payload = arguments.jsonObject
        require(payload["__src"] == JsonPrimitive(sourceId)) { "Source broker identity mismatch" }
        when (method) {
            "fetch" -> http.fetch(payload)
            "crypto" -> JsonPrimitive(crypto(payload))
            "timer" -> {
                val id = timerId(payload)
                val millis = payload["ms"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                require(millis.isFinite() && millis <= 60_000)
                val signal = CompletableDeferred<Unit>()
                synchronized(timers) {
                    check(!closed) { "Source host broker is closed" }
                    require(timers.size < 32 && timers.putIfAbsent(id, signal) == null) { "Source timer limit" }
                }
                try { withTimeoutOrNull(millis.coerceAtLeast(0.0).toLong()) { signal.await() } }
                finally { timers.remove(id, signal) }
                JsonNull
            }
            "timerCancel" -> {
                timers[timerId(payload)]?.complete(Unit)
                JsonNull
            }
            else -> error("Source host capability unavailable")
        }
    }

    override fun close() {
        synchronized(timers) {
            closed = true
            timers.values.forEach { it.complete(Unit) }
            timers.clear()
        }
        http.close()
    }

    private fun timerId(payload: JsonObject): String = payload.getValue("id").jsonPrimitive.content.also {
        require(Regex("t[1-9][0-9]{0,15}").matches(it))
    }

    private fun crypto(payload: JsonObject): String = when (payload.getValue("op").jsonPrimitive.content) {
        "sha256" -> {
            val message = payload.getValue("message").jsonPrimitive.content
            require(Charsets.UTF_8.newEncoder().canEncode(message) && message.length <= 4 * 1024 * 1024)
            val bytes = message.toByteArray(Charsets.UTF_8)
            require(bytes.size <= 4 * 1024 * 1024)
            extensionSha256(bytes)
        }
        "aesCtrDecrypt" -> {
            val key = payload.getValue("keyHex").jsonPrimitive.content
            val counter = payload.getValue("counterHex").jsonPrimitive.content
            val encoded = payload.getValue("dataB64").jsonPrimitive.content
            require(key.length in setOf(32, 48, 64) && Regex("[A-Fa-f0-9]+").matches(key)
                && Regex("[A-Fa-f0-9]{32}").matches(counter))
            require(encoded.length <= 6 * 1024 * 1024)
            // Match the predecessor's base64 normalization without accepting whitespace or malformed padding.
            val normalized = encoded.replace(Regex("%([A-Fa-f0-9]{2})")) { it.groupValues[1].toInt(16).toChar().toString() }
                .replace('-', '+').replace('_', '/')
            require(Regex("[A-Za-z0-9+/]*={0,2}").matches(normalized) && ('=' !in normalized || normalized.length % 4 == 0))
            val data = requireNotNull(normalized.decodeBase64())
            require(data.size <= 4 * 1024 * 1024 && data.base64().trimEnd('=') == normalized.trimEnd('='))
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.decodeHex().toByteArray(), "AES"), IvParameterSpec(counter.decodeHex().toByteArray()))
            // The predecessor decodes malformed plaintext with replacement characters.
            cipher.doFinal(data.toByteArray()).toString(Charsets.UTF_8)
        }
        else -> error("Source crypto operation unavailable")
    }
}
