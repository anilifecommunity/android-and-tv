package com.anilili.data.extensions

import kotlinx.serialization.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class SourceFilterRetryChanged : IllegalStateException("Source filters changed; review current options")
/** Retains only immutable selection meaning while browser admission retires live filter windows. */
internal class SourceFilterRetry private constructor(private val authority: SourceResourceAuthority,
    private val schema: String, private val values: JsonObject) {
    suspend fun restore(options: SourceCatalogFilters, query: String): SourceCatalogFilterSelection {
        options.validate()
        val current = options.resources()
        check(current.profileId == authority.profileId && current.installation == authority.installation &&
            current.authoritySha256 == authority.authoritySha256 && current.configurationSha256 == authority.configurationSha256)
        val selected = withContext(Dispatchers.Default) {
            if (options !is KotatsuCatalogFilters || schema != fingerprint(options.schema)) throw SourceFilterRetryChanged()
            try { options.select(values, query) } catch (_: IllegalArgumentException) { throw SourceFilterRetryChanged() }
        }
        options.validate()
        return selected
    }
    override fun toString() = "SourceFilterRetry"
    companion object {
        suspend fun capture(selection: SourceCatalogFilterSelection): SourceFilterRetry {
            require(selection.snapshot is KotatsuCatalogFilters)
            selection.snapshot.validate()
            val authority = selection.snapshot.resources()
            val retained = withContext(Dispatchers.Default) { SourceFilterRetry(authority, fingerprint(selection.snapshot.schema),
                extensionJson(extensionCanonical(selection.values), 64 * 1024)) }
            selection.snapshot.validate()
            return retained
        }
        internal fun fingerprint(schema: SourceSettingsSchema): String {
            require(schema.fields.size <= 128 && schema.fields.sumOf { it.options.size } <= 5000)
            val bytes = extensionCanonical(buildJsonObject {
                put("skipped", schema.skipped)
                put("fields", buildJsonArray { schema.fields.sortedBy { it.key }.forEach { field -> add(buildJsonObject {
                    put("key", field.key); put("label", field.label); put("type", field.type.name); put("default", field.default)
                    put("options", buildJsonArray { field.options.sortedBy { it.value }.forEach { option -> add(buildJsonArray {
                        add(option.value); add(option.label)
                    }) } })
                }) } })
            })
            require(bytes.size <= 1024 * 1024)
            return extensionSha256(bytes)
        }
    }
}
