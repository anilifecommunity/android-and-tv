package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import com.anilili.data.storage.validateLocalId
import kotlinx.serialization.json.*

/** A public code descriptor, not consent or an executable installation. */
internal class NativePackageCode(val repositoryUrl: String, val nativeId: String, val explicitIdentity: Boolean,
    val artifact: NativeExtensionArtifact, val entryClass: String, val nativeVersion: Int?, val requiresResources: Boolean) {
    val packageKey = cloudStreamPackageKey(repositoryUrl, nativeId)
    val snapshotSha256: String get() = extensionSha256(extensionCanonical(NativePackageCodec.code(this)))
    init {
        require(CloudStreamRepositoryFormat.repositoryUrl(repositoryUrl) == repositoryUrl)
        nativeLabel(nativeId, 128); nativeClass(entryClass)
        require(nativeVersion == null || nativeVersion >= -1)
    }
    override fun toString() = "NativePackageCode"
}

/** Exact execution selector. Private/configured main URLs never enter public source metadata. */
internal class NativeCloudStreamSelector(val className: String, val name: String, val mainUrlSha256: String) {
    val fingerprint: String get() = extensionSha256(extensionCanonical(JsonArray(listOf(className, name, mainUrlSha256).map(::JsonPrimitive))))
    init { nativeClass(className); nativeLabel(name, 128); require(EXTENSION_HASH.matches(mainUrlSha256)) }
    override fun toString() = "NativeCloudStreamSelector"
}

/** Stable parent/class/discriminator identity is separate from a configured selector and version. */
internal class NativeSourceDescription(val packageKey: String, val discriminator: String?, val selector: NativeCloudStreamSelector,
    val nativeVersion: Int?, contentKinds: Set<MediaKind>, humanLanguages: List<String>,
    capabilities: Set<String>, override val visibility: String) : SourceDescriptor {
    override val contentKinds = contentKinds.toSet()
    override val humanLanguages = humanLanguages.toList()
    override val capabilities = capabilities.toSet()
    override val engine = "cloudstream"
    override val sourceId = extensionSha256(extensionCanonical(JsonArray(listOf(engine, packageKey, selector.className, discriminator ?: "").map(::JsonPrimitive))))
    override val identity = "$engine:$sourceId"
    override val name get() = selector.name
    override val version get() = nativeVersion?.takeIf { it >= 0 }?.toString() ?: "unknown"
    override val versionCode get() = nativeVersion?.toLong() ?: -1L
    val ownerKey: String get() = extensionSha256(extensionCanonical(JsonArray(listOf("native-source-owner-v1", packageKey, identity).map(::JsonPrimitive))))
    init {
        require(EXTENSION_HASH.matches(packageKey)); discriminator?.let { nativeLabel(it, 128) }
        require(nativeVersion == null || nativeVersion >= -1)
        require(contentKinds.isNotEmpty() && contentKinds.all { it in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) })
        require(humanLanguages.size in 1..16 && humanLanguages.distinct().size == humanLanguages.size)
        humanLanguages.forEach { nativeLabel(it, 16) }
        require(capabilities.all { it in setOf("search", "detail", "episodes", "streams", "settings") })
        require(visibility in setOf("general", "adult"))
    }
    override fun toString() = "NativeSourceDescription"
}

/** Configured bindings belong to the original profile, even though code versions are device-wide. */
internal class NativeProfileDiscovery(val profileId: String, val code: NativePackageCode, val configurationRevision: Long,
    sources: List<NativeSourceDescription>) {
    val sources = sources.toList()
    init {
        validateLocalId(profileId); require(configurationRevision in 0..MAX_EXTENSION_INTEGER)
        require(sources.size in 1..128 && sources.map { it.sourceId }.distinct().size == sources.size)
        require(sources.all { it.packageKey == code.packageKey && it.nativeVersion == code.nativeVersion })
        // A repeated class requires explicit stable discrimination; never choose a display-name fallback.
        sources.groupBy { it.selector.className }.values.forEach { sameClass ->
            if (sameClass.size > 1) require(sameClass.all { it.discriminator != null })
        }
    }
    override fun toString() = "NativeProfileDiscovery"
}

