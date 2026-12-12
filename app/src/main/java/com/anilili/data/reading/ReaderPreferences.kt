package com.anilili.data.reading

import com.anilili.data.model.MediaRef
import com.anilili.data.extensions.extensionSha256
import com.anilili.data.storage.*
import kotlinx.serialization.json.*
import java.util.Locale

/** Native display/comfort portion of the pinned reader preferences; no source or account secrets. */
internal class ReaderPreferences(private val values: JsonObject = JsonObject(emptyMap())) {
    fun value(key: String): JsonPrimitive {
        val field = requireNotNull(READER_PREFERENCE_FIELDS[key])
        if (key == "mangaBackground" && key !in values && (values["background"] as? JsonPrimitive)?.content == "dark") return JsonPrimitive("system")
        val stored = values[key] as? JsonPrimitive
        val chosen = stored?.takeIf(field.valid) ?: field.default
        return if (field.default.doubleOrNull != null) JsonPrimitive(chosen.double) else chosen
    }
    fun number(key: String) = value(key).double
    fun text(key: String) = value(key).content
    fun flag(key: String) = value(key).boolean
    fun widthFitted() = ReaderPreferences(JsonObject(values + ("fitMode" to JsonPrimitive("width"))))
    fun preloadCount(conservative: Boolean) = if (conservative) 1 else number("preloadCount").toInt()
    override fun equals(other: Any?) = other is ReaderPreferences && values == other.values
    override fun hashCode() = values.hashCode()
    override fun toString() = "ReaderPreferences"
}

internal class ReaderPreferenceField(val default: JsonPrimitive, val valid: (JsonPrimitive) -> Boolean)
private fun choice(default: String, vararg choices: String) = ReaderPreferenceField(JsonPrimitive(default)) { it.isString && it.content in choices }
private fun number(default: Double, range: ClosedFloatingPointRange<Double>) = ReaderPreferenceField(JsonPrimitive(default)) {
    !it.isString && it.doubleOrNull?.let { number -> number.isFinite() && number in range } == true
}
private fun flag(default: Boolean) = ReaderPreferenceField(JsonPrimitive(default)) { !it.isString && it.booleanOrNull != null }
private fun tapZones() = ReaderPreferenceField(JsonPrimitive("")) { it.isString && it.content.length <= ReaderTapLayout.MAXIMUM_JSON }
private fun translationLanguage(default: String) = ReaderPreferenceField(JsonPrimitive(default)) {
    it.isString && ReadingTranslationLanguages.canonicalCodeFor(it.content) == it.content
}
private fun translationColor(default: String) = ReaderPreferenceField(JsonPrimitive(default)) {
    it.isString && Regex("#[0-9a-fA-F]{8}").matches(it.content)
}

internal fun readerTranslationColor(text: String): String? {
    val value = text.trim().removePrefix("#")
    if (!Regex("[0-9a-fA-F]{6}|[0-9a-fA-F]{8}").matches(value)) return null
    return "#" + (if (value.length == 6) "FF$value" else value).uppercase(Locale.ROOT)
}

internal val READER_PREFERENCE_FIELDS = linkedMapOf(
    "fontSize" to number(16.0, 8.0..72.0), "lineHeight" to number(1.6, 1.0..3.0),
    "marginWidth" to number(20.0, 0.0..120.0), "theme" to choice("dark", "dark", "black", "sepia"),
    "fontFamily" to choice("inter", "inter", "serif", "system"), "textAlignJustify" to flag(false),
    "paragraphSpacing" to number(8.0, 0.0..64.0), "letterSpacing" to number(0.0, -2.0..12.0),
    "wordSpacing" to number(0.0, 0.0..24.0), "novelBgOpacity" to number(1.0, 0.0..1.0),
    "fitMode" to choice("contain", "contain", "width", "height", "original", "smart"),
    "readingMode" to choice("ltr", "ltr", "rtl", "vertical_paged", "vertical", "webtoon"),
    "mangaBackground" to choice("black", "black", "white", "gray", "system"),
    "colorFilter" to choice("none", "none", "grayscale", "invert", "sepia"),
    "keepScreenOn" to flag(true), "fullscreen" to flag(true), "brightness" to number(-1.0, -1.0..1.0),
    "volumeKeys" to flag(false), "invertVolumeKeys" to flag(false),
    "autoScrollSpeed" to number(3.0, 1.0..10.0), "autoScrollButton" to flag(true),
    "novelPaginated" to flag(false), "novelTextDirection" to choice("auto", "auto", "ltr", "rtl"),
    "tapZonesPaged" to tapZones(), "tapZonesScroll" to tapZones(),
    "doublePageLandscape" to flag(false),
    "cropBorders" to flag(false),
    "autoWebtoon" to flag(true), "showPageNumber" to flag(true), "webtoonPageGap" to number(0.0, 0.0..64.0),
    "preloadCount" to number(6.0, 1.0..8.0),
    "orientation" to choice("system", "system", "portrait", "landscape"),
    "translationSourceLanguage" to translationLanguage("ja"), "translationTargetLanguage" to translationLanguage("en"),
    "translationEngine" to choice("online", "online", "offline"),
    "translationProvider" to choice("google", "google", "gemini", "groq"),
    "translationFontSize" to number(14.0, 8.0..32.0),
    "translationTextColor" to translationColor("#FFFFFFFF"), "translationBackgroundColor" to translationColor("#FF000000"),
    "translationBackgroundOpacity" to number(1.0, 0.0..1.0),
)

