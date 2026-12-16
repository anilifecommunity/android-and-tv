package com.anilili.data.privacy

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Device-local recording choice; explicit edits and diagnostics consent have separate owners. */
internal object IncognitoMode {
    private val _active = MutableStateFlow(false)
    val active = _active.asStateFlow()
    val on: Boolean get() = _active.value
    @Volatile private var preferences: SharedPreferences? = null
    private val writes = Mutex()

    fun init(context: Context) {
        try {
            val store = context.applicationContext.getSharedPreferences("anilife_privacy", Context.MODE_PRIVATE)
            _active.value = store.getBoolean("incognito", false)
            preferences = store
        } catch (_: Exception) { preferences = null; _active.value = true }
    }

    suspend fun set(value: Boolean): Boolean = writes.withLock {
        if (value) _active.value = true
        val saved = withContext(Dispatchers.IO) {
            runCatching { preferences?.edit()?.putBoolean("incognito", value)?.commit() == true }.getOrDefault(false)
        }
        if (saved) _active.value = value
        saved
    }
}
