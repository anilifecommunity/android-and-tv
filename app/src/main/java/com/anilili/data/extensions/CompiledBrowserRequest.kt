package com.anilili.data.extensions

import okhttp3.HttpUrl

internal class SourceBrowserRequestExpired : IllegalStateException("Source verification request expired; retry the source")
internal class SourceBrowserActionRequired(val request: CompiledBrowserRequest) :
    IllegalStateException("This source needs an explicit browser interaction")

/** Ephemeral actual-invocation proof. It contains no SDK handle and is never a route or saved data. */
internal class CompiledBrowserRequest private constructor(private val original: CompiledInstalledSource,
    val authority: SourceResourceAuthority, internal val privateUrl: HttpUrl, val method: SourceMethod,
    private val clock: () -> Long) {
    private val issued = clock()
    val name get() = original.source.name
    fun requireOriginal(actual: CompiledInstalledSource) {
        requireFresh()
        check(original.profileId == actual.profileId && original.installation == actual.installation &&
            original.authoritySha256 == actual.authoritySha256 && original.configurationRevision == actual.configurationRevision) {
            "Source verification installation changed"
        }
    }
    fun requireFresh() {
        if (clock() - issued !in 0L..900_000_000_000L) throw SourceBrowserRequestExpired()
    }
    override fun toString() = "CompiledBrowserRequest"
    companion object {
        fun issue(installed: CompiledInstalledSource, authority: SourceResourceAuthority, failure: KotatsuBrowserRequired,
            method: SourceMethod, clock: () -> Long = System::nanoTime): CompiledBrowserRequest {
            require(failure.purpose == KotatsuBrowserPurpose.ACTION && failure.originalSource == installed.source.metadata.originalName)
            require(authority.profileId == installed.profileId && authority.installation == installed.installation &&
                authority.authoritySha256 == installed.authoritySha256)
            requireSourceUrl(failure.privateUrl)
            return CompiledBrowserRequest(installed, authority, failure.privateUrl, method, clock)
        }
    }
}
