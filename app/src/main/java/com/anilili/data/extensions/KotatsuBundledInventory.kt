package com.anilili.data.extensions

import android.content.Context
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*

internal const val KOTATSU_INVENTORY_SHA256 = "370daab530ff478d5a92aae44d79fdc43b6795beed1097709c83806f4e56e9a3"
internal const val KOTATSU_BINARY_SHA256 = "9317cab7bb5de31c28f9dd1016cbac397549d2417f0eba5e0e156b7bfd059666"

/** Signed-app public metadata; browsing it does not initialize the parser library's source enum. */
internal class KotatsuBundledInventory private constructor(val version: Long, val revision: String,
    sources: List<KotatsuSourceMetadata>) {
    val sources: List<KotatsuSourceMetadata> = java.util.Collections.unmodifiableList(sources.toList())
    private val owners = this.sources.associateBy { it.ownerKey }
    fun source(owner: String): KotatsuSourceMetadata? = owners[owner]
    override fun toString() = "KotatsuBundledInventory"

    companion object {
        fun read(context: Context): KotatsuBundledInventory {
            val bytes = context.assets.open("extensions/kotatsu-sources.json").use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size().toLong() + count <= 3 * 1024 * 1024) { "Compiled source inventory byte limit" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return decode(bytes)
        }
        fun decode(bytes: ByteArray): KotatsuBundledInventory {
            require(bytes.size in 1..3 * 1024 * 1024 && extensionSha256(bytes) == KOTATSU_INVENTORY_SHA256) { "Compiled source inventory changed" }
            val root = extensionJson(bytes, 3 * 1024 * 1024)
            root.fields("format", "sourceRevision", "bundleRevision", "bundleVersion", "qualification", "sources")
            require(root.sourceText("format", 64) == "anilife.kotatsu-compiled-inventory.v1"
                && root.sourceText("sourceRevision", 40) == KOTATSU_SOURCE_REVISION)
            val version = root.getValue("bundleVersion").extensionInteger()
            val revision = requireNotNull(root.sourceText("bundleRevision", 40))
            require(revision.matches(Regex("[a-f0-9]{10,40}")) && KOTATSU_SOURCE_REVISION.startsWith(revision))
            val sources = root.getValue("sources").extensionArray(5000, 1).map { KotatsuSourceMetadata.fromReceipt(it.extensionObject()) }
            require(sources.map { it.originalName }.distinct().size == sources.size
                && sources.map { it.ownerKey }.distinct().size == sources.size)
            return KotatsuBundledInventory(version, revision, sources)
        }
    }
}
