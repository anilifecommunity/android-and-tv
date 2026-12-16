@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.anilili.data.extensions

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.longOrNull

internal const val MAX_EXTENSION_INTEGER = 9_007_199_254_740_991L
internal val EXTENSION_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
internal val EXTENSION_HASH = Regex("[0-9a-f]{64}")
private val INTEGER_LITERAL = Regex("0|[1-9][0-9]*")

/** Duplicate keys must be rejected before a platform JSON map can discard them. */
internal fun extensionJson(bytes: ByteArray, limit: Int): JsonObject {
    require(bytes.size in 1..limit) { "Extension JSON byte limit" }
    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    require(!text.startsWith('\uFEFF')) { "Extension JSON BOM" }
    var remaining = 200_000
    fun read(reader: JsonReader, depth: Int): JsonElement {
        require(depth <= 32 && --remaining >= 0) { "Extension JSON complexity limit" }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val fields = linkedMapOf<String, JsonElement>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(Charsets.UTF_8.newEncoder().canEncode(key) && !fields.containsKey(key)) { "Invalid or duplicate extension JSON key" }
                    fields[key] = read(reader, depth + 1)
                }
                reader.endObject()
                JsonObject(fields)
            }
            JsonToken.BEGIN_ARRAY -> {
                val values = mutableListOf<JsonElement>()
                reader.beginArray()
                while (reader.hasNext()) values += read(reader, depth + 1)
                reader.endArray()
                JsonArray(values)
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString().also {
                require(Charsets.UTF_8.newEncoder().canEncode(it)) { "Invalid extension JSON Unicode" }
            })
            JsonToken.NUMBER -> {
                val number = reader.nextString()
                if (number.any { it == '.' || it == 'e' || it == 'E' }) {
                    require(number.toDoubleOrNull()?.isFinite() == true) { "Non-finite extension JSON number" }
                }
                JsonUnquotedLiteral(number)
            }
            JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
            JsonToken.NULL -> { reader.nextNull(); JsonNull }
            else -> error("Invalid extension JSON token")
        }
    }
    return JsonReader(StringReader(text)).use { reader ->
        reader.isLenient = false
        val value = read(reader, 0)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing extension JSON" }
        value.extensionObject()
    }
}

internal fun JsonElement.extensionObject(): JsonObject = this as? JsonObject ?: error("Expected extension object")
internal fun JsonObject.fields(vararg expected: String) {
    require(keys == expected.toSet()) { "Unexpected extension fields" }
}
internal fun JsonElement.extensionString(max: Int, pattern: Regex? = null): String {
    val primitive = this as? JsonPrimitive ?: error("Expected extension string")
    require(primitive.isString) { "Expected extension string" }
    return primitive.content.also {
        require(it.codePointCount(0, it.length) in 1..max && (pattern == null || pattern.matches(it))) { "Invalid extension string" }
    }
}
internal fun JsonElement.extensionInteger(min: Long = 1, max: Long = MAX_EXTENSION_INTEGER): Long {
    val primitive = this as? JsonPrimitive ?: error("Expected extension integer")
    require(!primitive.isString && INTEGER_LITERAL.matches(primitive.content)) { "Expected integer literal" }
    return requireNotNull(primitive.longOrNull).also { require(it in min..max) { "Extension integer outside bounds" } }
}
internal fun JsonElement.extensionArray(max: Int, min: Int = 0): JsonArray = (this as? JsonArray
    ?: error("Expected extension array")).also { require(it.size in min..max) { "Extension array outside bounds" } }
internal fun JsonElement.extensionStrings(max: Int, min: Int, length: Int, pattern: Regex? = null): List<String> =
    extensionArray(max, min).map { it.extensionString(length, pattern) }.also {
        require(it.distinct().size == it.size) { "Duplicate extension array value" }
    }
internal fun extensionSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }
internal fun extensionHex(value: String): ByteArray = ByteArray(value.length / 2) { index ->
    value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
}

// Accepted package/state field names are ASCII; sorted compact UTF-8 matches the producer.
internal fun extensionCanonical(value: JsonElement): ByteArray {
    fun sorted(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.toSortedMap().mapValues { sorted(it.value) })
        is JsonArray -> JsonArray(element.map(::sorted))
        else -> element
    }
    return sorted(value).toString().toByteArray(Charsets.UTF_8)
}
