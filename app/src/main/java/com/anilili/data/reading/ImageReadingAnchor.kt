package com.anilili.data.reading

import com.anilili.data.extensions.SourcePageImage
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.extensionSha256
import com.anilili.data.storage.storageJson
import java.util.Locale
import kotlinx.serialization.json.*

internal val IMAGE_PAGE_ID = Regex("image-sha256-[0-9a-f]{64}")

/** Opaque resource identity plus duplicate occurrence; order changes never merge distinct pages. */
internal fun sourcePageIds(pages: List<SourcePageImage>): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return pages.map { page ->
        val canonical = buildJsonArray {
            add(page.url)
            page.headers.names().map { it.lowercase(Locale.ROOT) }.sorted().forEach { name ->
                add(buildJsonArray { add(name); add(buildJsonArray { page.headers.values(name).forEach { add(it) } }) })
            }
        }.toString()
        val digest = extensionSha256(canonical.toByteArray(Charsets.UTF_8))
        val occurrence = occurrences.getOrDefault(digest, 0)
        occurrences[digest] = occurrence + 1
        "image-sha256-" + extensionSha256("$digest:$occurrence".toByteArray(Charsets.UTF_8))
    }
}

/** Layout/cache keys include the chapter; portable progress keeps the original page identity. */
internal fun sourceStripPageIds(unit: SourceMediaUnit, pageIds: List<String>): List<String> {
    require(pageIds.size in 1..2000 && pageIds.distinct().size == pageIds.size && pageIds.all(IMAGE_PAGE_ID::matches))
    val chapter = buildJsonArray {
        add(unit.profileId); add(unit.configurationSha256); add(storageJson.encodeToJsonElement(unit.media.target)); add(unit.unitId)
    }
    return pageIds.map { pageId -> "image-sha256-" + extensionSha256(buildJsonArray {
        add(chapter); add(pageId)
    }.toString().toByteArray(Charsets.UTF_8)) }
}

/** sectionId remains an opaque anchor; readingFraction always measures the entire chapter. */
internal fun imageReadingAnchor(pageId: String, fraction: Double): String {
    require(IMAGE_PAGE_ID.matches(pageId) && fraction.isFinite() && fraction in 0.0..1.0)
    return "$pageId@$fraction"
}

internal fun parseImageReadingAnchor(value: String?): Pair<String, Double>? {
    if (value == null || value.length > 128) return null
    val parts = value.split('@')
    if (parts.size != 2 || !IMAGE_PAGE_ID.matches(parts[0])) return null
    val fraction = parts[1].toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 } ?: return null
    return parts[0] to fraction
}
