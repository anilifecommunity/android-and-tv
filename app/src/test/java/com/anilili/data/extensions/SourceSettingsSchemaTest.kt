package com.anilili.data.extensions

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceSettingsSchemaTest {
    @Test fun adaptedSchemaMatchesItsPinnedSourceReceipt() {
        val entry = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("settingsPorts").jsonArray.single().jsonObject
        assertEquals("a3e1a4908966669d3a3d874b1e381d8ae352ddebe889bec3485087e01d02d5b2", entry.getValue("originalSha256").jsonPrimitive.content)
        assertEquals(entry.getValue("adaptedSha256").jsonPrimitive.content,
            extensionSha256(java.io.File("../" + entry.getValue("target").jsonPrimitive.content).readBytes()))
    }

    private fun row(key: String, type: String, default: JsonElement = JsonNull) = buildJsonObject {
        put("key", key); put("label", key); put("type", type); put("default", default)
        put("options", JsonArray(listOf("en", "ja").map { value -> buildJsonObject { put("value", value); put("label", value) } }))
    }

    @Test fun fourPinnedTypesCoerceDefaultsAndSavedValuesWithoutSeedingUntouchedKeys() = runBlocking<Unit> {
        val schema = decodeSourceSettingsSchema(JsonArray(listOf(row("enabled", "bool", JsonPrimitive("true")),
            row("language", "enum", JsonPrimitive("unknown")), row("languages", "multiEnum", JsonArray(listOf(JsonPrimitive("ja"), JsonPrimitive(1)))),
            row("token", "text", JsonPrimitive("private-fixture")))))
        assertEquals(0, schema.skipped)
        assertEquals(JsonPrimitive(false), schema.fields[0].value(null))
        assertEquals(JsonPrimitive(true), schema.fields[0].value(JsonPrimitive(true)))
        assertEquals(JsonPrimitive("en"), schema.fields[1].value(JsonPrimitive("unknown")))
        assertEquals(JsonArray(listOf(JsonPrimitive("ja"))), schema.fields[2].value(null))
        assertEquals(JsonArray(listOf(JsonPrimitive("en"))), schema.fields[2].value(JsonArray(listOf(JsonPrimitive("en"), JsonPrimitive("en"), JsonPrimitive("missing")))))
        assertEquals(JsonPrimitive("private-fixture"), schema.fields[3].value(JsonPrimitive(5)))
        assertFalse(schema.fields[3].toString().contains("private-fixture"))
        val saved = buildJsonObject { put("token", "secret"); put("future", buildJsonObject { put("keep", true) }) }
        assertEquals(buildJsonObject { put("future", saved.getValue("future")) }, schema.reset(saved))
        assertEquals(JsonObject(emptyMap()), schema.reset(JsonObject(emptyMap())))
    }

    @Test fun unsupportedRowsAreCountedAndAmbiguousOrUnboundedSchemasFailClosed() = runBlocking<Unit> {
        val valid = row("ok", "text")
        val schema = decodeSourceSettingsSchema(JsonArray(listOf(valid, JsonNull, row("future", "number"))))
        assertEquals(1, schema.fields.size); assertEquals(2, schema.skipped)
        for (raw in listOf(JsonNull, JsonArray(listOf(valid, valid)), JsonArray(List(129) { valid }))) {
            try { decodeSourceSettingsSchema(raw); fail("Ambiguous or unbounded schema accepted") }
            catch (failure: IllegalArgumentException) { assertEquals("Source returned invalid settings schema", failure.message) }
        }
        val emptyEnum = JsonObject(row("enum", "enum") + ("options" to JsonArray(emptyList())))
        assertEquals(1, decodeSourceSettingsSchema(JsonArray(listOf(emptyEnum))).skipped)
    }
}
