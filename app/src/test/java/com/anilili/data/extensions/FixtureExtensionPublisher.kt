package com.anilili.data.extensions

import fr.acinq.secp256k1.Secp256k1
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*
import okio.ByteString.Companion.toByteString

/** Synthetic offline source feeds only; the scalar is BIP340's public test vector 0, never a production key. */
internal class FixtureExtensionPublisher(
    val base: String = "https://source-fixture.example/extensions/",
    scalar: Int = 3,
    private val sourceId: String = "fixture-source",
    private val languages: List<String> = listOf("en"),
    private val contentKinds: List<String> = listOf("NOVEL"),
    private val capabilities: List<String> = listOf("search", "detail", "chapters", "text"),
) {
    private val fixtureKey = ByteArray(32).apply { this[31] = scalar.toByte() }
    private val publicKey = Secp256k1.pubkeyCreate(fixtureKey).copyOfRange(1, 33)
    val trust = ExtensionRepositoryTrust("fixture-repository", base, mapOf("fixture-key" to publicKey.toByteString().hex()))
    val now = 1_800_000_000L
    val identity get() = "quickjs:$sourceId"
    private var previousPayload: String? = null
    private var sequence = 0L
    val artifacts = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    fun publish(version: Int, paddingBytes: Int = 0, revoked: List<String> = emptyList(), includeSource: Boolean = true, codeOverride: String? = null): ByteArray {
        val code = ((codeOverride ?: "function getInfo(){return {version:'$version.0.0'}};") + "/*" + "x".repeat(paddingBytes) + "*/").toByteArray()
        val licence = "Public synthetic test licence bytes".toByteArray()
        val provenance = "{\"testOnly\":true}".toByteArray()
        fun artifact(directory: String, suffix: String, bytes: ByteArray): JsonObject {
            val hash = extensionSha256(bytes)
            val url = "$base$directory/$hash$suffix"
            artifacts[java.net.URI(url).rawPath] = bytes
            return buildJsonObject { put("url", url); put("bytes", bytes.size); put("sha256", hash) }
        }
        val entry = buildJsonObject {
            put("engine", "quickjs"); put("language", "javascript"); put("sourceId", sourceId); put("name", "Fixture source")
            put("version", "$version.0.0"); put("versionCode", version); put("hostApi", 1); put("minAppVersionCode", 7); put("minAndroidApi", 22)
            put("abis", JsonArray(emptyList())); put("capabilities", JsonArray(capabilities.map(::JsonPrimitive)))
            put("contentKinds", JsonArray(contentKinds.map(::JsonPrimitive))); put("humanLanguages", JsonArray(languages.map(::JsonPrimitive)))
            put("visibility", "general"); put("package", artifact("packages", ".js", code))
            put("licence", buildJsonObject { put("id", "MIT-0"); put("artifact", artifact("licences", ".txt", licence)) })
            put("provenance", artifact("provenance", ".json", provenance)); put("sourceRevision", "a".repeat(40))
        }
        val next = sequence + 1
        val payload = extensionCanonical(buildJsonObject {
            put("contract", "anilife.extension-feed.v1")
            put("repository", buildJsonObject { put("id", trust.repositoryId); put("name", "Fixture sources") })
            put("sequence", next); put("issuedAt", now + next); put("expiresAt", now + 86_400)
            put("previous", previousPayload?.let { hash -> buildJsonObject { put("sequence", sequence); put("payloadSha256", hash) } } ?: JsonNull)
            put("packages", JsonArray(if (includeSource) listOf(entry) else emptyList()))
            put("revokedPackageHashes", JsonArray(revoked.map(::JsonPrimitive)))
        })
        val digest = MessageDigest.getInstance("SHA-256").digest("anilife.extension-feed.v1\u0000".toByteArray() + payload)
        val signature = Secp256k1.signSchnorr(digest, fixtureKey, ByteArray(32))
        check(Secp256k1.verifySchnorr(signature, digest, publicKey))
        previousPayload = extensionSha256(payload)
        sequence = next
        return extensionCanonical(buildJsonObject {
            put("format", "anilife.extension-feed.v1"); put("keyId", "fixture-key")
            put("payload", Base64.getUrlEncoder().withoutPadding().encodeToString(payload)); put("signature", signature.toByteString().hex())
        })
    }
}
