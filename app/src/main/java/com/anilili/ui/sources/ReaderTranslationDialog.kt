package com.anilili.ui.sources

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.anilili.R
import com.anilili.data.AppGraph
import com.anilili.data.profiles.Profiles
import com.anilili.data.reading.*
import com.anilili.ui.adaptive.*
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderTranslationDialog(page: ReaderTranslationPage, service: ReadingPageTranslationService,
    preferences: ReaderPreferences, saved: ReaderPageTranslation? = null, onApply: (ReaderPageTranslation) -> Unit,
    onReset: () -> Unit, onStartChapter: suspend (ReadingPageTranslationKey, Boolean, Boolean) -> Unit, onClose: () -> Unit) {
    val native = AppGraph.readingTranslation
    val online = AppGraph.readingOnlineTranslation
    val offline = remember(page) { native.supportsOfflineTranslation() }
    val scope = rememberCoroutineScope()
    var engine by remember(page) { mutableStateOf(saved?.key?.engine ?: ReadingTranslationEngine.valueOf(preferences.text("translationEngine").uppercase(Locale.ROOT))) }
    var provider by remember(page) { mutableStateOf(saved?.key?.provider ?: ReadingOnlineTranslationProvider.valueOf(preferences.text("translationProvider").uppercase(Locale.ROOT))) }
    var source by remember(page) { mutableStateOf(saved?.key?.source ?: preferences.text("translationSourceLanguage")) }
    var target by remember(page) { mutableStateOf(saved?.key?.target ?: preferences.text("translationTargetLanguage")) }
    var nativeConsent by remember(page) { mutableStateOf(false) }
    var onlineConsent by remember(page) { mutableStateOf(false) }
    var choose by remember { mutableStateOf<String?>(null) }
    var key by remember { mutableStateOf("") }
    var configured by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<ReadingTranslationModelStatus?>(null) }
    var installed by remember { mutableStateOf<List<String>?>(null) }
    var supported by remember { mutableStateOf<List<String>>(emptyList()) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<ReadingPageTranslationResult?>(saved?.result) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var operation by remember { mutableIntStateOf(0) }
    var job by remember { mutableStateOf<Job?>(null) }
    var selectionSave by remember { mutableStateOf<Job?>(null) }
    var appearanceOpen by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    fun clear() { service.invalidate(); onReset(); result = null; status = null; message = null; onlineConsent = false }
    fun saveSelection() {
        selectionSave?.cancel()
        val fields = mapOf("translationSourceLanguage" to JsonPrimitive(source), "translationTargetLanguage" to JsonPrimitive(target),
            "translationEngine" to JsonPrimitive(engine.name.lowercase(Locale.ROOT)), "translationProvider" to JsonPrimitive(provider.name.lowercase(Locale.ROOT)))
        selectionSave = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { page.verify(); AppGraph.readerPreferences.setDefaults(page.owner.unit.profileId, fields) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "These choices could not be saved. Your current selection still works for this session." }
        }
    }
    fun close() { scope.launch { selectionSave?.join(); onClose() } }
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; message = null; val current = ++operation
        job = scope.launch {
            try { page.verify(); block() }
            catch (_: TimeoutCancellationException) { if (current == operation) message = "Translation timed out. Original content is preserved; retry when the provider is available." }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: OutOfMemoryError) { if (current == operation) message = "Not enough memory for translation. Original content remains available." }
            catch (error: Exception) { if (current == operation) message = readingTranslationMessage(error) }
            finally { if (current == operation) busy = false }
        }
    }
    DisposableEffect(page, service) { onDispose { job?.cancel(); service.invalidate() } }
    LaunchedEffect(page) {
        combine(AppGraph.mediaDatabase.changes, Profiles.activeId) { _, _ -> Unit }.collectLatest {
            try { page.verify() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { service.invalidate(); result = null; key = ""; onClose() }
        }
    }
    LaunchedEffect(provider) {
        key = ""; configured = withContext(Dispatchers.IO) { online.credentials.isConfigured(provider) }
    }
    MidnightPage(onDismiss = ::close) {
        Text("Translate visible page", style = MaterialTheme.typography.titleLarge)
        Text("${page.owner.unit.title} · Page ${page.page + 1}", style = MaterialTheme.typography.labelLarge)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                MidnightInlineNotice("Original pages and saved progress stay unchanged. Recognition uses only this visible region. Translation may be inaccurate.")
                MidnightSettingSwitchRow("Enable on-device recognition", nativeConsent, {
                    nativeConsent = it; clear()
                    if (it && offline) run { supported = withContext(Dispatchers.IO) { native.offlineLanguages() } }
                }, enabled = !busy)
                Text("Google ML Kit processes images on this device. It may contact Google for models, fixes and usage/performance metrics. Enabling recognition acknowledges this optional SDK use.", style = MaterialTheme.typography.bodySmall)
                MidnightQuietAction("Recognition privacy details", { uri.openUri("https://developers.google.com/ml-kit/terms") })
                if (!offline) Text("Offline text translation is unavailable on this device. Online translation is a separate choice; it is never selected automatically after an offline failure.")
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MidnightQuietAction("Offline", { engine = ReadingTranslationEngine.OFFLINE; clear(); saveSelection() }, enabled = !busy && offline)
                    MidnightQuietAction("Online", { engine = ReadingTranslationEngine.ONLINE; clear(); saveSelection() }, enabled = !busy)
                }
                Text("Engine: ${engine.name.lowercase().replaceFirstChar { it.uppercaseChar() }}")
                Text("Language and provider choices are remembered for this profile.", style = MaterialTheme.typography.bodySmall)
                MidnightQuietAction("Source: ${languageName(source)}", { choose = "source" }, enabled = !busy)
                MidnightQuietAction("Target: ${languageName(target)}", { choose = "target" }, enabled = !busy)
                if (engine == ReadingTranslationEngine.ONLINE) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ReadingOnlineTranslationProvider.entries.forEach { option ->
                            MidnightQuietAction(providerName(option), { provider = option; clear(); saveSelection() }, enabled = !busy)
                        }
                    }
                    Text("Provider: ${providerName(provider)}")
                    MidnightSettingSwitchRow("Send recognized text to ${providerName(provider)}", onlineConsent, { onlineConsent = it }, enabled = !busy)
                    Text("Only this region's recognized strings and chosen languages are sent. Source images, cookies and source headers are not sent. The provider's data and billing terms apply.", style = MaterialTheme.typography.bodySmall)
                    if (provider != ReadingOnlineTranslationProvider.GOOGLE) {
                        Text(if (configured) "A provider key is saved on this device." else "Add your own provider API key.")
                        if (LocalAppDeviceProfile.current.isTv) TvNativeTextField(key, { key = it.take(4096) }, "Provider API key",
                            modifier = Modifier.fillMaxWidth(), inputType = TvTextInputType.PASSWORD, focusable = !busy)
                        else OutlinedTextField(key, { key = it.take(4096) }, label = { Text("Provider API key") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), enabled = !busy, modifier = Modifier.fillMaxWidth())
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MidnightQuietAction("Save key", { run { withContext(Dispatchers.IO) { online.credentials.save(provider, key) }; key = ""; configured = true; service.invalidate() } }, enabled = !busy && key.isNotBlank())
                            MidnightQuietAction("Remove key", { confirm = "key" }, enabled = !busy && configured)
                        }
                    }
                }
            }
            item {
                MidnightQuietAction("Check recognition and models", { run {
                    status = native.modelStatus(source, target, engine)
                    if (offline) installed = native.installedLanguages()
                } }, enabled = !busy && nativeConsent)
                status?.let { Text("Recognition: ${if (it.ocrReady) "ready" else "needs setup"}. " +
                    if (engine == ReadingTranslationEngine.OFFLINE) "Text models: ${if (it.sourceReady && it.targetReady) "ready" else "need setup"}." else "Text translation uses the selected online provider.") }
                MidnightQuietAction("Set up recognition and models", { confirm = "models" }, enabled = !busy && nativeConsent)
            }
            items(installed.orEmpty(), key = { "model:$it" }) { code ->
                MidnightQuietAction("Remove model: ${languageName(code)}", { confirm = "model:$code" }, enabled = !busy)
            }
            item {
                if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); MidnightQuietAction("Stop waiting", {
                    operation++; job?.cancel(); busy = false; service.invalidate(); message = "Stopped waiting. An SDK model download or native operation may still finish on the device."
                }) }
                message?.let { MidnightInlineNotice(it) }
                MidnightFilledAction(if (engine == ReadingTranslationEngine.OFFLINE || provider == ReadingOnlineTranslationProvider.GOOGLE) "Translate with Google" else "Translate with ${providerName(provider)}", {
                    run {
                        if (!nativeConsent) throw ReadingTranslationException("recognition_consent_required")
                        val key = ReadingPageTranslationKey(page.pageId, source, target, engine, provider, page.crop)
                        result = service.translate(key, recognize = {
                            native.recognize(source, page.crop, load = page::load, verify = page::verify)
                        }, translate = { texts ->
                            if (engine == ReadingTranslationEngine.OFFLINE) native.translate(texts, source, target, page::verify)
                            else online.translate(provider, texts, source, target, onlineConsent, page::verify)
                        }, verify = page::verify)
                        if (result?.regions?.isEmpty() == true) message = "No text was recognized in this region. Originals remain available."
                    }
                }, enabled = !busy && nativeConsent && (engine == ReadingTranslationEngine.OFFLINE && offline || engine == ReadingTranslationEngine.ONLINE && onlineConsent))
                MidnightQuietAction("Translation appearance", { appearanceOpen = true }, enabled = !busy)
                MidnightQuietAction("Translate this chapter (${page.owner.pageCount} pages)", { confirm = "chapter" },
                    enabled = !busy && nativeConsent && (engine == ReadingTranslationEngine.OFFLINE && offline || engine == ReadingTranslationEngine.ONLINE && onlineConsent))
            }
            result?.let { translated ->
                item {
                    MidnightQuietAction("Show translation on page", { run {
                        page.verify()
                        selectionSave?.join()
                        onApply(ReaderPageTranslation(page, ReadingPageTranslationKey(page.pageId, source, target, engine, provider, page.crop), translated))
                    } }, enabled = !busy && translated.regions.isNotEmpty())
                }
                item {
                    if (engine == ReadingTranslationEngine.OFFLINE || provider == ReadingOnlineTranslationProvider.GOOGLE) {
                        Image(painterResource(R.drawable.google_translate_attribution), "Powered by Google Translate", Modifier.width(264.dp).height(24.dp))
                        Text("Automatic translations by Google Translate may contain errors. Google disclaims warranties regarding accuracy, reliability, merchantability, fitness and noninfringement.", style = MaterialTheme.typography.bodySmall)
                        MidnightQuietAction("Google Translate terms and disclaimer", { uri.openUri("https://cloud.google.com/translate/attribution") })
                    } else Text("Automatic translation with ${providerName(provider)}")
                }
                items(translated.regions) { region ->
                    SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(region.translated, style = MaterialTheme.typography.bodyLarge)
                        Text(region.original, style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                    } }
                }
            }
        }
        MidnightQuietAction("Return to original page", ::close)
    }
    choose?.let { which ->
        val choices = if (engine == ReadingTranslationEngine.OFFLINE) ReadingTranslationLanguages.offlineIntersection(supported)
            else ReadingTranslationLanguages.online
        val available = if (which == "source") choices.filter { runCatching { ReadingOcrLanguages.script(it.code) }.isSuccess } else choices
        ReaderTranslationLanguagePicker(available, if (which == "source") source else target, { code ->
            if (which == "source") source = code else target = code
            choose = null; clear(); saveSelection()
        }, { choose = null })
    }
    if (appearanceOpen) ReaderTranslationAppearanceDialog(page, onClose = { appearanceOpen = false })
    confirm?.let { action -> MidnightConfirmDialog(kicker = "Translation", title = "Confirm translation setup", body = when (action) {
        "models" -> "Download the selected OCR module and missing translation models? Text models require Wi-Fi. SDK downloads may continue after you stop waiting."
        "chapter" -> "Translate this chapter's ${page.owner.pageCount} pages, starting here? ${if (engine == ReadingTranslationEngine.ONLINE) "Recognized text from each page will be sent to ${providerName(provider)} and API charges may apply. " else ""}Originals remain available. Long chapters pause at the memory limit; retained results can be explicitly cleared to continue without repeating completed requests."
        "key" -> "Remove this provider's saved key from this device?"
        else -> "Remove the selected offline text model? Other reading content stays available."
    }, confirmText = when (action) { "models" -> "Download"; "chapter" -> "Translate chapter"; else -> "Remove" }, destructive = action !in setOf("models", "chapter"), onConfirm = {
        confirm = null
        run {
            when (action) {
                "models" -> { native.downloadModels(source, target, engine); status = native.modelStatus(source, target, engine) }
                "chapter" -> {
                    selectionSave?.join()
                    onStartChapter(ReadingPageTranslationKey(page.pageId, source, target, engine, provider, null), nativeConsent, onlineConsent)
                }
                "key" -> { withContext(Dispatchers.IO) { online.credentials.remove(provider) }; configured = false; key = "" }
                else -> { native.deleteModel(action.removePrefix("model:")); installed = native.installedLanguages(); status = null }
            }
            service.invalidate(); result = null
        }
    }, onDismiss = { confirm = null }) }
}

