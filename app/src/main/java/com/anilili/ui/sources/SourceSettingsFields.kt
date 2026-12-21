package com.anilili.ui.sources

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import com.anilili.data.extensions.*
import com.anilili.ui.adaptive.*
import com.anilili.ui.dialogs.*
import kotlinx.serialization.json.*

/** Shared phone/TV controls; storage and execution authority remain with each original owner. */
@Composable
internal fun SourceSettingsFields(form: SourceSettingsSchema, values: JsonObject, saving: Boolean,
    onValues: (JsonObject) -> Unit) {
    var reveal by remember { mutableStateOf(false) }
    fun update(key: String, value: JsonElement) = onValues(JsonObject(values + (key to value)))
    if (form.skipped > 0) MidnightInlineNotice("${form.skipped} unsupported settings could not be displayed. Existing saved values are preserved.")
    if (form.fields.isEmpty()) Text("This source has no editable settings.")
    if (form.fields.any { it.type == SourceSettingType.TEXT }) MidnightSettingSwitchRow("Show text values", reveal, { reveal = it }, enabled = !saving)
    form.fields.forEach { field ->
        val value = field.value(values[field.key])
        when (field.type) {
            SourceSettingType.BOOL -> MidnightSettingSwitchRow(field.label, value.jsonPrimitive.boolean,
                { update(field.key, JsonPrimitive(it)) }, enabled = !saving)
            SourceSettingType.TEXT -> {
                if (LocalAppDeviceProfile.current.isTv) {
                    Text(field.label, style = MaterialTheme.typography.labelMedium)
                    TvNativeTextField(value.jsonPrimitive.content, { if (!saving) update(field.key, JsonPrimitive(it.take(8192))) }, field.label,
                        modifier = Modifier.fillMaxWidth(), inputType = if (reveal) TvTextInputType.TEXT else TvTextInputType.PASSWORD, focusable = !saving)
                } else OutlinedTextField(value.jsonPrimitive.content, { update(field.key, JsonPrimitive(it.take(8192))) },
                    label = { Text(field.label) }, enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation())
            }
            SourceSettingType.ENUM, SourceSettingType.MULTI_ENUM -> {
                Text(field.label, style = MaterialTheme.typography.titleSmall)
                field.options.forEach { option ->
                    val selected = if (field.type == SourceSettingType.ENUM) value.jsonPrimitive.content == option.value
                        else value.jsonArray.any { it.jsonPrimitive.content == option.value }
                    MidnightSettingSwitchRow(option.label, selected, { checked ->
                        if (field.type == SourceSettingType.ENUM) update(field.key, JsonPrimitive(option.value))
                        else update(field.key, JsonArray(if (checked) (value.jsonArray + JsonPrimitive(option.value)).distinct()
                            else value.jsonArray.filterNot { it.jsonPrimitive.content == option.value }))
                    }, enabled = !saving && (field.type != SourceSettingType.ENUM || !selected))
                }
            }
        }
    }
    MidnightQuietAction("Reset displayed settings to defaults", { onValues(form.reset(values)) }, enabled = !saving && form.fields.isNotEmpty())
}
