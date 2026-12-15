package com.anilili.data.library

import com.anilili.data.settings.SettingsStartupHooks
import com.anilili.data.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Critical process IO hands off to the existing library/settings coordinator exactly once. */
internal class ApplicationStartup(
    private val scope: CoroutineScope,
    private val bootstrap: suspend () -> LegacyLibraryStartup,
    private val initializeSettings: (SettingsStartupHooks) -> Unit,
    private val awaitAppliedSettings: suspend () -> Unit = { SettingsStore.awaitLoaded() },
) {
    private val _state = MutableStateFlow<LibraryStartupState>(LibraryStartupState.Loading)
    val state = _state.asStateFlow()
    private var coordinator: LegacyLibraryStartup? = null
    private var initializedSettings = false
    private var bootJob: Job? = null
    private var observer: Job? = null
    private var started = false
    private var retryAfterBootstrap = false

    @Synchronized fun start() {
        if (bootJob?.isActive == true) {
            if (_state.value is LibraryStartupState.Failed) retryAfterBootstrap = true
            return
        }
        if (started && _state.value !is LibraryStartupState.Failed) return
        retryAfterBootstrap = false
        started = true
        _state.value = LibraryStartupState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val owner = coordinator ?: bootstrap().also { coordinator = it }
                if (!initializedSettings) {
                    initializeSettings(owner.settingsHooks)
                    initializedSettings = true
                } else owner.retry()
                if (observer?.isActive != true) observer = scope.launch {
                    owner.state.collectLatest { current ->
                        try {
                            if (current is LibraryStartupState.Ready) awaitAppliedSettings()
                            _state.value = current
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Throwable) { _state.value = LibraryStartupState.Failed(error) }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) {
                _state.value = LibraryStartupState.Failed(error)
            }
        }
        bootJob = job
        job.invokeOnCompletion {
            val retry = synchronized(this@ApplicationStartup) {
                if (bootJob !== job) false else {
                    bootJob = null
                    val again = retryAfterBootstrap && _state.value is LibraryStartupState.Failed
                    retryAfterBootstrap = false
                    again
                }
            }
            if (retry) start()
        }
        job.start()
    }

    fun retry() {
        check(_state.value is LibraryStartupState.Failed) { "Startup is not waiting for retry" }
        start()
    }

    suspend fun awaitReady() {
        when (val current = state.first { it !is LibraryStartupState.Loading }) {
            is LibraryStartupState.Ready -> Unit
            is LibraryStartupState.Failed -> throw current.cause
            LibraryStartupState.Loading -> error("Unreachable application startup state")
        }
    }
}
