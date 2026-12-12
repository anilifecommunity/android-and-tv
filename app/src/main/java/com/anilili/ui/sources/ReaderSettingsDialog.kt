package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.MediaKind
import com.anilili.data.profiles.Profiles
import com.anilili.data.reading.ReaderPreferenceState
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private val readerLabels = linkedMapOf("fontSize" to "Text size", "lineHeight" to "Line spacing", "marginWidth" to "Side margins",
    "theme" to "Page theme", "fontFamily" to "Font", "textAlignJustify" to "Justify text", "paragraphSpacing" to "Paragraph spacing",
    "letterSpacing" to "Letter spacing", "wordSpacing" to "Word spacing", "novelBgOpacity" to "Background tone",
    "fitMode" to "Default page fit", "readingMode" to "Page direction", "mangaBackground" to "Page background", "colorFilter" to "Colour filter", "cropBorders" to "Crop flat image borders",
    "autoWebtoon" to "Detect long-strip chapters", "showPageNumber" to "Show page counter", "webtoonPageGap" to "Gap between strip pages", "preloadCount" to "Pages to read ahead",
    "keepScreenOn" to "Keep screen awake", "fullscreen" to "Hide system bars", "brightness" to "Brightness", "orientation" to "Orientation",
    "volumeKeys" to "Use volume keys to read", "invertVolumeKeys" to "Reverse volume reading keys",
    "autoScrollSpeed" to "Auto-scroll speed", "autoScrollButton" to "Show auto-scroll control",
    "novelPaginated" to "Book pages for novels", "novelTextDirection" to "Novel text direction", "doublePageLandscape" to "Two pages in landscape")
private val readerChoices = mapOf(
    "fontSize" to (8..72 step 2).map { JsonPrimitive(it) },
    "lineHeight" to (10..30 step 2).map { JsonPrimitive(it / 10.0) },
    "marginWidth" to listOf(0, 8, 12, 20, 24, 32, 48, 64, 80, 120).map(::JsonPrimitive),
    "paragraphSpacing" to listOf(0, 4, 8, 12, 16, 24, 32, 64).map(::JsonPrimitive),
    "letterSpacing" to listOf(-2.0, -1.0, 0.0, .5, 1.0, 2.0, 4.0, 8.0, 12.0).map(::JsonPrimitive),
    "wordSpacing" to listOf(0, 1, 2, 4, 8, 12, 24).map(::JsonPrimitive),
    "novelBgOpacity" to (0..10).map { JsonPrimitive(it / 10.0) },
    "brightness" to listOf(JsonPrimitive(-1)) + (0..10).map { JsonPrimitive(it / 10.0) },
    "autoScrollSpeed" to (1..10).map { JsonPrimitive(it) },
    "webtoonPageGap" to listOf(0, 2, 4, 8, 12, 16, 24, 32, 48, 64).map(::JsonPrimitive),
    "preloadCount" to (1..8).map(::JsonPrimitive),
    "theme" to listOf("dark", "black", "sepia").map(::JsonPrimitive),
    "fontFamily" to listOf("inter", "serif", "system").map(::JsonPrimitive),
    "fitMode" to listOf("contain", "width", "height", "original", "smart").map(::JsonPrimitive),
    "readingMode" to listOf("ltr", "rtl", "vertical_paged", "vertical", "webtoon").map(::JsonPrimitive),
    "novelTextDirection" to listOf("auto", "ltr", "rtl").map(::JsonPrimitive),
    "mangaBackground" to listOf("black", "white", "gray", "system").map(::JsonPrimitive),
    "colorFilter" to listOf("none", "grayscale", "invert", "sepia").map(::JsonPrimitive),
    "orientation" to listOf("system", "portrait", "landscape").map(::JsonPrimitive),
).mapValues { (_, options) -> options.map { if (!it.isString && it.doubleOrNull != null) JsonPrimitive(it.double) else it } }
private fun label(value: JsonPrimitive, field: String) = when {
    field == "brightness" && value.content in setOf("-1", "-1.0") -> "System"
    value.content == "true" -> "On"
    value.content == "false" -> "Off"
    value.content == "inherit" -> "Follow profile default"
    value.content == "ltr" -> "Left to right"
    value.content == "rtl" -> "Right to left"
    value.content == "vertical_paged" -> "Vertical pages"
    value.content == "vertical" -> "Continuous vertical"
    value.content == "webtoon" -> "Webtoon strip"
    else -> value.content.replaceFirstChar { it.uppercaseChar() }
}

