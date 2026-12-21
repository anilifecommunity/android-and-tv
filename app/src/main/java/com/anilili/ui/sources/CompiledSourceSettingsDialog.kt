package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.CompiledSourceInventory
import com.anilili.data.extensions.CompiledSourceSettingsVisit
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun CompiledSourceSettingsDialog(source: CompiledSourceInventory, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var visit by remember { mutableStateOf<CompiledSourceSettingsVisit?>(null) }
    var values by remember { mutableStateOf(JsonObject(emptyMap())) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { visit?.let { owned -> AppGraph.cleanupNativeSources { owned.closeAndJoin() } } } }
    LaunchedEffect(source) {
        try {
            val opened = AppGraph.openCompiledSourceSettings(source)
            visit = opened; values = opened.values
        } catch (_: TimeoutCancellationException) { message = "Source settings timed out. Close and try again." }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: LinkageError) { message = "This source's settings are unavailable on this Android version." }
        catch (_: Exception) { message = "Source settings could not be opened or changed while loading. Close and try again." }
        finally { loading = false }
    }
    MidnightModal(onDismiss = { if (!saving) onDismiss() }) {
        MidnightModalTitle("Source", source.source.name, "Saved on this device for the current profile. Save applies all displayed edits together.")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { MidnightInlineNotice(it) }
            visit?.let { SourceSettingsFields(it.schema, values, saving) { edited -> values = edited } }
        }
        MidnightFilledAction(if (saving) "Saving" else "Save", {
            saving = true
            scope.launch {
                try { requireNotNull(visit).save(values); onDismiss() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { message = "Settings could not be confirmed. Some edits may have saved; close and reopen before retrying." }
                finally { saving = false }
            }
        }, enabled = !loading && !saving && visit != null && values != visit?.values)
        MidnightQuietAction("Cancel", onDismiss, enabled = !saving)
    }
}
