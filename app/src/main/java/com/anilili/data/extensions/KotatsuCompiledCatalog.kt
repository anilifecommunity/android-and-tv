package com.anilili.data.extensions

import kotlinx.serialization.json.*
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.ParserMangaSource

internal const val KOTATSU_SOURCE_REVISION = "22e1c623c995cfd56781244a140965e70c968225"

/** Public metadata only: never an installed package, configured session or execution grant. */
internal class KotatsuSourceMetadata(source: ParserMangaSource) {
    val originalName = source.name
    val title = source.title
    val locale = source.locale
    val contentType = source.contentType.name
    val broken = source.isBroken
    // A translated label, locale, domain or code update cannot replace this original source owner.
    val sourceId = extensionSha256(extensionCanonical(buildJsonArray { add("kotatsu-source-v1"); add(originalName) }))
    val ownerKey = extensionSha256(extensionCanonical(buildJsonArray { add("compiled-source-owner-v1"); add("kotatsu"); add(sourceId) }))
    init {
        require(originalName.isNotBlank() && originalName.length <= 512 && originalName.none { it < ' ' || it == '\u007f' })
        require(title.isNotBlank() && title.length <= 1024 && title.none { it < ' ' || it == '\u007f' })
        require(locale.length <= 128 && locale.none { it < ' ' || it == '\u007f' })
    }
    override fun toString() = "KotatsuSourceMetadata"
}

/** Lazy compiled-library entry point. Inventory UI must not initialize provider classes at boot. */
internal class KotatsuCompiledCatalog private constructor(private val bundle: ParsersBundle) {
    val version = bundle.version
    val revision = bundle.revision
    val sources: List<KotatsuSourceMetadata>
    private val names: Set<String>
    init {
        check(bundle.apiVersion == 1 && version > 0 && revision.matches(Regex("[0-9a-f]{10,40}"))
            && KOTATSU_SOURCE_REVISION.startsWith(revision)) { "Compiled Comics parser contract changed" }
        val declared = bundle.sources.toList()
        check(declared.size in 1..5000 && declared.map { it.name }.distinct().size == declared.size) {
            "Compiled Comics source inventory is invalid"
        }
        sources = declared.map(::KotatsuSourceMetadata)
        names = sources.map { it.originalName }.toSet()
    }

    fun source(originalName: String): ParserMangaSource {
        require(originalName in names) { "Unknown compiled Comics source" }
        return requireNotNull(bundle.findSource(originalName)).also { check(it.name == originalName) }
    }

    /** No URLs, cookies, account data, source requests or speculative capability claims. */
    fun inventoryReceipt(): JsonObject = buildJsonObject {
        put("format", "anilife.kotatsu-compiled-inventory.v1")
        put("sourceRevision", KOTATSU_SOURCE_REVISION); put("bundleRevision", revision); put("bundleVersion", version)
        put("qualification", "Compiled metadata only; no source execution, platform minimum or live-provider acceptance.")
        put("sources", buildJsonArray { sources.forEach { source -> add(buildJsonObject {
            put("originalName", source.originalName); put("sourceId", source.sourceId); put("ownerKey", source.ownerKey)
            put("title", source.title); put("locale", source.locale); put("contentType", source.contentType); put("broken", source.broken)
        }) } })
    }

    companion object {
        // One reviewed static library. Remote parser-bundle updates are not admitted here.
        @OptIn(DirectParsersAccess::class)
        fun load(): KotatsuCompiledCatalog = KotatsuCompiledCatalog(ParsersBundleImpl)
    }
}
