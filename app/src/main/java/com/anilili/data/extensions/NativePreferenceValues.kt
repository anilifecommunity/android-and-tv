package com.anilili.data.extensions

import kotlinx.serialization.json.*

/** One type codec for encrypted preferences and the private native-settings IPC view. */
internal object NativePreferenceValues {
    fun name(value: String) = value.also {
        require(it.length in 1..512 && it.none { c -> c < ' ' || c == '\u007f' } && Charsets.UTF_8.newEncoder().canEncode(it))
    }
    private fun string(value: JsonElement): String = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.also { require(it.codePointCount(0, it.length) <= 65536 && Charsets.UTF_8.newEncoder().canEncode(it)) }
        ?: error("Invalid native preference string")
    fun decode(raw: JsonElement): Any {
        val row = raw.extensionObject(); row.fields("type", "value")
        val value = row.getValue("value")
        return when (row.getValue("type").extensionString(16)) {
            "string" -> string(value)
            "set" -> value.extensionArray(4096).map(::string).toSet()
            "int" -> integer(value).also { require(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) }.toInt()
            "long" -> integer(value)
            "float" -> (value as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull?.also { require(it.isFinite()) } ?: error("Invalid native float")
            "boolean" -> (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("Invalid native boolean")
            else -> error("Unknown native preference type")
        }
    }
    fun encode(value: Any): JsonObject {
        val (type, item) = when (value) {
            is String -> "string" to JsonPrimitive(value)
            is Int -> "int" to JsonPrimitive(value)
            is Long -> "long" to JsonPrimitive(value)
            is Float -> "float" to JsonPrimitive(value)
            is Boolean -> "boolean" to JsonPrimitive(value)
            is Set<*> -> "set" to JsonArray(value.map { require(it is String); it }.sorted().map(::JsonPrimitive))
            else -> error("Unknown native preference type")
        }
        return buildJsonObject { put("type", type); put("value", item) }.also { decode(it) }
    }
    private fun integer(value: JsonElement): Long = (value as? JsonPrimitive)?.takeUnless { it.isString }
        ?.takeIf { Regex("-?(?:0|[1-9][0-9]*)").matches(it.content) }?.longOrNull ?: error("Invalid native integer")
}