@Composable
internal fun ReaderSettingsDialog(unit: SourceMediaUnit, state: ReaderPreferenceState, onClose: () -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var tapZonesOpen by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val novel = unit.media.kind == MediaKind.NOVEL
    val fields = (if (novel) readerLabels.keys.filter { it !in setOf("fitMode", "readingMode", "mangaBackground", "colorFilter", "doublePageLandscape", "autoWebtoon", "showPageNumber", "webtoonPageGap", "preloadCount") }
        else listOf("fitMode", "readingMode", "autoWebtoon", "doublePageLandscape", "cropBorders", "webtoonPageGap", "showPageNumber", "preloadCount", "mangaBackground", "colorFilter", "keepScreenOn", "fullscreen", "brightness", "orientation", "volumeKeys", "invertVolumeKeys", "autoScrollSpeed", "autoScrollButton"))
        .filter { it !in setOf("orientation", "volumeKeys", "invertVolumeKeys") || !AppGraph.isTv }
    fun save(field: String, value: JsonPrimitive) {
        if ((Profiles.activeId.value ?: "default") != unit.profileId || saving) return
        saving = true; failed = false
        scope.launch {
            try {
                if (field == "titleFit") AppGraph.readerPreferences.set(unit.profileId, "fitMode", value.takeUnless { it.content == "inherit" }, unit.media)
                else if (field == "titleMode") AppGraph.readerPreferences.set(unit.profileId, "readingMode", value.takeUnless { it.content == "inherit" }, unit.media)
                else AppGraph.readerPreferences.set(unit.profileId, field, value)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }
    MidnightPage(onDismiss = onClose) {
        Text("Reader settings", style = MaterialTheme.typography.headlineSmall)
        Text("Defaults apply to this profile's readers.")
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!AppGraph.isTv) item {
                MidnightSettingRow("Tap zones", description = "Choose what each area of a reader page does.", enabled = !saving,
                    onClick = { tapZonesOpen = true })
            }
            if (!novel) item {
                MidnightSettingRow("Page fit for this title", value = state.fitOverride ?: "Follow profile default", enabled = !saving,
                    onClick = { selected = "titleFit" })
                MidnightSettingRow("Page direction for this title", value = state.modeOverride?.let { label(JsonPrimitive(it), "readingMode") } ?: "Follow profile default",
                    enabled = !saving, onClick = { selected = "titleMode" })
            }
            items(fields, key = { it }) { field ->
                MidnightSettingRow(readerLabels.getValue(field), value = label(state.defaults.value(field), field), enabled = !saving,
                    description = if (field == "preloadCount") "Low-memory devices use one page of read-ahead." else null,
                    onClick = { selected = field })
            }
            if (failed) item { MidnightInlineNotice("Reader settings could not be saved. Check available storage and retry.") }
        }
        MidnightQuietAction("Close", onClose)
    }
    if (tapZonesOpen) ReaderTapZonesDialog(state.defaults, saving, failed, ::save, { tapZonesOpen = false })
    selected?.let { field ->
        val values = if (field in setOf("titleFit", "titleMode")) listOf(JsonPrimitive("inherit")) + readerChoices.getValue(if (field == "titleFit") "fitMode" else "readingMode")
            else readerChoices[field] ?: listOf(JsonPrimitive(true), JsonPrimitive(false))
        val current = when (field) { "titleFit" -> JsonPrimitive(state.fitOverride ?: "inherit"); "titleMode" -> JsonPrimitive(state.modeOverride ?: "inherit"); else -> state.defaults.value(field) }
        val title = when (field) { "titleFit" -> "Page fit for this title"; "titleMode" -> "Page direction for this title"; else -> readerLabels.getValue(field) }
        MidnightChoicePicker("Reader", title, values, current,
            { label(it, field) }, { save(field, it) }, onDismiss = { selected = null })
    }
}
