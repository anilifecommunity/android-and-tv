package com.anilili.data.reading

import android.content.Context

/** Google requires written permission for its offline Translation API on TVs. */
@Suppress("UNUSED_PARAMETER")
internal class NativeReadingTextTranslation(context: Context) {
    fun requireAvailable(): Nothing = throw ReadingTranslationException("offline_translation_unavailable")
    fun offlineLanguages(): List<String> = emptyList()
    suspend fun installedLanguages(): List<String> = emptyList()
    suspend fun modelStatus(source: String, target: String): Pair<Boolean, Boolean> = requireAvailable()
    suspend fun downloadTextModels(source: String, target: String): Unit = requireAvailable()
    suspend fun deleteModel(tag: String): Unit = requireAvailable()
    suspend fun translate(texts: List<String>, source: String, target: String, verify: suspend () -> Unit): List<String> =
        requireAvailable()
}
