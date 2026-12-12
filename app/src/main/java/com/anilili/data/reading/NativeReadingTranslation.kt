package com.anilili.data.reading

import android.content.Context
import android.os.Build
import com.anilili.data.extensions.SourceImageFile
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.common.MlKit
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore

/** Explicit on-device work only; no models, source images or credentials are fetched by construction. */
internal class NativeReadingTranslation(context: Context) {
    private val app = context.applicationContext

    private fun initialize() {
        if (Build.VERSION.SDK_INT < 23) throw ReadingTranslationException("unsupported_android_version")
        MlKit.initialize(app)
    }
    private fun requirePlayServices() {
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(app) != ConnectionResult.SUCCESS)
            throw ReadingTranslationException("missing_google_play_services")
    }
    private fun recognizer(language: String): TextRecognizer = when (ReadingOcrLanguages.script(language)) {
        ReadingOcrScript.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        ReadingOcrScript.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        ReadingOcrScript.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        ReadingOcrScript.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        ReadingOcrScript.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    }
    private fun language(tag: String): String = TranslateLanguage.fromLanguageTag(
        Locale.forLanguageTag(tag.trim().replace('_', '-')).language.lowercase(Locale.ROOT))
        ?: throw ReadingTranslationException("unsupported_offline_language")

    fun offlineLanguages(): List<String> { initialize(); return TranslateLanguage.getAllLanguages().sorted() }

    suspend fun installedLanguages(): List<String> = withContext(Dispatchers.IO) { initialize(); downloaded().sorted() }

    private suspend fun downloaded(): Set<String> = awaitReadingTranslationTask(
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java))
        .mapNotNull { TranslateLanguage.fromLanguageTag(it.language)?.lowercase(Locale.ROOT) }.toSet()

    suspend fun modelStatus(source: String, target: String, engine: ReadingTranslationEngine): ReadingTranslationModelStatus = withContext(Dispatchers.IO) {
        initialize(); requirePlayServices()
        val client = recognizer(source)
        val ocr = try { awaitReadingTranslationTask(ModuleInstall.getClient(app).areModulesAvailable(client)).areModulesAvailable() }
            finally { client.close() }
        if (engine == ReadingTranslationEngine.ONLINE) return@withContext ReadingTranslationModelStatus(ocr, true, true)
        val from = language(source); val to = language(target); val models = downloaded()
        ReadingTranslationModelStatus(ocr, from == to || from in models, from == to || to in models)
    }

    /** Only the confirmed setup action calls this; a translation request never downloads a model. */
    suspend fun downloadModels(source: String, target: String, engine: ReadingTranslationEngine): Unit = withContext(Dispatchers.IO) {
        initialize(); requirePlayServices()
        val client = recognizer(source)
        try {
            val installer = ModuleInstall.getClient(app)
            if (!awaitReadingTranslationTask(installer.areModulesAvailable(client)).areModulesAvailable()) {
                val request = ModuleInstallRequest.newBuilder().addApi(client).build()
                awaitReadingTranslationTask(installer.installModules(request))
                awaitReadingOcrModule(10 * 60_000L, 750) { awaitReadingTranslationTask(installer.areModulesAvailable(client)).areModulesAvailable() }
            }
        } finally { client.close() }
        if (engine == ReadingTranslationEngine.OFFLINE) downloadTextModels(source, target)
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

    suspend fun recognize(source: String, crop: SourceContentRect? = null, load: suspend () -> SourceImageFile,
        verify: suspend () -> Unit): ReadingPageOcrResult = withContext(Dispatchers.IO) {
        initialize(); requirePlayServices(); verify()
        work.acquire()
        var input: ReadingOcrInput? = null
        var client: TextRecognizer? = null
        val released = AtomicBoolean(false)
        var transferred = false
        fun release() {
            if (released.compareAndSet(false, true)) {
                try { client?.close() } catch (_: Exception) { }
                finally { try { input?.close() } finally { work.release() } }
            }
        }
        try {
            val recognizer = recognizer(source); client = recognizer
            if (!awaitReadingTranslationTask(ModuleInstall.getClient(app).areModulesAvailable(recognizer)).areModulesAvailable())
                throw ReadingTranslationException("ocr_model_missing")
            verify()
            val pixels = openReadingOcrInput(crop, load, verify)
            input = pixels
            val inputWidth = pixels.bitmap.width; val inputHeight = pixels.bitmap.height
            verify(); currentCoroutineContext().ensureActive()
            val text = withTimeout(60_000) {
                val task = recognizer.process(InputImage.fromBitmap(pixels.bitmap, 0))
                transferred = true
                awaitReadingTranslationTask(task, ::release)
            }
            require(text.textBlocks.size <= 512 && text.textBlocks.sumOf { it.text.length.toLong() } <= 100_000)
            val regions = text.textBlocks.mapNotNull { block ->
                val box = block.boundingBox ?: return@mapNotNull null
                if (block.text.isBlank() || box.width() <= 0 || box.height() <= 0) return@mapNotNull null
                ReadingOcrRegion(block.text, readingOcrBounds(box.left, box.top, box.right, box.bottom, inputWidth, inputHeight,
                    pixels.crop, pixels.pageWidth, pixels.pageHeight))
            }
            verify()
            ReadingPageOcrResult(pixels.pageWidth, pixels.pageHeight, regions)
        } finally { if (!transferred) release() }
    }

    suspend fun translate(texts: List<String>, source: String, target: String, verify: suspend () -> Unit): List<String> = withContext(Dispatchers.IO) {
        require(texts.size <= 512 && texts.sumOf { it.length.toLong() } <= 100_000 && texts.all { it.length <= 16_384 && Charsets.UTF_8.newEncoder().canEncode(it) })
        initialize(); verify()
        val from = language(source); val to = language(target)
        if (texts.isEmpty() || from == to) return@withContext texts.toList()
        val models = downloaded()
        if (from !in models || to !in models) throw ReadingTranslationException("translation_model_missing")
        work.acquire()
        var translator: Translator? = null
        val references = AtomicInteger(1)
        fun release() {
            if (references.decrementAndGet() == 0) try { translator?.close() } finally { work.release() }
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

    private companion object {
        // One native operation, including a cancelled task's retained input, across reader sessions.
        val work = Semaphore(1)
    }
}