private fun providerName(provider: ReadingOnlineTranslationProvider) = when (provider) {
    ReadingOnlineTranslationProvider.GOOGLE -> "Google Translate"
    ReadingOnlineTranslationProvider.GEMINI -> "Gemini"
    ReadingOnlineTranslationProvider.GROQ -> "Groq"
}
private fun languageName(code: String) = ReadingTranslationLanguages.online.firstOrNull { it.code == code }?.englishName ?: code

@Composable
internal fun ReaderTranslationLanguagePicker(languages: List<ReadingTranslationLanguage>, selected: String,
    onSelect: (String) -> Unit, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    MidnightPage(onDismiss = onClose) {
        Text("Translation language", style = MaterialTheme.typography.titleLarge)
        SourceManagementField("Search languages", query, { query = it.take(128) })
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(languages.filter { it.englishName.contains(query, true) || it.code.contains(query, true) }, key = { it.code }) { language ->
                MidnightSelectionRow(language.englishName, language.code == selected, { onSelect(language.code) }, trailing = language.code)
            }
        }
        if (languages.isEmpty()) Text("Enable recognition and check the engine's supported models first.")
        MidnightQuietAction("Back", onClose)
    }
}

internal fun readingTranslationMessage(error: Exception): String = when ((error as? ReadingTranslationException)?.code) {
    "recognition_consent_required" -> "Enable optional on-device recognition after reviewing its privacy details."
    "image_revision_changed" -> "The page bytes changed. Return to chapters and reopen this chapter before translating again."
    "unsupported_android_version" -> "On-device recognition needs Android 6 or newer. Original reading remains available."
    "offline_translation_unavailable" -> "Offline translation is unavailable on this device. Choose online explicitly to send text."
    "missing_google_play_services" -> "Google Play services are unavailable for on-device recognition."
    "ocr_model_missing", "translation_model_missing" -> "The selected models need setup. Nothing was downloaded automatically."
    "missing_api_key" -> "Add your own key for this provider."
    "invalid_api_key" -> "The provider rejected the key. Check or replace it."
    "provider_rate_limited" -> "The provider has reached a rate or billing limit. Try again later."
    "online_consent_required" -> "Choose whether to send this region's text to the selected provider."
    "invalid_translation_response", "translation_result_mismatch" -> "The provider returned an unusable translation. Original content is preserved."
    else -> "Translation or setup could not finish. Check source, account, network and model availability, then retry."
}
