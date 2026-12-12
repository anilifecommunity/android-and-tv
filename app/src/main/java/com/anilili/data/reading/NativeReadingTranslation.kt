package com.anilili.data.reading

import android.content.Context
import android.os.Build
import com.anilili.data.extensions.SourceImageFile
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.common.MlKit
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore

/** Explicit on-device work only; no models, source images or credentials are fetched by construction. */
internal class NativeReadingTranslation(context: Context) {
    private val app = context.applicationContext

    private fun initialize(engine: ReadingTranslationEngine = ReadingTranslationEngine.ONLINE) {
        if (Build.VERSION.SDK_INT < 23) throw ReadingTranslationException("unsupported_android_version")
        if (engine == ReadingTranslationEngine.OFFLINE) text.requireAvailable()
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
    private val text = NativeReadingTextTranslation(app)
    fun supportsOfflineTranslation(): Boolean = runCatching { text.requireAvailable(); true }.getOrDefault(false)
    fun offlineLanguages(): List<String> = text.offlineLanguages()
    suspend fun installedLanguages(): List<String> = text.installedLanguages()
    suspend fun downloadTextModels(source: String, target: String) = text.downloadTextModels(source, target)
    suspend fun deleteModel(tag: String) = text.deleteModel(tag)
    suspend fun translate(texts: List<String>, source: String, target: String, verify: suspend () -> Unit): List<String> =
        text.translate(texts, source, target, verify)

    suspend fun modelStatus(source: String, target: String, engine: ReadingTranslationEngine): ReadingTranslationModelStatus = withContext(Dispatchers.IO) {
        initialize(engine); requirePlayServices()
        val client = recognizer(source)
        val ocr = try { awaitReadingTranslationTask(ModuleInstall.getClient(app).areModulesAvailable(client)).areModulesAvailable() }
            finally { client.close() }
        if (engine == ReadingTranslationEngine.ONLINE) return@withContext ReadingTranslationModelStatus(ocr, true, true)
        val models = text.modelStatus(source, target)
        ReadingTranslationModelStatus(ocr, models.first, models.second)
    }

    /** Only the confirmed setup action calls this; a translation request never downloads a model. */
    suspend fun downloadModels(source: String, target: String, engine: ReadingTranslationEngine): Unit = withContext(Dispatchers.IO) {
        initialize(engine); requirePlayServices()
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

    companion object {
        // One native operation, including a cancelled task's retained input, across reader sessions.
        val work = Semaphore(1)
    }
}
