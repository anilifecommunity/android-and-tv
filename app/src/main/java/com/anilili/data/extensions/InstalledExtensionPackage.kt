package com.anilili.data.extensions

/** Metadata cached at commit for inventory; execution must use loadInstalledPackage's current authority checks. */
internal data class InstalledExtensionSource(
    val ownerKey: String,
    val baseUrl: String,
    val identity: String,
    val name: String,
    val version: String,
    val versionCode: Long,
    val entrySha256: String,
    val lifecycle: Long,
    val active: Boolean,
    val previousEntrySha256: String?,
)

/** These bytes match the supplied descriptors; publisher/lifecycle validation belongs to the registry. */
internal class ExtensionPackageBytes(val source: ExtensionPackage, code: ByteArray, licence: ByteArray, provenance: ByteArray) {
    private val code = code.also { require(it.size in 1..MAX_EXTENSION_PAYLOAD_BYTES) }.copyOf()
    private val licence = licence.also { require(it.size in 1..MAX_EXTENSION_PAYLOAD_BYTES) }.copyOf()
    private val provenance = provenance.also { require(it.size in 1..MAX_EXTENSION_PAYLOAD_BYTES) }.copyOf()

    init {
        ExtensionFeedVerifier.verifyArtifact(this.code, source.code)
        ExtensionFeedVerifier.verifyArtifact(this.licence, source.licence)
        ExtensionFeedVerifier.verifyArtifact(this.provenance, source.provenance)
    }

    fun codeBytes(): ByteArray = code.copyOf()
    fun licenceBytes(): ByteArray = licence.copyOf()
    fun provenanceBytes(): ByteArray = provenance.copyOf()
}

internal data class InstalledExtensionPackage(val installation: InstalledExtensionSource, val artifacts: ExtensionPackageBytes, val authoritySha256: String)

internal data class ExtensionSourceReview(
    val repository: ExtensionRepositoryRecord,
    val source: ExtensionPackage,
    val ownerKey: String,
    val installation: InstalledExtensionSource?,
)
