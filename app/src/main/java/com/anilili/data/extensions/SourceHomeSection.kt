package com.anilili.data.extensions

import kotlinx.serialization.json.*

internal class SourceHomeSection(val id: String, val label: String, val authority: SourceResourceAuthority) {
    override fun toString() = "SourceHomeSection"
}

internal fun decodeSourceHomeSections(origin: SourceCatalogOrigin, value: JsonElement): List<SourceHomeSection> {
    val raw = (value as? JsonObject)?.get("homeSections") ?: return emptyList()
    val rows = raw as? JsonArray ?: error("Invalid source home sections")
    require(rows.size <= 128)
    val authority = requireNotNull(origin.resourceAuthority)
    return rows.map { row ->
        val fields = row.extensionObject()
        fields.fields("id", "label")
        val label = fields.getValue("label").extensionString(160).also { require(it.isNotBlank() && it.none { c -> c < ' ' }) }
        SourceHomeSection(fields.getValue("id").extensionString(64, EXTENSION_HASH), label, authority)
    }.also { require(it.map { section -> section.id }.distinct().size == it.size) }
}