internal object NativePackageCodec {
    fun code(value: NativePackageCode) = buildJsonObject {
        put("engine", "cloudstream"); put("repository", value.repositoryUrl); put("nativeId", value.nativeId); put("explicitIdentity", value.explicitIdentity)
        put("bytes", value.artifact.bytes); put("sha256", value.artifact.sha256); put("entryClass", value.entryClass)
        put("nativeVersion", value.nativeVersion?.let(::JsonPrimitive) ?: JsonNull); put("resources", value.requiresResources)
    }
    fun code(value: JsonObject): NativePackageCode {
        value.fields("engine", "repository", "nativeId", "explicitIdentity", "bytes", "sha256", "entryClass", "nativeVersion", "resources")
        require(value.getValue("engine").extensionString(32) == "cloudstream")
        return NativePackageCode(value.getValue("repository").extensionString(512), value.getValue("nativeId").extensionString(128),
            requireNotNull(value.sourceBoolean("explicitIdentity")), NativeExtensionArtifact(value.getValue("bytes").extensionInteger(1, MAX_NATIVE_EXTENSION_BYTES),
                value.getValue("sha256").extensionString(64, EXTENSION_HASH)), value.getValue("entryClass").extensionString(512), version(value.getValue("nativeVersion")),
            requireNotNull(value.sourceBoolean("resources")))
    }
    fun source(value: NativeSourceDescription) = buildJsonObject {
        put("package", value.packageKey); put("discriminator", value.discriminator?.let(::JsonPrimitive) ?: JsonNull)
        put("class", value.selector.className); put("name", value.selector.name); put("mainUrlSha256", value.selector.mainUrlSha256)
        put("nativeVersion", value.nativeVersion?.let(::JsonPrimitive) ?: JsonNull)
        put("kinds", JsonArray(value.contentKinds.map { it.name }.sorted().map(::JsonPrimitive)))
        put("languages", JsonArray(value.humanLanguages.map(::JsonPrimitive)))
        put("capabilities", JsonArray(value.capabilities.sorted().map(::JsonPrimitive))); put("visibility", value.visibility)
    }
    fun source(value: JsonObject): NativeSourceDescription {
        value.fields("package", "discriminator", "class", "name", "mainUrlSha256", "nativeVersion", "kinds", "languages", "capabilities", "visibility")
        return NativeSourceDescription(value.getValue("package").extensionString(64, EXTENSION_HASH), value.sourceText("discriminator", 128),
            NativeCloudStreamSelector(value.getValue("class").extensionString(512), value.getValue("name").extensionString(128), value.getValue("mainUrlSha256").extensionString(64, EXTENSION_HASH)),
            version(value.getValue("nativeVersion")), value.getValue("kinds").extensionStrings(3, 1, 16).map(MediaKind::valueOf).toSet(),
            value.getValue("languages").extensionStrings(16, 1, 16), value.getValue("capabilities").extensionStrings(5, 0, 16).toSet(), value.getValue("visibility").extensionString(16))
    }
    fun discovery(value: NativeProfileDiscovery) = buildJsonObject {
        put("profile", value.profileId); put("code", code(value.code)); put("configurationRevision", value.configurationRevision)
        put("sources", JsonArray(value.sources.map(::source)))
    }
    fun discovery(value: JsonObject): NativeProfileDiscovery {
        value.fields("profile", "code", "configurationRevision", "sources")
        return NativeProfileDiscovery(value.getValue("profile").extensionString(128), code(value.getValue("code").extensionObject()),
            value.getValue("configurationRevision").extensionInteger(0, MAX_EXTENSION_INTEGER), value.getValue("sources").extensionArray(128, 1).map { source(it.extensionObject()) })
    }
    private fun version(value: JsonElement): Int? {
        if (value == JsonNull) return null
        val version = (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("Invalid native version")
        require(version in -1..Int.MAX_VALUE.toLong()); return version.toInt()
    }
}

private fun nativeLabel(value: String, max: Int) { require(value.codePointCount(0, value.length) in 1..max
    && value.none { it < ' ' || it == '\u007f' } && Charsets.UTF_8.newEncoder().canEncode(value)) }
private fun nativeClass(value: String) { require(value.length in 1..512 && Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*").matches(value)) }
