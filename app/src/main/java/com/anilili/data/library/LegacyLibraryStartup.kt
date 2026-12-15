package com.anilili.data.library

import com.anilili.data.settings.SettingsStartupHooks
import com.anilili.data.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal sealed interface LibraryStartupState {
    data object Loading : LibraryStartupState
    data object Ready : LibraryStartupState
    class Failed(val cause: Throwable) : LibraryStartupState
}

/** One startup coordinator over the existing settings actor and native library owner. */
internal class LegacyLibraryStartup(
    private val runtime: LegacyLibraryRuntime,
    private val scope: CoroutineScope,
    private val rawLibrary: () -> Map<String, *>,
    private val rawLegacySettings: () -> Map<String, *>,
    private val ready: () -> Unit = {},
) {
    private val _state = MutableStateFlow<LibraryStartupState>(LibraryStartupState.Loading)
    val state = _state.asStateFlow()
    private var observer: Job? = null
    @Volatile private var settingsApplied = false
    init { scope.launch {
        runtime.readiness.collect { readiness ->
            if (settingsApplied && readiness is LegacyLibraryReadiness.Failed) _state.value = LibraryStartupState.Failed(readiness.cause)
        }
    } }
    val settingsHooks = SettingsStartupHooks(
        beforeMigrations = { loadRaw ->
            settingsApplied = false
            _state.value = LibraryStartupState.Loading
            runtime.initialize(deferReadiness = true) {
                SettingsStore.captureLegacySnapshot(loadRaw(), rawLibrary(), rawLegacySettings())
            }
        },
        ready = {
            runtime.finishInitialization {
                settingsApplied = true
                _state.value = LibraryStartupState.Ready
            }
            if (observer?.isActive != true) observer = scope.launch { runtime.observeChanges() }
            try { ready() }
            catch (error: Exception) { com.anilili.diagnostics.DiagnosticsLog.throwable("Library ready follow-up failed", error) }
        },
        failed = { error ->
            settingsApplied = false
            runtime.failInitialization(error)
            _state.value = LibraryStartupState.Failed(error)
        },
    )

    fun retry() {
        check(_state.value is LibraryStartupState.Failed) { "Startup is not waiting for retry" }
        _state.value = LibraryStartupState.Loading
        SettingsStore.retryInitialization()
    }
}
