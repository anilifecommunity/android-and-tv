package com.anilili.data.extensions

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add

/** An ephemeral catalogue window, never a portable locator or a source's mutable page counter. */
internal class SourceCatalogRequest(val owner: String, val route: String, val method: SourceMethod,
    query: String, category: String, sectionId: String?, filters: String? = null) {
    init { require(method == SourceMethod.SEARCH || method == SourceMethod.POPULAR) }
    val fingerprint = extensionSha256(buildJsonArray {
        add(owner); add(route); add(method.name); add(query); add(category); add(sectionId); add(filters)
    }.toString().toByteArray(Charsets.UTF_8))
    override fun toString() = "SourceCatalogRequest"
}

/** The repository issues this only after a verified result. Filtering/dedup never advances it. */
internal class SourceCatalogContinuation private constructor(
    private val requestFingerprint: String,
    val method: SourceMethod,
    val nextPage: Int,
    val rawOffset: Int,
    val authority: SourceResourceAuthority,
) {
    fun requireRequest(request: SourceCatalogRequest, page: Int) {
        require(page == nextPage && request.fingerprint == requestFingerprint && request.method == method
            && request.owner == authority.installation.ownerKey) { "Catalogue continuation changed" }
    }
    override fun toString() = "SourceCatalogContinuation"

    companion object {
        fun after(request: SourceCatalogRequest, authority: SourceResourceAuthority, page: Int,
            previousOffset: Int, rawCount: Int, hasMore: Boolean?): SourceCatalogContinuation? {
            require(page in 1..10_000 && previousOffset in 0..3_000_000 && rawCount in 0..300)
            require(authority.installation.ownerKey == request.owner)
            if (page == 10_000 || hasMore == false || hasMore == null && rawCount == 0) return null
            val offset = previousOffset + rawCount // bounded operands cannot overflow Int
            require(offset <= 3_000_000)
            return SourceCatalogContinuation(request.fingerprint, request.method, page + 1, offset, authority)
        }
    }
}
