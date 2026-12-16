package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.After
import org.junit.Test

class QuickJsHostBrokerTest {
    private val brokers = mutableListOf<QuickJsHostBroker>()
    private fun broker() = QuickJsHostBroker("sample", SourceHttpBroker(OkHttpClient())).also { brokers.add(it) }
    @After fun close() { brokers.forEach { it.close() } }
    private fun payload(block: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("__src", "sample"); block() }

    @Test fun predecessorShaAndAesCtrVectorsRemainExact() = runBlocking {
        val broker = broker()
        assertEquals(JsonPrimitive("a254aa27c410f297bd04ba33a0c0df7ff4e706bf3ae27271c6703f84e750f552"),
            broker("crypto", payload { put("op", "sha256"); put("message", "Xot36i3lK3:v1") }))
        val aes = payload {
            put("op", "aesCtrDecrypt")
            put("keyHex", "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
            put("counterHex", "aabbccddeeff00112233445566778899")
            put("dataB64", "3t9fAEwGPNSaDqg4RX6JzX8rIZ/1Vpw=")
        }
        val encoded = aes.getValue("dataB64").jsonPrimitive.content
        for (variant in listOf(encoded, encoded.replace('/', '_'), encoded.trimEnd('='), encoded.replace("/", "%2f").replace("=", "%3D"))) {
            assertEquals(JsonPrimitive("hello-watch_app-aes-ctr"), broker("crypto", JsonObject(aes + ("dataB64" to JsonPrimitive(variant)))))
        }
    }

    @Test fun cryptoRejectsMalformedMaterialAndUnknownOperations() = runBlocking {
        val broker = broker()
        val valid = payload { put("op", "aesCtrDecrypt"); put("keyHex", "00".repeat(32)); put("counterHex", "00".repeat(16)); put("dataB64", "AA==") }
        for ((key, value) in listOf("keyHex" to "0", "keyHex" to "zz".repeat(32), "counterHex" to "00",
            "dataB64" to "AA==\n", "dataB64" to "AB==", "dataB64" to "AA=", "dataB64" to "%25", "op" to "app-key")) {
            try { broker("crypto", JsonObject(valid + (key to JsonPrimitive(value)))); fail(key) }
            catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { }
        }
    }

    @Test fun timerCancellationAndOperationCancellationReleaseTheirIds() = runBlocking(Dispatchers.Default) {
        val broker = broker()
        val request = payload { put("id", "t1"); put("ms", 50_000) }
        val timer = async(start = CoroutineStart.UNDISPATCHED) { broker("timer", request) }
        broker("timerCancel", payload { put("id", "t1") })
        assertEquals(JsonNull, withTimeout(2000) { timer.await() })
        val second = async(start = CoroutineStart.UNDISPATCHED) { broker("timer", request) }
        second.cancelAndJoin()
        assertEquals(JsonNull, broker("timer", payload { put("id", "t1"); put("ms", -1) }))
        try { broker("timer", payload { put("id", "t2"); put("ms", 60_001) }); fail("Unbounded timer") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun sourceIdentityAndHostCapabilitiesCannotBeSelectedByPayload() = runBlocking {
        val broker = broker()
        try { broker("crypto", buildJsonObject { put("__src", "another-source"); put("op", "sha256"); put("message", "test") }); fail("Foreign identity") }
        catch (_: IllegalArgumentException) { }
        try { broker("app-account", payload { }); fail("App account access") }
        catch (_: IllegalStateException) { }
    }
}
