package com.anilili.data.extensions

/** Verified staging bytes, not installation authority; commit must recheck current trust and lifecycle. */
internal class StagedExtensionPackage(
    repository: ExtensionRepositoryRecord,
    envelope: ByteArray,
    identity: String,
    expectedEntrySha256: String,
    val ownerKey: String,
    val expectedInstallationLifecycle: Long,
    code: ByteArray,
    licence: ByteArray,
    provenance: ByteArray,
    now: Long,
) {
    val repository = repository.copy(trust = repository.trust.copy(
        publicKeys = repository.trust.publicKeys.toMap(), revokedKeyIds = repository.trust.revokedKeyIds.toSet()))
    private val envelope = envelope.also { require(it.size in 1..MAX_EXTENSION_ENVELOPE_BYTES) }.copyOf()
    val source: ExtensionPackage
    val artifacts: ExtensionPackageBytes
    val envelopeSha256: String = extensionSha256(this.envelope)
    val sequence: Long

    init {
        require(this.repository.active && this.repository.lifecycle in 1..MAX_EXTENSION_INTEGER)
        require(EXTENSION_HASH.matches(ownerKey) && expectedInstallationLifecycle in 0..MAX_EXTENSION_INTEGER)
        require(this.repository.envelopeSha256 == envelopeSha256) { "Staged repository generation changed" }
        val feed = ExtensionFeedVerifier.accept(this.envelope, this.repository.trust, now)
        source = requireNotNull(feed.packages.singleOrNull { it.identity == identity }) { "Source offer is unavailable" }
        require(source.entrySha256 == expectedEntrySha256) { "Source offer changed" }
        sequence = feed.state.sequence
        artifacts = ExtensionPackageBytes(source, code, licence, provenance)
    }

    fun envelopeBytes(): ByteArray = envelope.copyOf()
    fun codeBytes(): ByteArray = artifacts.codeBytes()
    fun licenceBytes(): ByteArray = artifacts.licenceBytes()
    fun provenanceBytes(): ByteArray = artifacts.provenanceBytes()
}
