package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.PhysicalProgressOrigin

/** Immutable viewport meaning; no retired reader, cursor, strip, SDK lease or file is retained. */
internal class SourceImageResumeAnchor private constructor(val unit: SourceMediaUnit, val account: AccountScope,
    val origin: PhysicalProgressOrigin, val preview: Boolean, val privateSession: Boolean,
    private val pageId: String, private val fraction: Double) {
    fun resolve(actual: SourceMediaUnit, account: AccountScope, ids: List<String>): Pair<Int, Double> {
        check(actual.profileId == unit.profileId && actual.ref == unit.ref && actual.media.sourceRef == unit.media.sourceRef &&
            actual.locator == unit.locator && actual.configurationSha256 == unit.configurationSha256 && this.account == account) {
            "The reading session changed before verification completed"
        }
        val index = ids.indexOf(pageId)
        check(index >= 0 && ids.lastIndexOf(pageId) == index) { "The original page changed. Choose a chapter to continue." }
        return index to fraction
    }
    override fun toString() = "SourceImageResumeAnchor"
    companion object {
        fun capture(reader: SourceImageReaderState, page: Int, fraction: Double): SourceImageResumeAnchor {
            require(page in reader.pageIds.indices && fraction.isFinite() && fraction in 0.0..1.0)
            val id = reader.pageIds[page]
            require(id.isNotEmpty() && reader.pageIds.indexOf(id) == page && reader.pageIds.lastIndexOf(id) == page)
            val account = requireNotNull(reader.account); val origin = requireNotNull(reader.origin)
            check(origin.account == account)
            return SourceImageResumeAnchor(reader.unit, account, origin, reader.preview, reader.privateSession, id, fraction)
        }
    }
}
