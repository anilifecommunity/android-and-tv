package com.anilili.data.extensions

import android.util.Base64
import com.anilili.data.model.MediaKind
import fr.acinq.secp256k1.Secp256k1
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val FORMAT = "anilife.extension-feed.v1"
internal const val MAX_EXTENSION_PAYLOAD_BYTES = 1024 * 1024
internal const val MAX_EXTENSION_ENVELOPE_BYTES = 2 * MAX_EXTENSION_PAYLOAD_BYTES
private const val MAX_LIFETIME = 31L * 24 * 60 * 60
private const val CLOCK_SKEW = 300L
private val KEY_ID = Regex("[A-Za-z0-9._-]{1,64}")
private val BASE_URL = Regex("https://(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}/(?:[A-Za-z0-9_-]+/)*extensions/")
private val LABEL = Regex("[^\\u0000-\\u001f\\u007f]+")
private val LANGUAGE = Regex("[A-Za-z0-9-]{2,16}")
private val CAPABILITIES = setOf("search", "detail", "episodes", "streams", "chapters", "pages", "text", "settings")
private val ABIS = setOf("armeabi-v7a", "arm64-v8a")

data class ExtensionRepositoryTrust(
    val repositoryId: String,
    val baseUrl: String,
    val publicKeys: Map<String, String>,
    val revokedKeyIds: Set<String> = emptySet(),
) {
    init {
        require(EXTENSION_ID.matches(repositoryId) && BASE_URL.matches(baseUrl))
        require(publicKeys.size <= 64 && publicKeys.all { KEY_ID.matches(it.key) && EXTENSION_HASH.matches(it.value) })
        require(revokedKeyIds.all(KEY_ID::matches))
    }

    companion object {
        val Official = ExtensionRepositoryTrust(
            repositoryId = "anilife-official",
            baseUrl = "https://anilifecommunity.github.io/media-index/extensions/",
            publicKeys = mapOf("extensions-2026-12" to "db7cb1df804b0c39a02eb6dccf8665d802b35b6eac48b1037f900ce95a342995"),
        )
    }
}

class ExtensionSignatureUnavailable(cause: LinkageError) : IllegalStateException("Extension signature verification unavailable", cause)

data class AuthenticatedExtensionEnvelope(val keyId: String, val payload: JsonObject, val payloadSha256: String)
data class ExtensionArtifact(val url: String, val bytes: Int, val sha256: String)
data class ExtensionPackageVersion(val versionCode: Long, val entrySha256: String)
data class ExtensionFeedState(
    val repositoryId: String,
    val baseUrl: String,
    val sequence: Long,
    val payloadSha256: String,
    val issuedAt: Long,
    val packages: Map<String, ExtensionPackageVersion>,
    val revokedPackageHashes: Set<String>,
)
enum class ExtensionCompatibility(val wireName: String) {
    HOST_API("host-api"), APP_VERSION("app-version"), ANDROID_API("android-api"), ABI("abi"),
}
data class ExtensionPackage(
    override val sourceId: String,
    override val name: String,
    override val version: String,
    override val versionCode: Long,
    val hostApi: Long,
    val minAppVersionCode: Long,
    val minAndroidApi: Int,
    val abis: Set<String>,
    override val capabilities: Set<String>,
    override val contentKinds: Set<MediaKind>,
    override val humanLanguages: List<String>,
    override val visibility: String,
    val code: ExtensionArtifact,
    val licenceId: String,
    val licence: ExtensionArtifact,
    val provenance: ExtensionArtifact,
    val sourceRevision: String,
    val entrySha256: String,
) : SourceDescriptor {
    override val engine: String get() = "quickjs"
    override val identity: String get() = "$engine:$sourceId"

    fun compatibility(appVersionCode: Long, androidApi: Int, abi: String, hostApi: Long = 1): ExtensionCompatibility? {
        require(appVersionCode in 1..MAX_EXTENSION_INTEGER && androidApi > 0 && hostApi in 1..MAX_EXTENSION_INTEGER)
        return when {
            this.hostApi != hostApi -> ExtensionCompatibility.HOST_API
            minAppVersionCode > appVersionCode -> ExtensionCompatibility.APP_VERSION
            minAndroidApi > androidApi -> ExtensionCompatibility.ANDROID_API
            abis.isNotEmpty() && abi !in abis -> ExtensionCompatibility.ABI
            else -> null
        }
    }
}
data class AcceptedExtensionFeed(
    val keyId: String,
    val name: String,
    val expiresAt: Long,
    val packages: List<ExtensionPackage>,
    val state: ExtensionFeedState,
)

