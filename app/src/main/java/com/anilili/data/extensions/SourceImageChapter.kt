package com.anilili.data.extensions

import java.io.Closeable
import java.io.OutputStream
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Private engine resource, admitted by the session controller before it reaches an image consumer.
 * Implementations retain their original source/profile/configuration and close actual engine work.
 * This interface is not execution authority and never permits a script to supply native images.
 */
internal interface SourceImageChapter : Closeable {
    /** Opaque lease generation participates in private cache ownership, never a reusable token. */
    val generation: String
    fun bind(owner: SourceResourceAuthority, verify: suspend () -> Unit, onClose: () -> Unit)
    fun images(): List<SourcePageImage>
    suspend fun validate()
    suspend fun copy(index: Int, output: OutputStream)
    suspend fun closeAndJoin()
}

/** Ephemeral page handle. Original stable page identity stays in SourcePageImage, not this index. */
internal class SourceImagePage(val chapter: SourceImageChapter, val index: Int) {
    init { require(index >= 0) }
    override fun toString() = "OwnedSourceImagePage"
}

private fun ownedChapters(pages: List<SourcePageImage>): List<SourceImageChapter> {
    // Equal title/chapter metadata can still hold distinct leases which must each be released.
    val seen = Collections.newSetFromMap(IdentityHashMap<SourceImageChapter, Boolean>())
    return pages.mapNotNull { it.native?.chapter }.filter { seen.add(it) }
}

internal fun closeSourcePageResources(pages: List<SourcePageImage>) { ownedChapters(pages).forEach { it.close() } }
internal suspend fun closeSourcePageResourcesAndJoin(pages: List<SourcePageImage>) {
    val owners = ownedChapters(pages)
    owners.forEach { it.close() }
    owners.forEach { it.closeAndJoin() }
}