internal data class ReaderPreferenceState(val defaults: ReaderPreferences = ReaderPreferences(),
    val effective: ReaderPreferences = ReaderPreferences(), val fitOverride: String? = null, val modeOverride: String? = null)

/** Reuses profile-local settings, retaining independent typed title fit and direction overrides. */
internal class ReaderPreferencesStore(private val database: MediaDatabase) {
    private val key = "readerPreferences"
    private fun MediaDatabase.Transaction.raw(): JsonObject {
        val raw = entity(LocalCollection.LOCAL_SETTING, key)?.value?.get("value")?.jsonPrimitive?.content ?: return JsonObject(emptyMap())
        val parsed = storageJson.parseToJsonElement(raw).jsonObject
        require(parsed["defaults"] == null || parsed["defaults"] is JsonObject) { "Invalid reader settings" }
        return parsed
    }
    private fun titleKey(ref: MediaRef, field: String) = (if (field == "fitMode") "readerFit-" else "readerMode-") +
        extensionSha256("${ref.kind}:${ref.mediaKey}".toByteArray(Charsets.UTF_8))
    suspend fun load(profile: String, ref: MediaRef? = null): ReaderPreferenceState = database.transaction(profile) {
        val raw = raw()
        val defaults = (raw["defaults"] as? JsonObject).orEmpty()
        val overrides = listOf("fitMode", "readingMode").mapNotNull { field ->
            val value = ref?.let { entity(LocalCollection.LOCAL_SETTING, titleKey(it, field))?.value?.get("value") as? JsonPrimitive }
                ?.takeIf(READER_PREFERENCE_FIELDS.getValue(field).valid)
            value?.let { field to it }
        }.toMap()
        ReaderPreferenceState(ReaderPreferences(JsonObject(defaults)), ReaderPreferences(JsonObject(defaults + overrides)),
            overrides["fitMode"]?.content, overrides["readingMode"]?.content)
    }
    suspend fun set(profile: String, field: String, value: JsonPrimitive?, ref: MediaRef? = null) {
        val definition = requireNotNull(READER_PREFERENCE_FIELDS[field])
        require(value == null || definition.valid(value))
        require(ref == null || field in setOf("fitMode", "readingMode"))
        database.transaction(profile) {
            if (ref != null) {
                val key = titleKey(ref, field)
                if (value == null) remove(LocalCollection.LOCAL_SETTING, key)
                else put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", key); put("value", value) }))
                return@transaction
            }
            writeDefaults(mapOf(field to value))
        }
    }

    suspend fun setDefaults(profile: String, changes: Map<String, JsonPrimitive?>) {
        val snapshot = changes.toMap()
        require(snapshot.isNotEmpty())
        for ((field, value) in snapshot) {
            val definition = requireNotNull(READER_PREFERENCE_FIELDS[field])
            require(value == null || definition.valid(value))
        }
        database.transaction(profile) { writeDefaults(snapshot) }
    }

    private fun MediaDatabase.Transaction.writeDefaults(changes: Map<String, JsonPrimitive?>) {
        val raw = raw()
        val defaults = (raw["defaults"] as? JsonObject).orEmpty().toMutableMap()
        for ((field, value) in changes) if (value == null) defaults.remove(field) else defaults[field] = value
        val next = JsonObject(raw + mapOf("defaults" to JsonObject(defaults)))
        put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", key); put("value", next.toString()) }))
    }
}
