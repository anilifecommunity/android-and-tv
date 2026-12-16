package com.anilili.data.extensions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal enum class SourceSettingType { BOOL, ENUM, MULTI_ENUM, TEXT }
internal data class SourceSettingOption(val value: String, val label: String)
internal class SourceSetting(val key: String, val label: String, val type: SourceSettingType,
    val default: JsonElement, val options: List<SourceSettingOption>) {
    fun value(saved: JsonElement?): JsonElement = coerce(saved) ?: default

    private fun coerce(value: JsonElement?): JsonElement? = when (type) {
        SourceSettingType.BOOL -> (value as? JsonPrimitive)?.takeIf { !it.isString && it.booleanOrNull != null }
        SourceSettingType.TEXT -> (value as? JsonPrimitive)?.takeIf { it.isString && it.content.length <= 8192
            && Charsets.UTF_8.newEncoder().canEncode(it.content) }
        SourceSettingType.ENUM -> (value as? JsonPrimitive)?.takeIf { it.isString && options.any { option -> option.value == it.content } }
        SourceSettingType.MULTI_ENUM -> (value as? JsonArray)?.let { values -> JsonArray(values.filter { raw ->
            raw is JsonPrimitive && raw.isString && options.any { it.value == raw.content }
        }.distinct()) }
    }

    override fun toString(): String = "SourceSetting"
}

internal class SourceSettingsSchema(val fields: List<SourceSetting>, val skipped: Int) {
    fun reset(saved: JsonObject): JsonObject = JsonObject(saved.filterKeys { key -> fields.none { it.key == key } })
    override fun toString(): String = "SourceSettingsSchema"
}

/** Port of the pinned four-type schema; unsupported rows remain visible as a count, never destructive defaults. */
internal suspend fun decodeSourceSettingsSchema(value: JsonElement): SourceSettingsSchema = withContext(Dispatchers.Default) {
    fun string(value: JsonElement?, max: Int): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it.length <= max && Charsets.UTF_8.newEncoder().canEncode(it) && it.none { character -> character < ' ' || character == '\u007f' } }
    try {
        // shortcut: 128 settings and 128 options each; introduce paged forms only for larger real schemas.
        val rows = value.extensionArray(128)
        val keys = mutableSetOf<String>()
        val fields = rows.mapNotNull { raw ->
            val row = raw as? JsonObject ?: return@mapNotNull null
            val key = string(row["key"], 128)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            require(keys.add(key))
            val label = string(row["label"], 256)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val type = when (string(row["type"], 32)) {
                "bool" -> SourceSettingType.BOOL
                "enum" -> SourceSettingType.ENUM
                "multiEnum" -> SourceSettingType.MULTI_ENUM
                "text" -> SourceSettingType.TEXT
                else -> return@mapNotNull null
            }
            val rawOptions = row["options"] as? JsonArray
            require(rawOptions == null || rawOptions.size <= 128)
            val options = rawOptions.orEmpty().mapNotNull option@{ entry ->
                val option = entry as? JsonObject ?: return@option null
                val optionValue = string(option["value"], 512) ?: return@option null
                val optionLabel = string(option["label"], 256) ?: return@option null
                SourceSettingOption(optionValue, optionLabel)
            }
            require(options.map { it.value }.distinct().size == options.size)
            val fallback: JsonElement = when (type) {
                SourceSettingType.BOOL -> JsonPrimitive(false)
                SourceSettingType.TEXT -> JsonPrimitive("")
                SourceSettingType.ENUM -> options.firstOrNull()?.let { JsonPrimitive(it.value) } ?: return@mapNotNull null
                SourceSettingType.MULTI_ENUM -> if (options.isEmpty()) return@mapNotNull null else JsonArray(emptyList())
            }
            val field = SourceSetting(key, label, type, fallback, options)
            SourceSetting(key, label, type, field.value(row["default"]), options)
        }
        SourceSettingsSchema(fields, rows.size - fields.size)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { throw IllegalArgumentException("Source returned invalid settings schema") }
}
