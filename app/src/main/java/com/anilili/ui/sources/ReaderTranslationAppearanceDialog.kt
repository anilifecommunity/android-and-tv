package com.anilili.ui.sources

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anilili.data.AppGraph
import com.anilili.data.reading.*
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private val translationAppearanceLabels = linkedMapOf("translationFontSize" to "Text size", "translationTextColor" to "Text colour",
    "translationBackgroundColor" to "Bubble colour", "translationBackgroundOpacity" to "Bubble opacity")

@Composable
internal fun ReaderTranslationAppearanceDialog(page: ReaderTranslationPage, onClose: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val (state, failed) = readerPreferencesState(page.owner.unit, attempt)
    val prefs = state?.defaults
    var selected by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    fun save(values: Map<String, JsonPrimitive?>) {
        if (saving) return
        saving = true; message = null
        job = scope.launch {
            try { page.verify(); AppGraph.readerPreferences.setDefaults(page.owner.unit.profileId, values) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "Appearance could not be saved. Check storage and retry." }
            finally { saving = false }
        }
    }
    fun close() { scope.launch { job?.join(); onClose() } }
    MidnightPage(onDismiss = ::close) {
        Text("Translation appearance", style = MaterialTheme.typography.titleLarge)
        Text("Saved for this profile. Long translations may scale down to fit; full text remains available.")
        if (prefs == null) {
            if (failed) {
                MidnightInlineNotice("Appearance settings could not be loaded.")
                MidnightQuietAction("Retry", { attempt++ })
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.weight(1f))
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                val background = Color(prefs.text("translationBackgroundColor").removePrefix("#").toLong(16).toInt())
                    .copy(alpha = prefs.number("translationBackgroundOpacity").toFloat())
                Box(Modifier.fillMaxWidth().background(background).padding(16.dp)) {
                    Text("Translation preview", color = Color(prefs.text("translationTextColor").removePrefix("#").toLong(16).toInt()),
                        fontSize = prefs.number("translationFontSize").toFloat().sp, fontWeight = FontWeight.SemiBold)
                }
            }
            translationAppearanceLabels.forEach { (field, label) -> item(key = field) {
                val value = if (field == "translationBackgroundOpacity") "${(prefs.number(field) * 100).toInt()}%" else prefs.value(field).content
                MidnightSettingRow(label, value = value, enabled = !saving, onClick = { selected = field })
            } }
            item { MidnightQuietAction("Reset appearance", { save(translationAppearanceLabels.keys.associateWith { null }) }, enabled = !saving) }
            if (saving) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            message?.let { item { MidnightInlineNotice(it) } }
        }
        MidnightQuietAction("Back", ::close)
    }
    selected?.let { field -> if (prefs != null) {
        if (field.endsWith("Color")) ReaderTranslationColourDialog(translationAppearanceLabels.getValue(field), prefs.text(field), {
            selected = null; save(mapOf(field to JsonPrimitive(it)))
        }, { selected = null })
        else {
            val values = if (field == "translationFontSize") (8..32).map { JsonPrimitive(it.toDouble()) }
                else (0..20).map { JsonPrimitive(it / 20.0) }
            MidnightChoicePicker("Translation", translationAppearanceLabels.getValue(field), values, prefs.value(field),
                { value -> if (field == "translationFontSize") value.double.toInt().toString() else "${(value.double * 100).toInt()}%" },
                { selected = null; save(mapOf(field to it)) }, onDismiss = { selected = null })
        }
    } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderTranslationColourDialog(title: String, initial: String, onSave: (String) -> Unit, onClose: () -> Unit) {
    var value by remember { mutableStateOf(initial) }
    val parsed = readerTranslationColor(value)
    MidnightModal(onDismiss = onClose) {
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        SourceManagementField("Colour (#RRGGBB or #AARRGGBB)", value, { value = it.take(16) })
        if (parsed != null) Box(Modifier.fillMaxWidth().height(48.dp).background(Color(parsed.removePrefix("#").toLong(16).toInt())))
        else MidnightInlineNotice("Enter six colour digits, or eight with opacity first.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("#FFFFFFFF", "#FF000000", "#FFFFE082", "#FF80CBC4", "#FF90CAF9", "#FFEF9A9A").forEach { color ->
                MidnightQuietAction(color, { value = color })
            }
        }
        }
        MidnightFilledAction("Apply", { parsed?.let(onSave) }, enabled = parsed != null)
        MidnightQuietAction("Cancel", onClose)
    }
}