object ExtensionFeedVerifier {
    fun authenticate(data: ByteArray, trust: ExtensionRepositoryTrust): AuthenticatedExtensionEnvelope {
        val envelope = extensionJson(data, MAX_EXTENSION_ENVELOPE_BYTES)
        envelope.fields("format", "keyId", "payload", "signature")
        require(envelope.getValue("format").extensionString(64) == FORMAT) { "Unsupported extension envelope" }
        val keyId = envelope.getValue("keyId").extensionString(64, KEY_ID)
        require(keyId !in trust.revokedKeyIds) { "Revoked extension signer" }
        val publicKey = requireNotNull(trust.publicKeys[keyId]) { "Unknown extension signer" }
        val encoded = envelope.getValue("payload").extensionString((MAX_EXTENSION_PAYLOAD_BYTES * 4 + 2) / 3, Regex("[A-Za-z0-9_-]+"))
        val signature = envelope.getValue("signature").extensionString(128, Regex("[0-9a-f]{128}"))
        val flags = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        val payloadBytes = Base64.decode(encoded, flags)
        require(payloadBytes.size in 1..MAX_EXTENSION_PAYLOAD_BYTES && Base64.encodeToString(payloadBytes, flags) == encoded) { "Noncanonical extension base64url" }
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(FORMAT.toByteArray(Charsets.UTF_8))
            update(0.toByte())
        }.digest(payloadBytes)
        val valid = try {
            Secp256k1.verifySchnorr(extensionHex(signature), digest, extensionHex(publicKey))
        } catch (failure: LinkageError) {
            throw ExtensionSignatureUnavailable(failure)
        }
        require(valid) { "Invalid extension signature" }
        return AuthenticatedExtensionEnvelope(keyId, extensionJson(payloadBytes, MAX_EXTENSION_PAYLOAD_BYTES), extensionSha256(payloadBytes))
    }

    fun accept(data: ByteArray, trust: ExtensionRepositoryTrust, now: Long, previous: ExtensionFeedState? = null): AcceptedExtensionFeed {
        require(now in 1..MAX_EXTENSION_INTEGER) { "Invalid extension verification clock" }
        val authenticated = authenticate(data, trust)
        val payload = authenticated.payload
        payload.fields("contract", "repository", "sequence", "issuedAt", "expiresAt", "previous", "packages", "revokedPackageHashes")
        require(payload.getValue("contract").extensionString(64) == FORMAT)
        val repository = payload.getValue("repository").extensionObject().also { it.fields("id", "name") }
        require(repository.getValue("id").extensionString(64, EXTENSION_ID) == trust.repositoryId) { "Extension repository mismatch" }
        val name = repository.getValue("name").extensionString(128, LABEL)
        require(trust.repositoryId != "anilife-official" || name == "Anilife Sources")
        val sequence = payload.getValue("sequence").extensionInteger()
        val issuedAt = payload.getValue("issuedAt").extensionInteger()
        val expiresAt = payload.getValue("expiresAt").extensionInteger()
        require(expiresAt - issuedAt in 1..MAX_LIFETIME && issuedAt <= now + CLOCK_SKEW && expiresAt > now) { "Expired or invalid extension lifetime" }
        val previousHash = if (payload.getValue("previous") == JsonNull) {
            require(sequence == 1L) { "Missing previous extension generation" }
            null
        } else {
            val reference = payload.getValue("previous").extensionObject().also { it.fields("sequence", "payloadSha256") }
            require(sequence > 1 && reference.getValue("sequence").extensionInteger() == sequence - 1) { "Invalid previous extension generation" }
            reference.getValue("payloadSha256").extensionString(64, EXTENSION_HASH)
        }
        val revoked = payload.getValue("revokedPackageHashes").extensionStrings(2048, 0, 64, EXTENSION_HASH).toSet()
        val packages = payload.getValue("packages").extensionArray(1000).map { packageEntry(it.extensionObject(), trust.baseUrl) }
        require(packages.map { it.identity }.distinct().size == packages.size) { "Duplicate extension identity" }
        require(packages.none { it.code.sha256 in revoked }) { "Revoked extension package is active" }
        if (previous != null) {
            validateState(previous, trust)
            require(sequence >= previous.sequence && issuedAt >= previous.issuedAt) { "Extension generation rollback" }
            if (sequence == previous.sequence) {
                require(authenticated.payloadSha256 == previous.payloadSha256) { "Changed extension generation" }
                return AcceptedExtensionFeed(authenticated.keyId, name, expiresAt, packages,
                    previous.copy(packages = previous.packages.toMap(), revokedPackageHashes = previous.revokedPackageHashes.toSet()))
            }
            require(sequence != previous.sequence + 1 || previousHash == previous.payloadSha256) { "Previous extension hash mismatch" }
            require(revoked.containsAll(previous.revokedPackageHashes)) { "Extension revocation history removed" }
        }
        val history = previous?.packages?.toMutableMap() ?: mutableMapOf()
        for (source in packages) {
            val version = ExtensionPackageVersion(source.versionCode, source.entrySha256)
            history[source.identity]?.let { old ->
                require(version.versionCode > old.versionCode || version == old) { "Extension version rollback or changed immutable entry" }
            }
            history[source.identity] = version
        }
        val state = ExtensionFeedState(trust.repositoryId, trust.baseUrl, sequence, authenticated.payloadSha256, issuedAt, history.toMap(), revoked)
        validateState(state, trust)
        return AcceptedExtensionFeed(authenticated.keyId, name, expiresAt, packages, state)
    }

    private fun packageEntry(entry: JsonObject, baseUrl: String): ExtensionPackage {
        entry.fields("engine", "language", "sourceId", "name", "version", "versionCode", "hostApi", "minAppVersionCode", "minAndroidApi",
            "abis", "capabilities", "contentKinds", "humanLanguages", "visibility", "package", "licence", "provenance", "sourceRevision")
        require(entry.getValue("engine").extensionString(32) == "quickjs" && entry.getValue("language").extensionString(32) == "javascript")
        val abis = entry.getValue("abis").extensionStrings(2, 0, 32).toSet().also { require(ABIS.containsAll(it)) }
        val capabilities = entry.getValue("capabilities").extensionStrings(8, 1, 32).toSet().also { require(CAPABILITIES.containsAll(it)) }
        val kinds = entry.getValue("contentKinds").extensionStrings(6, 1, 16).map { MediaKind.valueOf(it) }.toSet()
        val required = mutableSetOf("search", "detail")
        if (kinds.any { it in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) }) required += setOf("episodes", "streams")
        if (kinds.any { it in setOf(MediaKind.MANGA, MediaKind.COMIC) }) required += setOf("chapters", "pages")
        if (MediaKind.NOVEL in kinds) required += setOf("chapters", "text")
        require(capabilities.containsAll(required)) { "Extension kind lacks capabilities" }
        val visibility = entry.getValue("visibility").extensionString(32)
        require(visibility in setOf("general", "adult", "unknown-conservative"))
        val licence = entry.getValue("licence").extensionObject().also { it.fields("id", "artifact") }
        return ExtensionPackage(
            sourceId = entry.getValue("sourceId").extensionString(64, EXTENSION_ID),
            name = entry.getValue("name").extensionString(128, LABEL),
            version = entry.getValue("version").extensionString(64, Regex("[A-Za-z0-9._+\\-]+")),
            versionCode = entry.getValue("versionCode").extensionInteger(),
            hostApi = entry.getValue("hostApi").extensionInteger(),
            minAppVersionCode = entry.getValue("minAppVersionCode").extensionInteger(),
            minAndroidApi = entry.getValue("minAndroidApi").extensionInteger(22, 65535).toInt(),
            abis = abis, capabilities = capabilities, contentKinds = kinds,
            humanLanguages = entry.getValue("humanLanguages").extensionStrings(64, 1, 16, LANGUAGE),
            visibility = visibility,
            code = artifact(entry.getValue("package").extensionObject(), baseUrl, "packages", ".js"),
            licenceId = licence.getValue("id").extensionString(64, Regex("[A-Za-z0-9.+\\-]+")),
            licence = artifact(licence.getValue("artifact").extensionObject(), baseUrl, "licences", ".txt"),
            provenance = artifact(entry.getValue("provenance").extensionObject(), baseUrl, "provenance", ".json"),
            sourceRevision = entry.getValue("sourceRevision").extensionString(40, Regex("[0-9a-f]{40}")),
            entrySha256 = extensionSha256(extensionCanonical(entry)),
        )
    }

    private fun artifact(entry: JsonObject, baseUrl: String, directory: String, suffix: String): ExtensionArtifact {
        entry.fields("url", "bytes", "sha256")
        val hash = entry.getValue("sha256").extensionString(64, EXTENSION_HASH)
        val url = entry.getValue("url").extensionString(512)
        require(url == "$baseUrl$directory/$hash$suffix") { "Unsafe extension artifact URL" }
        return ExtensionArtifact(url, entry.getValue("bytes").extensionInteger(1, MAX_EXTENSION_PAYLOAD_BYTES.toLong()).toInt(), hash)
    }

    fun verifyArtifact(data: ByteArray, artifact: ExtensionArtifact) {
        require(artifact.bytes in 1..MAX_EXTENSION_PAYLOAD_BYTES && EXTENSION_HASH.matches(artifact.sha256)
            && data.size == artifact.bytes && extensionSha256(data) == artifact.sha256) { "Extension artifact size or hash mismatch" }
    }

    fun validateState(state: ExtensionFeedState, trust: ExtensionRepositoryTrust) {
        require(state.repositoryId == trust.repositoryId && state.baseUrl == trust.baseUrl && state.sequence in 1..MAX_EXTENSION_INTEGER
            && state.issuedAt in 1..MAX_EXTENSION_INTEGER && EXTENSION_HASH.matches(state.payloadSha256)
            && state.packages.size <= 10000 && state.revokedPackageHashes.size <= 2048) { "Invalid persisted extension state" }
        require(state.packages.all { (identity, version) ->
            identity.startsWith("quickjs:") && EXTENSION_ID.matches(identity.removePrefix("quickjs:"))
                && version.versionCode in 1..MAX_EXTENSION_INTEGER && EXTENSION_HASH.matches(version.entrySha256)
        } && state.revokedPackageHashes.all(EXTENSION_HASH::matches)) { "Invalid persisted extension history" }
    }

    fun readState(data: ByteArray, trust: ExtensionRepositoryTrust): ExtensionFeedState {
        val root = extensionJson(data, 4 * 1024 * 1024)
        root.fields("repositoryId", "baseUrl", "sequence", "payloadSha256", "issuedAt", "packages", "revokedPackageHashes")
        val history = root.getValue("packages").extensionObject()
        require(history.size <= 10000)
        return ExtensionFeedState(
            root.getValue("repositoryId").extensionString(64, EXTENSION_ID), root.getValue("baseUrl").extensionString(512),
            root.getValue("sequence").extensionInteger(), root.getValue("payloadSha256").extensionString(64, EXTENSION_HASH),
            root.getValue("issuedAt").extensionInteger(), history.mapValues { (_, value) ->
                val version = value.extensionObject().also { it.fields("versionCode", "entrySha256") }
                ExtensionPackageVersion(version.getValue("versionCode").extensionInteger(), version.getValue("entrySha256").extensionString(64, EXTENSION_HASH))
            }, root.getValue("revokedPackageHashes").extensionStrings(2048, 0, 64, EXTENSION_HASH).toSet(),
        ).also { validateState(it, trust) }
    }

    fun stateBytes(state: ExtensionFeedState, trust: ExtensionRepositoryTrust): ByteArray {
        validateState(state, trust)
        val root = JsonObject(mapOf(
            "repositoryId" to JsonPrimitive(state.repositoryId), "baseUrl" to JsonPrimitive(state.baseUrl),
            "sequence" to JsonPrimitive(state.sequence), "payloadSha256" to JsonPrimitive(state.payloadSha256), "issuedAt" to JsonPrimitive(state.issuedAt),
            "packages" to JsonObject(state.packages.mapValues { (_, version) -> JsonObject(mapOf(
                "versionCode" to JsonPrimitive(version.versionCode), "entrySha256" to JsonPrimitive(version.entrySha256),
            )) }), "revokedPackageHashes" to JsonArray(state.revokedPackageHashes.sorted().map(::JsonPrimitive)),
        ))
        return extensionCanonical(root)
    }
}
