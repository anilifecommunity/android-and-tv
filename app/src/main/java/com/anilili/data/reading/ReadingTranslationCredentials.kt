package com.anilili.data.reading

import android.content.Context
import com.anilili.data.auth.SecureTokenStore

/** Device-local provider keys use the existing encrypted, non-portable token store. */
internal class ReadingTranslationCredentials(context: Context) {
    private val stores = listOf(ReadingOnlineTranslationProvider.GEMINI, ReadingOnlineTranslationProvider.GROQ)
        .associateWith { SecureTokenStore(context.applicationContext, "reading_translation_${it.name.lowercase(java.util.Locale.ROOT)}_key_v1") }

    fun read(provider: ReadingOnlineTranslationProvider): String? = stores[provider]?.load()
    fun isConfigured(provider: ReadingOnlineTranslationProvider): Boolean = !read(provider).isNullOrBlank()
    fun save(provider: ReadingOnlineTranslationProvider, key: String) {
        val normalized = key.trim()
        require(provider in stores && normalized.length in 1..4096 && normalized.all { it.code in 33..126 }) { "Invalid provider key" }
        stores.getValue(provider).save(normalized)
    }
    fun remove(provider: ReadingOnlineTranslationProvider) { stores[provider]?.clear() }
}
