package com.anilili.ui.watch

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.MimeTypes
import com.anilili.R
import com.anilili.data.AppGraph
import com.anilili.data.model.SubtitleItem
import com.anilili.data.profiles.Profiles
import com.anilili.data.reading.*
import com.anilili.data.storage.AccountScope
import com.anilili.playback.*
import com.anilili.ui.dialogs.*
import com.anilili.ui.sources.ReaderTranslationLanguagePicker
import java.io.File
import kotlinx.coroutines.*

@Composable
internal fun SubtitleTranslationDialog(subtitles: List<SubtitleItem>, onAttach: (AttachedSubtitle) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val profile = remember { Profiles.activeId.value ?: "default" }
    val activeProfile by Profiles.activeId.collectAsState()
    val currentSubtitles by rememberUpdatedState(subtitles)
    val choices = subtitles.filter { it.url.isNotBlank() && subtitleMimeTypeFor(it.url, it.mimeType) !in setOf(MimeTypes.TEXT_SSA, MimeTypes.APPLICATION_TTML) }
    var selected by remember { mutableStateOf(choices.firstOrNull()) }
    var target by remember { mutableStateOf("en") }
    var consent by remember { mutableStateOf(false) }
    var languages by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0 to 0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<AttachedSubtitle?>(null) }
    var resultAccount by remember { mutableStateOf<AccountScope?>(null) }
    var pendingFile by remember { mutableStateOf<File?>(null) }
    val service = remember { SubtitleTranslation { text, language, verify ->
        AppGraph.readingOnlineTranslation.translate(ReadingOnlineTranslationProvider.GOOGLE, listOf(text), "auto", language, true, verify).single()
    } }
    fun clear() { pendingFile?.delete(); pendingFile = null; result = null; resultAccount = null; notice = null }
    suspend fun verify(track: SubtitleItem, account: AccountScope) {
        currentCoroutineContext().ensureActive()
        check(profile == (Profiles.activeId.value ?: "default") && track in currentSubtitles)
        AppGraph.requireReadingAccount(account)
        currentCoroutineContext().ensureActive()
    }
    DisposableEffect(Unit) { onDispose { job?.cancel(); service.close(); pendingFile?.delete() } }
    LaunchedEffect(activeProfile, choices) { if ((activeProfile ?: "default") != profile || selected != null && selected !in choices) onClose() }
    MidnightPage(onDismiss = onClose) {
        Text("Translate subtitles", style = MaterialTheme.typography.titleLarge)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { MidnightInlineNotice("Choose an SRT or WebVTT sidecar. Embedded captions, ASS and TTML are unavailable here. Original tracks stay available.") }
            items(choices, key = { it.url }) { track ->
                MidnightSelectionRow(track.label, selected == track, { clear(); selected = track }, enabled = !busy)
            }
            item {
                MidnightQuietAction("Target: ${ReadingTranslationLanguages.online.firstOrNull { it.code == target }?.englishName ?: target}", { languages = true }, enabled = !busy)
                MidnightSettingSwitchRow("Send subtitle text to Google Translate", consent, { consent = it }, enabled = !busy)
                Text("Only caption text is sent, with automatic source-language detection. Images, video, source headers and account credentials are excluded. Machine translation may be inaccurate.")
                MidnightQuietAction("Translation privacy and terms", { uri.openUri("https://cloud.google.com/translate/attribution") })
                MidnightFilledAction("Translate with Google", {
                    if (!consent || busy) return@MidnightFilledAction
                    val track = selected ?: return@MidnightFilledAction
                    clear(); busy = true; progress = 0 to 0
                    job = scope.launch {
                        var created: File? = null; var retained = false
                        try {
                            val account = withContext(Dispatchers.IO) {
                                com.anilili.data.settings.SettingsStore.awaitLoaded()
                                AppGraph.mediaDatabase.accountScope(profile)
                            }
                            verify(track, account)
                            val content = withContext(Dispatchers.IO) { loadSubtitleText(context, track) } ?: throw ReadingTranslationException("unsupported_subtitle_format")
                            val translated = service.translate(content, target, consent, { verify(track, account) }, { done, total -> progress = done to total })
                            verify(track, account)
                            notice = "${translated.translated} unique lines translated; ${translated.failed} kept original."
                            if (translated.translated > 0) {
                                val file = withContext(Dispatchers.IO) {
                                    context.subtitleCacheFile("translated.srt", MimeTypes.APPLICATION_SUBRIP).also { output ->
                                        created = output
                                        output.bufferedWriter(Charsets.UTF_8).use { it.write(translated.text) }
                                        require(output.length() <= MAX_SUBTITLE_BYTES)
                                    }
                                }
                                verify(track, account)
                                result = AttachedSubtitle(SubtitleItem(Uri.fromFile(file).toString(), "Google Translate · $target", target, MimeTypes.APPLICATION_SUBRIP))
                                resultAccount = account; pendingFile = file; retained = true
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: OutOfMemoryError) { notice = "Translation stopped to protect memory. Original captions remain available." }
                        catch (_: Exception) { notice = "Translation could not finish. Check the current episode, account and network, then retry. Original captions are preserved." }
                        finally {
                            if (!retained) withContext(NonCancellable + Dispatchers.IO) { created?.delete() }
                            busy = false
                        }
                    }
                }, enabled = !busy && consent && selected != null)
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("${progress.first} / ${progress.second} unique caption lines")
                    MidnightQuietAction("Cancel translation", { job?.cancel() })
                }
                notice?.let { MidnightInlineNotice(it) }
                result?.let { attached ->
                    Image(painterResource(R.drawable.google_translate_attribution), "Powered by Google Translate", Modifier.width(264.dp).height(24.dp))
                    Text("Automatic translations by Google Translate may contain errors. Google disclaims warranties regarding accuracy, reliability, merchantability, fitness and noninfringement.", style = MaterialTheme.typography.bodySmall)
                    MidnightFilledAction("Use translated captions", { job = scope.launch {
                        try {
                            verify(requireNotNull(selected), requireNotNull(resultAccount))
                            pendingFile = null; onAttach(attached); onClose()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { clear(); notice = "The episode or account changed. Reopen captions to try again." }
                    } }, enabled = !busy && consent)
                }
            }
        }
        MidnightQuietAction("Keep original captions", onClose)
    }
    if (languages) ReaderTranslationLanguagePicker(ReadingTranslationLanguages.online, target, { clear(); target = it; languages = false }, { languages = false })
}
