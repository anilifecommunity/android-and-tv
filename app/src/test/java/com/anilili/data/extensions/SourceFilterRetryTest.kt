package com.anilili.data.extensions

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceFilterRetryTest {
    private fun field(key: String, label: String = key, default: JsonElement = JsonPrimitive(""),
        options: List<SourceSettingOption> = listOf(SourceSettingOption("a", "Action"), SourceSettingOption("b", "Drama"))) =
        SourceSetting(key, label, SourceSettingType.ENUM, default, options)

    @Test fun equivalentFreshObjectsAndReorderedOptionsKeepTheSameMeaning() {
        val before = SourceSettingsSchema(listOf(field("order"), field("tags")), 0)
        val after = SourceSettingsSchema(listOf(field("tags", options = field("tags").options.reversed()), field("order")), 0)
        assertNotSame(before.fields.first(), after.fields.last())
        assertEquals(SourceFilterRetry.fingerprint(before), SourceFilterRetry.fingerprint(after))
    }

    @Test fun removedOptionsChangedLabelsDefaultsTypesAndSkippedControlsRequireReview() {
        val original = SourceFilterRetry.fingerprint(SourceSettingsSchema(listOf(field("tags")), 0))
        val changed = listOf(
            SourceSettingsSchema(listOf(field("tags", options = listOf(SourceSettingOption("a", "Action")))), 0),
            SourceSettingsSchema(listOf(field("tags", options = listOf(SourceSettingOption("a", "Horror"), SourceSettingOption("b", "Drama")))), 0),
            SourceSettingsSchema(listOf(field("tags", default = JsonPrimitive("a"))), 0),
            SourceSettingsSchema(listOf(SourceSetting("tags", "tags", SourceSettingType.TEXT, JsonPrimitive(""), emptyList())), 0),
            SourceSettingsSchema(listOf(field("tags")), 1))
        changed.forEach { assertNotEquals(original, SourceFilterRetry.fingerprint(it)) }
    }

    @Test fun oversizedSchemaIsRejectedBeforeItCanBeRetainedForRetry() {
        assertTrue(runCatching { SourceFilterRetry.fingerprint(SourceSettingsSchema(List(129) { field("field-$it") }, 0)) }.isFailure)
        assertTrue(runCatching { SourceFilterRetry.fingerprint(SourceSettingsSchema(listOf(field("tags",
            options = List(5001) { SourceSettingOption("$it", "Genre $it") })), 0)) }.isFailure)
    }
}
