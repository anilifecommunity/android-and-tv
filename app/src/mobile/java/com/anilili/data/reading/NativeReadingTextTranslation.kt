package com.anilili.data.reading

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import com.anilili.data.device.readTelevisionSignals
import com.anilili.data.device.televisionSignal
import com.anilili.data.settings.FormFactorPreference
import com.google.mlkit.common.MlKit
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.*
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

/** Phone-only SDK; the TV variant does not package it. */
internal class NativeReadingTextTranslation(context: Context) {
    private val app = context.applicationContext

    fun requireAvailable() {
        if (Build.VERSION.SDK_INT < 23) throw ReadingTranslationException("unsupported_android_version")
        val config = app.resources.configuration
        val mode = config.uiMode and Configuration.UI_MODE_TYPE_MASK
        // SDK terms exclude embedded devices even when they sideload the mobile APK or choose phone UI.
        if (mode in setOf(Configuration.UI_MODE_TYPE_CAR, Configuration.UI_MODE_TYPE_APPLIANCE, Configuration.UI_MODE_TYPE_WATCH) ||
            televisionSignal(mode, config.screenWidthDp, readTelevisionSignals(app), FormFactorPreference.AUTOMATIC) != null)
            throw ReadingTranslationException("offline_translation_unavailable")
    }

    private fun initialize() { requireAvailable(); MlKit.initialize(app) }

    private fun language(tag: String): String = TranslateLanguage.fromLanguageTag(
        Locale.forLanguageTag(tag.trim().replace('_', '-')).language.lowercase(Locale.ROOT))
        ?: throw ReadingTranslationException("unsupported_offline_language")

    fun offlineLanguages(): List<String> { initialize(); return TranslateLanguage.getAllLanguages().sorted() }

    suspend fun installedLanguages(): List<String> = withContext(Dispatchers.IO) { initialize(); downloaded().sorted() }

    private suspend fun downloaded(): Set<String> = awaitReadingTranslationTask(
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java))
        .mapNotNull { TranslateLanguage.fromLanguageTag(it.language)?.lowercase(Locale.ROOT) }.toSet()

    suspend fun modelStatus(source: String, target: String): Pair<Boolean, Boolean> {
        initialize()
        val from = language(source); val to = language(target); val models = downloaded()
        return (from == to || from in models) to (from == to || to in models)
    }

    /** Plain novel/subtitle translation has no OCR or Google Play services dependency. */
    suspend fun downloadTextModels(source: String, target: String): Unit = withContext(Dispatchers.IO) {
        initialize()
        val from = language(source); val to = language(target)
        if (from != to) awaitReadingTranslationModels(15 * 60_000L) {
            val models = downloaded()
            for (code in listOf(from, to).distinct().filterNot(models::contains)) {
                awaitReadingTranslationTask(RemoteModelManager.getInstance().download(TranslateRemoteModel.Builder(code).build(),
                    DownloadConditions.Builder().requireWifi().build()))
            }
        }
    }

    suspend fun deleteModel(tag: String) = withContext(Dispatchers.IO) {
        initialize()
        awaitReadingTranslationTask(RemoteModelManager.getInstance().deleteDownloadedModel(TranslateRemoteModel.Builder(language(tag)).build()))
        Unit
    }

    suspend fun translate(texts: List<String>, source: String, target: String, verify: suspend () -> Unit): List<String> = withContext(Dispatchers.IO) {
        require(texts.size <= 512 && texts.sumOf { it.length.toLong() } <= 100_000 && texts.all { it.length <= 16_384 && Charsets.UTF_8.newEncoder().canEncode(it) })
        initialize(); verify()
        val from = language(source); val to = language(target)
        if (texts.isEmpty() || from == to) return@withContext texts.toList()
        val models = downloaded()
        if (from !in models || to !in models) throw ReadingTranslationException("translation_model_missing")
        NativeReadingTranslation.work.acquire()
        var translator: Translator? = null
        val references = AtomicInteger(1)
        fun release() {
            if (references.decrementAndGet() == 0) try { translator?.close() } finally { NativeReadingTranslation.work.release() }
        }
        try {
            val client = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
            translator = client
            val result = ArrayList<String>(texts.size)
            var characters = 0
            withTimeout(60_000) {
                for (text in texts) {
                    verify(); currentCoroutineContext().ensureActive()
                    references.incrementAndGet()
                    val task = try { client.translate(text) } catch (error: Throwable) { release(); throw error }
                    val translated = awaitReadingTranslationTask(task, ::release)
                    require(translated.length <= 32_768 && Charsets.UTF_8.newEncoder().canEncode(translated))
                    require(translated.length <= 200_000 - characters)
                    characters += translated.length
                    result += translated
                }
            }
            verify(); result
        } finally { release() }
    }

}
