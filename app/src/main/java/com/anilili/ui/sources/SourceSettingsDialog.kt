package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun SourceSettingsDialog(installation: InstalledExtensionSource, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val profile = remember { Profiles.activeId.value ?: "default" }
    var authority by remember { mutableStateOf<String?>(null) }
    var schema by remember { mutableStateOf<SourceSettingsSchema?>(null) }
    var original by remember { mutableStateOf(JsonObject(emptyMap())) }
    var values by remember { mutableStateOf(JsonObject(emptyMap())) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(installation.ownerKey, installation.lifecycle) {
        try {
            val before = AppGraph.sourceRegistry.installedAuthority(installation.ownerKey)
            val saved = SettingsStore.extensionSourceConfiguration(installation.baseUrl, installation.identity)
            val result = AppGraph.sourceSessions.call(installation.ownerKey, "source-settings", SourceMethod.SETTINGS, timeoutMillis = 5000)
            val decoded = decodeSourceSettingsSchema(result)
            check((Profiles.activeId.value ?: "default") == profile
                && AppGraph.sourceRegistry.installationFor(installation.baseUrl, installation.identity) == installation
                && AppGraph.sourceRegistry.installedAuthority(installation.ownerKey) == before
                && SettingsStore.extensionSourceConfiguration(installation.baseUrl, installation.identity) == saved)
            original = saved; values = saved; authority = before; schema = decoded
        } catch (_: TimeoutCancellationException) { message = "Source settings timed out. Close and try again." }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: SourceMethodUnavailable) { message = "This source does not offer supported settings." }
        catch (_: Exception) { message = "Source settings could not be loaded or changed while loading. Stored settings are preserved." }
        finally { loading = false }
    }
    MidnightModal(onDismiss = { if (!saving) onDismiss() }) {
        MidnightModalTitle("Source", "Source settings", "Saved on this device for the current profile and selected repository. Save applies all edits together.")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { MidnightInlineNotice(it) }
            schema?.let { form ->
                SourceSettingsFields(form, values, saving) { values = it }
            }
        }
        MidnightFilledAction(if (saving) "Saving" else "Save", {
            saving = true
            scope.launch {
                try {
                    check(authority != null && (Profiles.activeId.value ?: "default") == profile
                        && AppGraph.sourceRegistry.installedAuthority(installation.ownerKey) == authority)
                    SettingsStore.setExtensionSourceConfiguration(installation.baseUrl, installation.identity, values, original, profile)
                    onDismiss()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { message = "Settings could not be saved or changed elsewhere. Close and reopen to review; stored settings are preserved." }
                finally { saving = false }
            }
        }, enabled = !loading && !saving && schema != null && values != original)
        MidnightQuietAction("Cancel", onDismiss, enabled = !saving)
    }
}
