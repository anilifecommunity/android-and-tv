package com.anilili.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reuses the existing settings actor; native startup owns capture, readiness and recovery. */
internal class SettingsStartupHooks(
    val beforeMigrations: suspend (loadRawPreferences: suspend () -> Preferences) -> Unit,
    val ready: suspend () -> Unit,
    val failed: suspend (Throwable) -> Unit,
)

/** The original snapshot must win the race against every ordinary DataStore edit. */
internal class CaptureBeforeWritesDataStore(private val delegate: DataStore<Preferences>) : DataStore<Preferences> {
    private val captured = CompletableDeferred<Unit>()
    private val writes = Mutex()
    override val data get() = delegate.data
    fun allowWrites() { captured.complete(Unit) }
    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = writes.withLock {
        captured.await()
        delegate.updateData(transform)
    }
}
