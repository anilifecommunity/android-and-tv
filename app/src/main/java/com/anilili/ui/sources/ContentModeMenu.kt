package com.anilili.ui.sources

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.SettingsStore
import com.anilili.ui.dialogs.*
import com.anilili.ui.adaptive.focusFill
import com.anilili.ui.adaptive.rememberFocusFill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

@Composable
internal fun ContentModeAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val focus = rememberFocusFill()
    IconButton(onClick = onClick, modifier = modifier.focusFill(focus, CircleShape, focusedScale = 1.08f),
        colors = focus.iconButtonColors(IconButtonDefaults.iconButtonColors())) {
        Icon(Icons.Default.Menu, contentDescription = label)
    }
}

internal class ContentModeMenuState(private val scope: CoroutineScope, private val save: suspend (ContentSelection) -> Unit) {
    var saving by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    fun choose(selection: ContentSelection, onSaved: () -> Unit) {
        if (saving) return
        saving = true
        message = null
        scope.launch {
            val saved = try { save(selection); true }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "The content choice could not be saved. Try again."; false }
            finally { saving = false }
            if (saved) onSaved()
        }
    }
}

@Composable
internal fun ContentModeMenu(onDismiss: () -> Unit, onSelected: () -> Unit) {
    val profile by Profiles.activeId.collectAsState()
    val language by SettingsStore.menuLanguage.collectAsState()
    val availability by SettingsStore.contentAvailability.collectAsState()
    key(profile) {
        val selection by produceState<ContentSelection?>(null) {
            SettingsStore.awaitLoaded()
            SettingsStore.contentSelection.collect { value = it }
        }
        val scope = rememberCoroutineScope()
        val state = remember(scope) { ContentModeMenuState(scope) { value -> SettingsStore.setContentSelection(value, profile ?: "default") } }
        MidnightDialogHost(onDismiss = onDismiss, canDismiss = !state.saving,
            header = { Text(if (language.usesSpanish()) "Contenido" else "Content") },
            footer = { MidnightQuietAction(if (language.usesSpanish()) "Cerrar" else "Close", onDismiss, enabled = !state.saving) }) {
            val current = selection
            if (current == null) {
                Text(if (language.usesSpanish()) "Cargando contenido…" else "Loading content choices…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else availability.modes.forEach { mode ->
                MidnightChoiceRow(mode.label(language), mode == current.mode,
                    { state.choose(ContentSelection(mode)) { onSelected(); onDismiss() } }, enabled = !state.saving)
            }
            if (current != null && availability.modes.size == 1) {
                Text(if (language.usesSpanish()) "Activa Películas y TV o Cómics en Ajustes → Contenido."
                    else "Enable Movies & TV or Comics in Settings → Content.")
            }
            if (state.saving) {
                Text(if (language.usesSpanish()) "Guardando contenido…" else "Saving content choice…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.message?.let { MidnightInlineNotice(it) }
        }
    }
}
