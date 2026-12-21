package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.*
import com.anilili.ui.adaptive.*
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*
import kotlinx.serialization.json.*

/** Large genre catalogues stay in searchable lazy pickers, including on low-memory TVs. */
@Composable
internal fun SourceFiltersDialog(options: SourceCatalogFilters?, applied: SourceCatalogFilterSelection?, query: String,
    loading: Boolean, failure: String?, onDismiss: () -> Unit, onApply: (JsonObject) -> Unit,
    onReload: () -> Unit, onClear: () -> Unit) {
    var values by remember(options?.generation) { mutableStateOf(applied?.values ?: JsonObject(emptyMap())) }
    var picker by remember(options?.generation) { mutableStateOf<SourceSetting?>(null) }
    var message by remember(options?.generation) { mutableStateOf<String?>(null) }
    fun update(key: String, value: JsonElement) { values = JsonObject(values + (key to value)) }
    MidnightModal(onDismiss = onDismiss) {
        MidnightModalTitle("Source", "Catalogue filters", "Options are provided by this source.")
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let { MidnightInlineNotice(it) }
        message?.let { MidnightInlineNotice(it) }
        if (options != null && (values.keys.any { key -> options.schema.fields.none { it.key == key } } ||
            options.schema.fields.any { field -> values[field.key]?.let { field.value(it) != it } == true }))
            MidnightInlineNotice("Some previous selections are no longer available. Choose current options or Reset before applying.")
        if (options?.schema?.skipped?.let { it > 0 } == true)
            MidnightInlineNotice("Some source controls cannot be displayed. Their original defaults are preserved.")
        if (options != null && options.schema.fields.isEmpty()) Text("This source has no additional catalogue filters.")
        if (query.isNotEmpty() && options?.searchWithFiltersSupported == false)
            Text("This source uses text search and other filters separately. Clear the search before combining those filters.", style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(options?.schema?.fields.orEmpty(), key = { it.key }) { field ->
                if (field.type == SourceSettingType.BOOL) {
                    MidnightSettingSwitchRow(field.label, field.value(values[field.key]).jsonPrimitive.boolean,
                        { update(field.key, JsonPrimitive(it)) }, enabled = !loading)
                } else if (field.type == SourceSettingType.TEXT) {
                    val text = field.value(values[field.key]).jsonPrimitive.content
                    if (LocalAppDeviceProfile.current.isTv) TvNativeTextField(text, { update(field.key, JsonPrimitive(it.take(512))) }, field.label,
                        modifier = Modifier.fillMaxWidth(), inputType = TvTextInputType.TEXT, focusable = !loading)
                    else OutlinedTextField(text, { update(field.key, JsonPrimitive(it.take(512))) }, label = { Text(field.label) },
                        enabled = !loading, singleLine = true, modifier = Modifier.fillMaxWidth())
                } else {
                    val selected = field.value(values[field.key])
                    val label = if (selected is JsonArray) "${selected.size} selected"
                        else field.options.firstOrNull { it.value == selected.jsonPrimitive.content }?.label.orEmpty()
                    MidnightQuietAction("${field.label}: $label", { picker = field }, enabled = !loading)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MidnightQuietAction("Reset", { values = JsonObject(emptyMap()); message = null }, enabled = !loading)
            MidnightQuietAction("Reload options", onReload, enabled = !loading)
        }
        MidnightFilledAction("Apply", {
            try { onApply(values); onDismiss() }
            catch (_: Exception) { message = "These filters cannot be applied with this search. Check the year range and selections, or reload the options." }
        }, enabled = !loading && options != null)
        MidnightQuietAction("Clear applied filters", { onClear(); onDismiss() }, enabled = !loading && applied != null)
        MidnightQuietAction("Cancel", onDismiss)
    }
    picker?.let { field ->
        var search by remember(field.key, options?.generation) { mutableStateOf("") }
        val visible = remember(field, search) { field.options.filter { it.label.contains(search, ignoreCase = true) } }
        MidnightModal(onDismiss = { picker = null }) {
            MidnightModalTitle("Catalogue filters", field.label, null)
            PageSearch(search, { search = it.take(256) }, "Search options", "Clear option search", resultSummary = "${visible.size} options")
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(visible, key = { it.value }) { option ->
                    val current = field.value(values[field.key])
                    val selected = if (current is JsonArray) current.any { it.jsonPrimitive.content == option.value }
                        else current.jsonPrimitive.content == option.value
                    fun choose() {
                        if (field.type == SourceSettingType.MULTI_ENUM) {
                            val items = current.jsonArray
                            update(field.key, JsonArray(if (selected) items.filterNot { it.jsonPrimitive.content == option.value }
                                else items + JsonPrimitive(option.value)))
                        } else { update(field.key, JsonPrimitive(option.value)); picker = null }
                    }
                    if (field.type == SourceSettingType.MULTI_ENUM) MidnightSettingSwitchRow(option.label, selected, { choose() })
                    else MidnightChoiceRow(option.label, selected = selected, onSelect = ::choose)
                }
            }
            MidnightFilledAction("Done", { picker = null })
        }
    }
}
