package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.model.MediaKind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExtensionFeedTest {
    private fun fixture(name: String): JsonObject = javaClass.classLoader!!
        .getResourceAsStream("extension-contract/$name")!!.use { Json.parseToJsonElement(it.bufferedReader().readText()).jsonObject }
    private fun bytes(value: JsonElement) = value.toString().toByteArray(Charsets.UTF_8)
    private fun trust(vectors: JsonObject) = ExtensionRepositoryTrust(
        "anilife-official", "https://anilifecommunity.github.io/media-index/extensions/",
        vectors.getValue("trustedKeys").jsonObject.mapValues { it.value.jsonPrimitive.content },
    )
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected extension rejection") } catch (expected: Exception) {
            if (expected is ExtensionSignatureUnavailable) throw expected
        }
    }

    @Test fun `exact producer envelope vectors verify with the real native signature backend`() {
        val vectors = fixture("envelope-v1.json")
        val trust = trust(vectors)
        for (item in vectors.getValue("vectors").jsonArray) {
            val vector = item.jsonObject
            val raw = bytes(vector.getValue("envelope"))
            if (!vector.getValue("valid").jsonPrimitive.boolean) { rejected { ExtensionFeedVerifier.authenticate(raw, trust) }; continue }
            val verified = ExtensionFeedVerifier.authenticate(raw, trust)
            assertEquals(vector.getValue("payloadSha256").jsonPrimitive.content, verified.payloadSha256)
            assertEquals(Json.parseToJsonElement(vector.getValue("payloadUtf8").jsonPrimitive.content), verified.payload)
        }
    }

    @Test fun `all signed producer policy vectors match accepted state and runtime refusal`() {
        val vectors = fixture("feed-policy-v1.json")
        val trust = trust(vectors)
        for (item in vectors.getValue("vectors").jsonArray) {
            val vector = item.jsonObject
            val configured = trust.copy(revokedKeyIds = vector.getValue("revokedKeyIds").jsonArray.map { it.jsonPrimitive.content }.toSet())
            val previous = vector.getValue("previousState").takeUnless { it == JsonNull }?.let { ExtensionFeedVerifier.readState(bytes(it), configured) }
            val raw = bytes(vector.getValue("envelope"))
            val now = vector.getValue("now").jsonPrimitive.long
            if (!vector.getValue("valid").jsonPrimitive.boolean) {
                rejected { ExtensionFeedVerifier.accept(raw, configured, now, previous) }
                continue
            }
            val accepted = ExtensionFeedVerifier.accept(raw, configured, now, previous)
            assertEquals(vector.getValue("payloadSha256").jsonPrimitive.content, accepted.state.payloadSha256)
            assertEquals(vector.getValue("expectedState"), Json.parseToJsonElement(ExtensionFeedVerifier.stateBytes(accepted.state, configured).toString(Charsets.UTF_8)))
            assertEquals(accepted.state, ExtensionFeedVerifier.readState(ExtensionFeedVerifier.stateBytes(accepted.state, configured), configured))
            vector["expectedCompatibility"]?.let { reason ->
                assertEquals(reason.jsonPrimitive.content, accepted.packages.single().compatibility(1, 22, "armeabi-v7a")?.wireName)
            }
            assertTrue(accepted.packages.all { it.contentKinds == setOf(MediaKind.NOVEL) })
        }
    }

    @Test fun `platform JSON reader rejects duplicate ambiguous malformed and excessive documents`() {
        for (raw in listOf("{\"a\":1,\"a\":2}", "{\"nested\":{\"a\":1,\"a\":2}}", "{}{}", "[]",
            "\uFEFF{}", "{\"a\":NaN}", "{\"a\":1e999}", "{\"a\":\"\\ud800\"}", "/*comment*/{}",
            "{\"a\":" + "[".repeat(40) + "0" + "]".repeat(40) + "}")) {
            rejected { extensionJson(raw.toByteArray(), 4096) }
        }
        rejected { extensionJson(byteArrayOf(123, 34, 120, 34, 58, 34, 0xff.toByte(), 34, 125), 4096) }
        rejected { extensionJson("{}".toByteArray(), 1) }
        for (value in listOf(JsonPrimitive(true), JsonPrimitive("1"), Json.parseToJsonElement("1.0"), Json.parseToJsonElement("1e0"))) {
            rejected { value.extensionInteger() }
        }
    }

    @Test fun `public official anchor is separate and malformed local high water does not reset trust`() {
        val official = ExtensionRepositoryTrust.Official
        assertEquals("db7cb1df804b0c39a02eb6dccf8665d802b35b6eac48b1037f900ce95a342995", official.publicKeys.getValue("extensions-2026-12"))
        val vectors = fixture("feed-policy-v1.json")
        val trust = trust(vectors)
        val valid = vectors.getValue("vectors").jsonArray.first().jsonObject
        val feed = ExtensionFeedVerifier.accept(bytes(valid.getValue("envelope")), trust, valid.getValue("now").jsonPrimitive.long)
        val saved = ExtensionFeedVerifier.stateBytes(feed.state, trust)
        rejected { ExtensionFeedVerifier.validateState(feed.state.copy(repositoryId = "different"), trust) }
        rejected { ExtensionFeedVerifier.validateState(feed.state.copy(sequence = 0), trust) }
        rejected { ExtensionFeedVerifier.validateState(feed.state.copy(packages = mapOf("quickjs:../bad" to ExtensionPackageVersion(1, "a".repeat(64)))), trust) }
        assertArrayEquals(saved, ExtensionFeedVerifier.stateBytes(feed.state, trust))
        rejected { ExtensionRepositoryTrust("anilife-official", "https://user@example.org/extensions/", emptyMap()) }
        rejected { ExtensionRepositoryTrust("anilife-official", "http://example.org/extensions/", emptyMap()) }
    }

    @Test fun `published parser correction verifies against the official key and advances the real prior generation`() {
        fun raw(name: String) = javaClass.classLoader!!.getResourceAsStream("extension-contract/$name")!!.use { it.readBytes() }
        val trust = ExtensionRepositoryTrust.Official
        val priorBytes = raw("official-feed-sequence-2.json")
        val currentBytes = raw("official-feed-sequence-3.json")
        fun issuedAt(data: ByteArray) = ExtensionFeedVerifier.authenticate(data, trust).payload.getValue("issuedAt").jsonPrimitive.long
        val prior = ExtensionFeedVerifier.accept(priorBytes, trust, issuedAt(priorBytes))
        val current = ExtensionFeedVerifier.accept(currentBytes, trust, issuedAt(currentBytes), prior.state)
        assertEquals(3L, current.state.sequence)
        assertEquals("ebedeaddcefcd03f31d26ec423e971ce796abd161ef83334ee0dc22e054a352b", current.state.payloadSha256)
        assertEquals(prior.state.packages.getValue("quickjs:mangapill"), current.state.packages.getValue("quickjs:mangapill"))
        val novel = current.packages.single { it.sourceId == "gutenberg" }
        assertEquals("1.0.4", novel.version)
        assertEquals(4L, novel.versionCode)
        ExtensionFeedVerifier.verifyArtifact(raw("official-gutenberg.js"), novel.code)
        rejected { ExtensionFeedVerifier.accept(priorBytes, trust, issuedAt(currentBytes), current.state) }
    }

    @Test fun `artifact integrity checks exact size and bytes before code can reach a loader`() {
        val raw = "reviewed source\n".toByteArray()
        val artifact = ExtensionArtifact("https://example.org/extensions/packages/${extensionSha256(raw)}.js", raw.size, extensionSha256(raw))
        ExtensionFeedVerifier.verifyArtifact(raw, artifact)
        rejected { ExtensionFeedVerifier.verifyArtifact(raw + 0, artifact) }
        rejected { ExtensionFeedVerifier.verifyArtifact(raw, artifact.copy(bytes = 0)) }
        rejected { ExtensionFeedVerifier.verifyArtifact(raw, artifact.copy(sha256 = "0".repeat(64))) }
    }

    @Test fun `Unicode bounds count code points and canonical JSON keeps exact UTF8 values`() {
        val name = "\uD83D\uDE00".repeat(128)
        assertEquals(name, JsonPrimitive(name).extensionString(128))
        rejected { JsonPrimitive(name + "x").extensionString(128) }
        val value = JsonObject(mapOf("z" to JsonPrimitive("日本語"), "a" to JsonPrimitive("\uD83D\uDE00")))
        assertEquals("{\"a\":\"\uD83D\uDE00\",\"z\":\"日本語\"}", extensionCanonical(value).toString(Charsets.UTF_8))
    }

    @Test fun `validated packages still require actual app API ABI and host compatibility`() {
        val vectors = fixture("feed-policy-v1.json")
        val vector = vectors.getValue("vectors").jsonArray.first().jsonObject
        val source = ExtensionFeedVerifier.accept(bytes(vector.getValue("envelope")), trust(vectors),
            vector.getValue("now").jsonPrimitive.long).packages.single()
        assertNull(source.compatibility(1, 22, "armeabi-v7a"))
        assertEquals(ExtensionCompatibility.HOST_API, source.copy(hostApi = 2).compatibility(1, 22, "armeabi-v7a"))
        assertEquals(ExtensionCompatibility.APP_VERSION, source.copy(minAppVersionCode = 2).compatibility(1, 22, "armeabi-v7a"))
        assertEquals(ExtensionCompatibility.ANDROID_API, source.copy(minAndroidApi = 23).compatibility(1, 22, "armeabi-v7a"))
        assertEquals(ExtensionCompatibility.ABI, source.copy(abis = setOf("arm64-v8a")).compatibility(1, 22, "armeabi-v7a"))
    }
}
