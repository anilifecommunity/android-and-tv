package com.anilili.ui.sources

import androidx.lifecycle.ViewModel
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.model.MediaKind
import com.anilili.playback.PlaybackService
import com.anilili.playback.SourceVideoState
import com.anilili.playback.SourceVideoMedia
import com.anilili.data.reading.*
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.SourceHistoryWrite
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class SourceNovelReaderState(val unit: SourceMediaUnit, val preview: Boolean,
    val document: NovelDocument? = null, val offset: Int = 0, val previous: SourceMediaUnit? = null, val next: SourceMediaUnit? = null,
    val chapterLabel: String = "", val account: AccountScope? = null, val chapters: List<SourceMediaUnit> = emptyList(),
    val images: SourceImageReaderState? = null, val imageAnchor: String? = null, val hasSavedPosition: Boolean = false,
    val history: SourceHistoryWrite? = null, val privateSession: Boolean = com.anilili.data.privacy.IncognitoMode.on,
    val origin: com.anilili.data.storage.PhysicalProgressOrigin? = null)

internal class SourceImageReaderState(val unit: SourceMediaUnit, val preview: Boolean, val pages: List<SourcePageImage> = emptyList(),
    val pageIds: List<String> = emptyList(), val page: Int = 0, val fraction: Double = 0.0, val previous: SourceMediaUnit? = null,
    val next: SourceMediaUnit? = null, val chapterLabel: String = "", val account: AccountScope? = null,
    val chapters: List<SourceMediaUnit> = emptyList(), val archive: ReadingArchiveSession? = null,
    val chapterSource: ReadingChapterSource? = null, val history: SourceHistoryWrite? = null,
    val privateSession: Boolean = com.anilili.data.privacy.IncognitoMode.on,
    val origin: com.anilili.data.storage.PhysicalProgressOrigin? = null) {
    var strip: SourceImageStrip? = null
        internal set
    val pageCount: Int get() = pageIds.size
    suspend fun loadPage(index: Int, allowBrowser: Boolean = false) =
        chapterSource?.page(index) ?: archive?.page(index) ?: AppGraph.sourceImages.load(pages[index], allowBrowser)
    suspend fun verifyPage(index: Int) {
        if (chapterSource != null) chapterSource.validate()
        else if (archive != null) archive.validate()
        else {
            AppGraph.sourceSessions.requireCurrent(requireNotNull(pages[index].authority))
            pages[index].native?.chapter?.validate()
        }
    }
    internal fun closeResources() { closeSourcePageResources(pages); chapterSource?.close(); archive?.close() }
    internal suspend fun closeResourcesAndJoin() { closeSourcePageResourcesAndJoin(pages); chapterSource?.closeAndJoin(); archive?.closeAndJoin() }
    fun close() { if (strip != null) strip?.close() else closeResources() }
    suspend fun closeAndJoin() { if (strip != null) strip?.closeAndJoin() else closeResourcesAndJoin() }
}

internal data class SourceBrowseState(
    val query: String = "", val submittedQuery: String = "", val items: List<SourceMediaItem> = emptyList(),
    val homeSections: List<SourceHomeSection> = emptyList(), val homeSection: SourceHomeSection? = null,
    val page: Int = 0, val more: Boolean = false, val busy: Boolean = false,
    val continuation: SourceCatalogContinuation? = null,
    val detailsOpen: Boolean = false, val detail: SourceMediaDetail? = null, val units: List<SourceMediaUnit>? = null,
    val audioCategory: String? = null,
    val reconnecting: Boolean = false,
    val reader: SourceNovelReaderState? = null,
    val imageReader: SourceImageReaderState? = null,
    val video: SourceVideoState? = null,
    val message: String? = null,
    val saveFailed: Boolean = false,
    val filterOptions: SourceCatalogFilters? = null,
    val filters: SourceCatalogFilterSelection? = null,
    val filtersLoading: Boolean = false,
    val browserRequest: CompiledBrowserRequest? = null,
    val imageRetry: SourceImageResumeAnchor? = null,
)

internal data class SourceTitleAudioChoice(val category: String, val label: String, val count: Long)
internal fun sourceTitleAudioChoices(item: SourceMediaItem): List<SourceTitleAudioChoice> =
    if (item.ref.kind != MediaKind.ANIME) emptyList() else listOfNotNull(
        item.subCount?.let { SourceTitleAudioChoice("sub", "Sub", it) },
        item.dubCount?.let { SourceTitleAudioChoice("dub", "Dub", it) })

internal fun SourceBrowseState.sourceAudioCategory(preferDub: Boolean): String =
    audioCategory ?: if (preferDub) "dub" else "sub"

internal fun SourceBrowseState.withPage(result: SourceMediaPage, number: Int, hideAdult: Boolean,
    selection: com.anilili.data.settings.ContentSelection? = null): SourceBrowseState {
    val merged = ((if (number == 1) emptyList() else items) + result.items).associateBy { it.ref.target }.values
        .filter { (!hideAdult || it.isAdult == false) && (selection == null || selection.matches(it.ref)) }
    // shortcut: retain 2,000 catalogue rows per window; use search to narrow larger listings.
    val limited = merged.size >= 2000 || number >= 10_000
    val sourceHasMore = result.hasMore ?: result.items.isNotEmpty()
    val hiddenUnclassified = hideAdult && result.items.any { it.isAdult == null && (selection == null || selection.matches(it.ref)) }
    return copy(items = merged.take(2000), page = number, more = sourceHasMore && !limited && number < 10_000,
        continuation = result.continuation.takeIf { sourceHasMore && !limited && number < 10_000 },
        message = when {
            limited && sourceHasMore -> "Narrow your search to see additional results."
            hiddenUnclassified -> "Some titles have no age classification and are hidden by your content filter. Review your content settings if you want to include unclassified titles."
            else -> null
        })
}

internal class SourceBrowseViewModel(private val owner: String,
    private val catalogue: SourceCatalogRepository = AppGraph.sourceCatalog,
    private val initialItem: SourceMediaItem? = null, private val initialAccount: AccountScope? = null,
    private val initialUnitId: String? = null, private val selection: com.anilili.data.settings.ContentSelection? = null,
    startReconnecting: Boolean = false) : ViewModel() {
    init { require(EXTENSION_HASH.matches(owner)) }
    private val _state = MutableStateFlow(SourceBrowseState(detailsOpen = initialItem != null && !startReconnecting, reconnecting = startReconnecting,
        query = if (startReconnecting) initialItem?.title.orEmpty().take(512) else ""))
    val state = _state.asStateFlow()
    private val visible = MutableStateFlow(false)
    private var work: Job? = null
    private var filterWork: Job? = null
    private var filterGeneration = 0L
    private var generation = 0L
    private var resultStamp: Pair<String?, Long>? = null
    private class BrowserPending(val request: CompiledBrowserRequest, val number: Long, val stamp: Pair<String?, Long>,
        val retry: () -> Unit, val filters: SourceFilterRetry?, val query: String, val filterNumber: Long?, val account: AccountScope,
        val imageAnchor: SourceImageResumeAnchor? = null)
    private var browserPending: BrowserPending? = null
    private val route = "source-browse:$owner"
    private val progress = AppGraph.sourceNovelProgress
    private val imageProgress = AppGraph.sourceImageProgress

    private val videoProgress = AppGraph.sourceVideoPlayback

    private fun flushProgress() = listOfNotNull(progress.flush(), imageProgress.flush(), videoProgress.flush())

    private suspend fun saveBeforeNavigation(epoch: Long, snapshot: Pair<String?, Long>): Boolean {
        try { flushProgress().awaitAll() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (current(epoch, snapshot)) _state.update { it.copy(message = "The previous position could not be saved. Check available storage, then try again.", saveFailed = true) }
            return false
        }
        if (current(epoch, snapshot)) _state.update { it.copy(saveFailed = false) }
        return current(epoch, snapshot)
    }

    init {
        viewModelScope.launch {
            SettingsStore.awaitLoaded()
            AppGraph.mediaDatabase.physicalProgressChanges.collectLatest {
                try {
                val before = _state.value
                val novel = before.reader; val images = before.imageReader
                val novelChanged = novel != null && !AppGraph.readingProgress.isProgressCurrent(novel.unit.profileId, novel.unit.media, novel.origin)
                val imagesChanged = images != null && !AppGraph.readingProgress.isProgressCurrent(images.unit.profileId, images.unit.media, images.origin)
                if ((novelChanged || imagesChanged) && _state.value.reader === novel && _state.value.imageReader === images) {
                    _state.update { it.copy(reader = if (novelChanged) null else novel, imageReader = if (imagesChanged) null else images,
                        message = "This title was restored. Reopen it to use the restored position.") }
                    if (novelChanged) novel?.images?.closeAndJoin()
                    if (imagesChanged) images?.closeAndJoin()
                }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { _state.update { it.copy(message = "The saved position could not be checked. Check storage and reopen the chapter.") } }
            }
        }
        viewModelScope.launch {
            SettingsStore.awaitLoaded()
            val categoryAndVisibility = combine(SettingsStore.preferDub, SettingsStore.hideAdultContent) { _, _ -> Unit }
            val invalidations = merge(combine(AppGraph.sourceRegistry.changes, SettingsStore.extensionConfigurationRevision,
                SettingsStore.extensionSourceChoices, categoryAndVisibility, Profiles.activeId) { _, _, _, _, _ -> Unit },
                SettingsStore.compiledSourceChoices.map { Unit }, AppGraph.nativeSourcePreferences.configurationChanges.map { Unit })
            val accounts = combine(AppGraph.mediaDatabase.changes, Profiles.activeId) { _, profile ->
                AppGraph.mediaDatabase.accountScope(profile ?: "default")
            }.distinctUntilChanged()
            combine(visible, invalidations, accounts) { active, _, account -> active to account }.collect { (active, account) ->
                if (active) {
                    if (initialAccount != null && account != initialAccount) stop()
                    else {
                        val pending = browserPending
                        if (pending == null) restoreOrRefresh()
                        else if (pending.account != account) stop()
                        else try {
                            // Unrelated repository/cache updates must not dismiss a user's login.
                            // Normal controller admission is intentionally frozen by this browser.
                            pending.request.requireFresh()
                            pending.request.requireOriginal(requireNotNull(AppGraph.compiledSources.load(
                                pending.request.authority.profileId, owner)))
                            check(SettingsStore.isExtensionSourceEnabled(owner))
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            dismissBrowserRequest(pending.request)
                            if (pending.request.authority.profileId != (Profiles.activeId.value ?: "default")) stop()
                            else {
                                generation++; work?.cancel(); resultStamp = null
                                filterGeneration++; filterWork?.cancel(); closeFilters()
                                val before = _state.value
                                _state.value = SourceBrowseState(query = before.query, filters = before.filters,
                                    message = "This source changed. Refresh it and review filters before continuing.")
                            }
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            combine(progress.saveFailed, imageProgress.saveFailed) { novel, image -> novel || image }.collect { failed ->
                _state.update { before ->
                    if (before.reader == null && before.imageReader == null) before
                    else if (failed) before.copy(saveFailed = true, message = "The reading position could not be saved. Check available storage and try again.")
                    else if (before.saveFailed) before.copy(saveFailed = false, message = null) else before
                }
            }
        }
        viewModelScope.launch {
            combine(videoProgress.state, videoProgress.saveFailed) { playback, failed -> playback to failed }.collect { (playback, failed) ->
                _state.update { before ->
                    val video = before.video
                    if (video == null) before
                    else if (playback?.video !== video) before.copy(video = playback?.video?.takeIf {
                        it.result === video.result && it.unit.ref == video.unit.ref && it.account == video.account && it.stamp == video.stamp
                    }, busy = false)
                    else before.copy(saveFailed = failed, message = if (failed)
                        "Playback position could not be saved. Check available storage and try again." else null)
                }
            }
        }
    }

    private fun restoreOrRefresh() {
        if (_state.value.reconnecting) { refresh(); return }
        val before = _state.value
        _state.update { it.copy(video = null, detailsOpen = it.detailsOpen || initialItem != null) }
        launch("The previous video is no longer available. Return to Sources and try again.") { epoch, snapshot ->
            val resume = videoProgress.restore(owner)
            if (!current(epoch, snapshot)) return@launch
            if (resume == null || initialItem != null && resume.video.unit.media.target != initialItem.ref.target ||
                initialUnitId != null && resume.video.unit.unitId != initialUnitId) {
                if (initialItem == null) refresh()
                else { resultStamp = snapshot; select(initialItem, initialUnitId) }
                return@launch
            }
            resultStamp = snapshot
            _state.value = before.copy(detailsOpen = true, detail = resume.detail, units = resume.units, video = resume.video,
                audioCategory = if (resume.video.preferredDub) "dub" else "sub",
                reader = null, imageReader = null, busy = false, saveFailed = videoProgress.saveFailed.value,
                message = if (videoProgress.saveFailed.value) "Playback position could not be saved. Check available storage and try again." else null)
        }
    }

    private fun stamp() = Profiles.activeId.value to SettingsStore.extensionConfigurationRevision.value
    private suspend fun sourceAccount(profile: String): AccountScope {
        val account = initialAccount ?: AppGraph.mediaDatabase.accountScope(profile)
        check(account.profileId == profile)
        AppGraph.requireReadingAccount(account)
        return account
    }
    private suspend fun prepareHistory(unit: SourceMediaUnit, account: AccountScope, privateSession: Boolean): SourceHistoryWrite? {
        val item = _state.value.detail?.item?.takeIf { it.ref.target == unit.media.target } ?: return null
        val source = AppGraph.sourceSessions.installedSources(account.profileId).firstOrNull { it.ownerKey == owner } ?: return null
        AppGraph.requireReadingAccount(account)
        return AppGraph.sourceLibrary.prepareHistory(account, source, item, unit, privateSession)
    }
    fun show() { visible.value = true }
    fun retryVideo() { if (visible.value && !_state.value.busy) restoreOrRefresh() }
    fun stop(keepVideo: Boolean = false) {
        browserPending = null
        videoProgress.cancelResolution(owner, route)
        captureVideoPosition()
        flushProgress()
        if (!keepVideo) _state.value.video?.let { videoProgress.release(it) }
        _state.value.imageReader?.close()
        _state.value.reader?.images?.close()
        filterGeneration++; filterWork?.cancel(); filterWork = null; closeFilters()
        visible.value = false; generation++; work?.cancel(); work = null; resultStamp = null
        _state.value = SourceBrowseState()
    }
    fun query(value: String) { _state.update { it.copy(query = value.take(512)) } }

    private fun closeFilters() {
        listOfNotNull(_state.value.filterOptions, _state.value.filters?.snapshot).distinct().forEach { it.close() }
    }
    fun loadFilters() {
        if (!visible.value) return
        val request = ++filterGeneration; val snapshot = stamp(); val browseNumber = generation
        fun currentFilter() = visible.value && filterGeneration == request && stamp() == snapshot
        filterWork?.cancel()
        val previousDraft = _state.value.filterOptions?.takeIf { it !== _state.value.filters?.snapshot }
        previousDraft?.close()
        _state.update { it.copy(filterOptions = null, filtersLoading = true, message = null) }
        filterWork = viewModelScope.launch {
            var pending: SourceCatalogFilters? = null
            try {
                // Free the previous draft's actual SDK slot before replacing it on low-memory
                // devices; the separate applied window remains alive until Apply or Clear.
                withContext(NonCancellable) { previousDraft?.closeAndJoin() }
                currentCoroutineContext().ensureActive()
                pending = catalogue.filters(owner, "$route:filters", snapshot.first ?: "default")
                if (currentFilter()) {
                    val previous = _state.value.filterOptions
                    if (previous !== _state.value.filters?.snapshot) previous?.close()
                    _state.update { it.copy(filterOptions = pending) }; pending = null
                }
            } catch (required: SourceBrowserActionRequired) {
                if (currentFilter()) offerBrowser(required.request, browseNumber, snapshot, ::loadFilters, request)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (currentFilter()) _state.update { it.copy(message = "Source filters could not be loaded. Reload options or clear the applied filters.") } }
            finally {
                withContext(NonCancellable) { pending?.closeAndJoin() }
                if (currentFilter()) _state.update { it.copy(filtersLoading = false) }
            }
        }
    }
    fun dismissFilters() {
        filterGeneration++; filterWork?.cancel(); filterWork = null
        val draft = _state.value.filterOptions
        if (draft !== _state.value.filters?.snapshot) draft?.close()
        _state.update { it.copy(filterOptions = null, filtersLoading = false) }
    }
    fun applyFilters(values: kotlinx.serialization.json.JsonObject) {
        val options = requireNotNull(_state.value.filterOptions)
        val applied = options.select(values, _state.value.query.trim())
        val previous = _state.value.filters?.snapshot
        _state.update { it.copy(filters = applied) }
        if (previous !== options) previous?.close()
        refresh()
    }
    fun clearFilters() {
        closeFilters(); _state.update { it.copy(filters = null, filterOptions = null) }; refresh()
    }

    private fun launch(failure: String, keepVideoResolution: Boolean = false, retry: (() -> Unit)? = null,
        allowImageReader: Boolean = false, imageAnchor: SourceImageResumeAnchor? = null,
        operation: suspend (Long, Pair<String?, Long>) -> Unit) {
        if (!visible.value) return
        val number = ++generation
        val snapshot = stamp()
        browserPending = null
        if (!keepVideoResolution) videoProgress.cancelResolution(owner, route)
        work?.cancel()
        _state.update { it.copy(busy = true, message = null, browserRequest = null, imageRetry = imageAnchor) }
        work = viewModelScope.launch {
            try { initialAccount?.let { AppGraph.requireReadingAccount(it) }; operation(number, snapshot) }
            catch (required: SourceBrowserActionRequired) { offerBrowser(required.request, number, snapshot, retry,
                imageAnchor = imageAnchor, allowImageReader = allowImageReader) }
            catch (_: TimeoutCancellationException) { if (current(number, snapshot)) _state.update { it.copy(message = failure) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current(number, snapshot)) _state.update { it.copy(message = failure) } }
            finally { if (current(number, snapshot)) _state.update { it.copy(busy = false) } }
        }
    }
    private fun current(number: Long, snapshot: Pair<String?, Long>) = visible.value && generation == number && stamp() == snapshot

    private suspend fun offerBrowser(request: CompiledBrowserRequest, number: Long, snapshot: Pair<String?, Long>, retry: (() -> Unit)?,
        filterNumber: Long? = null, retainedFilters: SourceFilterRetry? = null, originalQuery: String = _state.value.submittedQuery,
        retainedAccount: AccountScope? = null, imageAnchor: SourceImageResumeAnchor? = null, allowImageReader: Boolean = false) {
        if (!current(number, snapshot) || filterNumber != null && filterGeneration != filterNumber) return
        val before = _state.value
        if (retry == null || before.imageReader != null && !allowImageReader || before.reader != null || before.video != null) {
            _state.update { it.copy(message = "This source needs verification. Open its website from Sources, then retry this action.") }
            return
        }
        try {
            request.requireFresh(); AppGraph.sourceSessions.requireCurrent(request.authority)
            val account = retainedAccount ?: initialAccount ?: AppGraph.mediaDatabase.accountScope(request.authority.profileId)
            check(account.profileId == request.authority.profileId); AppGraph.requireReadingAccount(account)
            val filters = retainedFilters ?: before.filters?.let { SourceFilterRetry.capture(it) }
            if (!current(number, snapshot) || filterNumber != null && filterGeneration != filterNumber) return
            AppGraph.requireReadingAccount(account)
            browserPending = BrowserPending(request, number, snapshot, retry, filters, originalQuery, filterNumber, account, imageAnchor)
            _state.update { it.copy(browserRequest = request, message = "This source needs sign-in or verification before continuing.") }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (current(number, snapshot)) _state.update { it.copy(message = "The source changed before verification could open. Refresh and try again.") }
        }
    }

    fun dismissBrowserRequest(request: CompiledBrowserRequest) {
        if (browserPending?.request !== request) return
        browserPending = null
        _state.update { it.copy(browserRequest = null, message = "Source verification canceled. Retry when you are ready.") }
    }

    fun beginBrowserRequest(request: CompiledBrowserRequest): Boolean {
        val pending = browserPending?.takeIf { it.request === request } ?: return false
        if (!current(pending.number, pending.stamp) || pending.filterNumber != null && pending.filterNumber != filterGeneration) {
            dismissBrowserRequest(request); return false
        }
        // The user has handed off the options dialog. Its disposal/cancellation cannot retire
        // the independent browser action; new catalogue work still changes the main generation.
        browserPending = BrowserPending(pending.request, pending.number, pending.stamp, pending.retry, pending.filters,
            pending.query, null, pending.account, pending.imageAnchor)
        filterGeneration++; filterWork?.cancel(); filterWork = null
        _state.update { it.copy(filtersLoading = false) }
        return true
    }

    /** Runs in the browser opening job, before exclusive controller admission retires resources. */
    suspend fun prepareBrowserRequest(request: CompiledBrowserRequest) {
        val pending = requireNotNull(browserPending?.takeIf { it.request === request })
        check(current(pending.number, pending.stamp))
        AppGraph.requireReadingAccount(pending.account)
        AppGraph.sourceSessions.requireCurrent(request.authority)
        check(saveBeforeNavigation(pending.number, pending.stamp))
        val old = _state.value.imageReader
        old?.closeAndJoin()
        check(current(pending.number, pending.stamp) && browserPending === pending)
        if (old != null) _state.update { it.copy(imageReader = null, imageRetry = pending.imageAnchor) }
    }

    fun verifyImage(reader: SourceImageReaderState, page: Int, fraction: Double, request: CompiledBrowserRequest) {
        val root = _state.value.imageReader ?: return
        if (_state.value.busy || browserPending != null || !visible.value || resultStamp != stamp() ||
            (root !== reader && root.strip?.contains(reader) != true) || page !in reader.pages.indices ||
            reader.pages[page].authority != request.authority) return
        val anchor = runCatching { SourceImageResumeAnchor.capture(reader, page, fraction) }.getOrNull() ?: return
        val number = generation; val snapshot = stamp()
        viewModelScope.launch {
            try {
                reader.verifyPage(page)
                if (_state.value.imageReader !== root || (root !== reader && root.strip?.contains(reader) != true)) return@launch
                check(AppGraph.readingProgress.isProgressCurrent(reader.unit.profileId, reader.unit.media, anchor.origin))
                offerBrowser(request, number, snapshot, { reopenImage(anchor) }, retainedAccount = anchor.account,
                    imageAnchor = anchor, allowImageReader = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (current(number, snapshot)) _state.update { it.copy(message = "This reading session changed. Reopen the chapter before verifying the source.") } }
        }
    }

    private fun reopenImage(anchor: SourceImageResumeAnchor) = openImages(anchor.unit, anchor.preview, anchor = anchor)
    fun retryImageChapter() { _state.value.imageRetry?.let(::reopenImage) }

    /** Browser cleanup has completed before this callback. Never revive its retired filter window. */
    fun browserClosed(request: CompiledBrowserRequest, retry: Boolean) {
        val pending = browserPending?.takeIf { it.request === request } ?: return
        if (!current(pending.number, pending.stamp) || pending.filterNumber != null && pending.filterNumber != filterGeneration) {
            dismissBrowserRequest(request); return
        }
        browserPending = null
        val number = ++generation; val snapshot = stamp()
        work?.cancel()
        _state.update { it.copy(browserRequest = null, filterOptions = null, busy = true, message = null, more = false,
            continuation = null, imageRetry = pending.imageAnchor) }
        work = viewModelScope.launch {
            var options: SourceCatalogFilters? = null
            try {
                AppGraph.requireReadingAccount(pending.account)
                request.requireFresh(); AppGraph.sourceSessions.requireCurrent(request.authority)
                if (pending.filters != null) {
                    options = catalogue.filters(owner, "$route:filters", snapshot.first ?: "default")
                    val applied = pending.filters.restore(requireNotNull(options), pending.query)
                    AppGraph.sourceSessions.requireCurrent(request.authority)
                    if (!current(number, snapshot)) return@launch
                    _state.update { it.copy(filters = applied) }; options = null
                }
                AppGraph.requireReadingAccount(pending.account)
                AppGraph.sourceSessions.requireCurrent(request.authority)
                if (!current(number, snapshot)) return@launch
                _state.update { it.copy(busy = false, message = if (retry) null else "Source verification closed. Refresh to continue browsing.") }
                if (retry) pending.retry()
            } catch (required: SourceBrowserActionRequired) {
                if (retry) offerBrowser(required.request, number, snapshot, pending.retry, retainedFilters = pending.filters,
                    originalQuery = pending.query, retainedAccount = pending.account, imageAnchor = pending.imageAnchor, allowImageReader = true)
                else if (current(number, snapshot)) _state.update { it.copy(message = "Source verification canceled. Reload filters when you are ready.") }
            } catch (_: SourceFilterRetryChanged) {
                if (current(number, snapshot)) {
                    val fresh = options
                    _state.update { it.copy(filterOptions = fresh, message = "Source filters changed. Open Filters to review your selections before retrying.") }
                    options = null
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current(number, snapshot)) _state.update { it.copy(message = "The source session changed or could not be confirmed. Refresh the source and review filters before retrying.") }
            } finally {
                withContext(NonCancellable) { options?.closeAndJoin() }
                if (current(number, snapshot)) _state.update { it.copy(busy = false) }
            }
        }
    }

    fun refresh() { load(1, _state.value.query.trim()) }
    fun openPastedLink() = openPastedLink(_state.value.query.trim())
    private fun openPastedLink(url: String) {
        if (_state.value.busy) return
        launch("This link could not be verified in the selected source. Search for the title here instead.", retry = { openPastedLink(url) }) { epoch, snapshot ->
            if (!saveBeforeNavigation(epoch, snapshot)) return@launch
            val item = catalogue.selectedLink(owner, route, url, snapshot.first ?: "default")
            if (!current(epoch, snapshot)) return@launch
            if (item == null || (selection != null && !selection.matches(item.ref)) ||
                (SettingsStore.hideAdultContent.value && item.isAdult != false)) {
                _state.update { it.copy(message = "No unique visible title matched this link. Search for the title in this source instead.") }
                return@launch
            }
            val category = if (SettingsStore.preferDub.value) "dub" else "sub"
            val detail = catalogue.detail(owner, route, item, category)
            check(!SettingsStore.hideAdultContent.value || detail.item.isAdult == false)
            if (!current(epoch, snapshot)) return@launch
            resultStamp = snapshot
            _state.update { it.copy(detailsOpen = true, detail = detail, units = detail.units, audioCategory = category) }
        }
    }
    fun reconnectSavedTitle() {
        val item = initialItem ?: return
        if (_state.value.busy || _state.value.reconnecting || _state.value.detail != null) return
        _state.update { it.copy(reconnecting = true, query = item.title.take(512)) }
        refresh()
    }
    fun homeSection(id: String) {
        if (_state.value.busy || _state.value.homeSections.none { it.id == id }) return
        _state.update { it.copy(query = "") }
        load(1, "", id)
    }
    fun more() {
        val before = _state.value
        if (!before.busy && before.more) load(before.page + 1, before.submittedQuery)
    }
    private fun load(page: Int, query: String, sectionId: String? = _state.value.homeSection?.id) {
        val number = if (page > 1 && resultStamp != stamp()) 1 else page
        if (number == 1) captureVideoPosition()
        launch("The catalogue could not be loaded. Refresh or return to Sources to review this package and its settings.",
            retry = { load(1, query, sectionId) }) { epoch, snapshot ->
            if (number == 1) {
                if (!saveBeforeNavigation(epoch, snapshot)) return@launch
                _state.value.video?.let { videoProgress.release(it) }
                _state.value.imageReader?.close()
                _state.value.reader?.images?.close()
                _state.update { it.copy(items = emptyList(), page = 0, more = false, continuation = null, detailsOpen = false, detail = null, units = null,
                    audioCategory = null,
                    reader = null, imageReader = null, video = null, submittedQuery = query) }
            }
            val category = if (SettingsStore.preferDub.value) "dub" else "sub"
            val continuation = _state.value.continuation.takeIf { number > 1 }
            val filters = _state.value.filters
            // Sources without POPULAR keep their SEARCH window for subsequent empty-query pages.
            val result = if (filters != null || query.isNotEmpty() || continuation?.method == SourceMethod.SEARCH)
                catalogue.search(owner, route, query, number, category, continuation, snapshot.first, filters) else {
                val sections = if (number == 1) {
                    try { catalogue.homeSections(owner, route) }
                    catch (_: SourceMethodUnavailable) { emptyList() }
                } else _state.value.homeSections
                if (!current(epoch, snapshot)) return@launch
                val section = sections.firstOrNull { it.id == sectionId } ?: sections.firstOrNull()
                _state.update { it.copy(homeSections = sections, homeSection = section) }
                try { catalogue.popular(owner, route, number, category, section, snapshot.first, continuation, filters) }
                catch (_: SourceMethodUnavailable) { catalogue.search(owner, route, "", number, category, continuation, snapshot.first, filters) }
            }
            if (current(epoch, snapshot)) {
                resultStamp = snapshot
                _state.update { it.withPage(result, number, SettingsStore.hideAdultContent.value, selection).copy(submittedQuery = query) }
            }
        }
    }

    fun select(item: SourceMediaItem, resumeUnitId: String? = null) {
        if (resultStamp != stamp()) { refresh(); return }
        _state.update { it.copy(detailsOpen = true, detail = null, units = null) }
        launch("Details could not be loaded. Return to the results or refresh the source catalogue.",
            retry = { select(item, resumeUnitId) }) { epoch, snapshot ->
            val category = if (SettingsStore.preferDub.value) "dub" else "sub"
            val detail = catalogue.detail(owner, route, item, category)
            check(!SettingsStore.hideAdultContent.value || detail.item.isAdult == false)
            if (!current(epoch, snapshot)) return@launch
            val units = if (resumeUnitId != null && detail.units == null)
                catalogue.units(owner, route, detail.item, category) else detail.units
            if (!current(epoch, snapshot)) return@launch
            _state.update { it.copy(detail = detail, units = units, audioCategory = category, busy = false) }
            if (resumeUnitId != null) {
                val unit = sourceResumeUnit(units.orEmpty(), detail.item, resumeUnitId)
                if (unit == null) _state.update { it.copy(message = "The saved episode or chapter is no longer available. Choose from this source's current list; your saved position is unchanged.") }
                else when (unit.media.kind) {
                    MediaKind.NOVEL -> readNovel(unit)
                    MediaKind.MANGA, MediaKind.COMIC -> readImages(unit)
                    else -> playVideo(unit)
                }
            }
        }
    }
    fun audioCategory(category: String) {
        val before = _state.value
        val item = before.detail?.item ?: return
        if (before.busy || resultStamp != stamp() || category == before.sourceAudioCategory(SettingsStore.preferDub.value) ||
            sourceTitleAudioChoices(item).none { it.category == category && it.count > 0 }) return
        captureVideoPosition()
        launch("This audio's episode list could not be loaded. Your previous selection and saved position are unchanged.") { epoch, snapshot ->
            if (!saveBeforeNavigation(epoch, snapshot)) return@launch
            val detail = catalogue.detail(owner, route, item, category)
            check(!SettingsStore.hideAdultContent.value || detail.item.isAdult == false)
            if (!current(epoch, snapshot)) return@launch
            val units = detail.units ?: catalogue.units(owner, route, detail.item, category)
            if (!current(epoch, snapshot)) return@launch
            before.video?.let { videoProgress.release(it, savePosition = false) }
            _state.update { it.copy(detail = detail, units = units, audioCategory = category, video = null) }
        }
    }
    fun chapters() {
        val item = _state.value.detail?.item ?: return
        loadChapters(item)
    }
    private fun loadChapters(item: SourceMediaItem) {
        launch("The source's chapter or episode list could not be loaded.", retry = { loadChapters(item) }) { epoch, snapshot ->
            val units = catalogue.units(owner, route, item, _state.value.sourceAudioCategory(SettingsStore.preferDub.value))
            if (current(epoch, snapshot)) _state.update { it.copy(units = units) }
        }
    }
    fun downloadChapters(chapters: List<SourceMediaUnit>) {
        val before = _state.value
        val item = before.detail?.item ?: return
        if (before.busy || chapters.isEmpty() || resultStamp != stamp()) return
        launch("These chapters could not be queued. Check your profile, source and available storage, then retry.") { number, snapshot ->
            val valid = withContext(Dispatchers.Default) {
                val allowed = before.units.orEmpty().toHashSet()
                chapters.all { it in allowed && it.unavailable == null }
            }
            if (!valid || !current(number, snapshot)) return@launch
            val account = sourceAccount(item.profileId)
            val count = AppGraph.readingDownloadQueue.enqueue(account, owner, "reading-download:$owner", item.title, chapters, item.isAdult)
            if (current(number, snapshot)) _state.update { it.copy(message = if (count == 0) "These chapters are already saved or queued." else "$count chapters queued. Open Downloads → Reading downloads to follow progress or read offline.") }
        }
    }
    fun back() {
        val video = _state.value.video ?: videoProgress.state.value?.video?.takeIf { it.result.authority.installation.ownerKey == owner }
        if (video != null) {
            videoProgress.capture()
            PlaybackService.pauseActivePlayback()
            launch("The playback position could not be saved. Check available storage and try again.") { epoch, snapshot ->
                if (saveBeforeNavigation(epoch, snapshot)) {
                    videoProgress.release(video, savePosition = false)
                    _state.update { it.copy(video = null, message = null) }
                }
            }
            return
        }
        if (_state.value.reader != null || _state.value.imageReader != null) {
            launch("The current position could not be saved. Check available storage and try again.") { epoch, snapshot ->
                if (saveBeforeNavigation(epoch, snapshot)) {
                    _state.value.imageReader?.closeAndJoin(); _state.value.reader?.images?.closeAndJoin()
                    _state.update { it.copy(reader = null, imageReader = null, message = null) }
                }
            }
            return
        }
        generation++; work?.cancel(); work = null
        _state.update { it.copy(detailsOpen = false, detail = null, units = null, audioCategory = null, busy = false, message = null) }
    }

    fun leaveUnsavedReader(unit: SourceMediaUnit) {
        val before = _state.value
        if (before.busy || !before.saveFailed || (before.reader?.unit !== unit && before.imageReader?.unit !== unit) || resultStamp != stamp()) return
        launch("The reader could not be closed. Try again.") { epoch, snapshot ->
            try { listOfNotNull(progress.flush(), imageProgress.flush()).awaitAll() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The viewer explicitly chose to abandon this failed write. */ }
            if (!current(epoch, snapshot)) return@launch
            progress.discardPending(); imageProgress.discardPending()
            before.imageReader?.close(); before.reader?.images?.close()
            _state.update { it.copy(reader = null, imageReader = null, busy = false, message = null, saveFailed = false) }
        }
    }

    fun retryReadingSave(unit: SourceMediaUnit) {
        val before = _state.value
        if (before.busy || !before.saveFailed || (before.reader?.unit !== unit && before.imageReader?.unit !== unit) || resultStamp != stamp()) return
        launch("The current position could not be saved. Check available storage and try again.") { epoch, snapshot ->
            saveBeforeNavigation(epoch, snapshot)
        }
    }

    private fun captureVideoPosition(): Long? {
        val video = _state.value.video ?: return null
        val clock = PlaybackService.sourcePosition(video.media.session.key) ?: return null
        PlaybackService.pauseActivePlayback()
        videoPosition(video, clock.first, clock.second, clock.third)
        return clock.second
    }

    fun videoPosition(video: SourceVideoState, url: String, positionMs: Long, durationMs: Long, final: Boolean = false) {
        if (_state.value.video === video) videoProgress.position(video, url, positionMs, durationMs, final)
    }

    fun playVideo(unit: SourceMediaUnit, selected: Int? = null, autoAdvanced: Boolean = false) {
        val before = _state.value
        if (before.busy || unit.media.kind !in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) ||
            unit.unavailable != null || unit !in before.units.orEmpty() || resultStamp != stamp()) return
        val prior = before.video?.takeIf { it.unit === unit }
        if (selected != null) prior?.selectManually()
        val quality = prior?.requestedQuality ?: SettingsStore.defaultQuality.value
        val preferDub = prior?.preferredDub ?: (before.sourceAudioCategory(SettingsStore.preferDub.value) == "dub")
        val privateSession = prior?.privateSession == true || com.anilili.data.privacy.IncognitoMode.on
        val playWhenReady = prior?.let { PlaybackService.sourcePlayIntent(it.media.session.key) }
        val position = captureVideoPosition()
        launch("This video source could not be opened. Choose another available source or return to the episode list.", keepVideoResolution = prior != null) { epoch, snapshot ->
            if (!saveBeforeNavigation(epoch, snapshot)) return@launch
            val result = prior?.result ?: videoProgress.resolve(catalogue, owner, route, unit, if (preferDub) "dub" else "sub", snapshot)
            val choice = selected ?: initialSourceVideo(result.sources, quality, preferDub)
                ?: error("Unsupported source video")
            val source = result.sources.getOrNull(choice)?.takeIf(::sourceVideoSupported) ?: error("Unsupported source video")
            val account = prior?.account ?: sourceAccount(unit.profileId)
            AppGraph.requireReadingAccount(account)
            val origin = prior?.origin ?: AppGraph.videoProgress.captureProgressOrigin(account)
            val stored = AppGraph.videoProgress.get(account, unit.media, unit.unitId)
            val start = if (prior != null && position != null) position else stored?.takeUnless { it.completed }?.positionMs ?: 0L
            var prepared: SourceVideoMedia? = null
            try {
                val media = withContext(Dispatchers.IO) {
                    sourceVideoMedia(source, AppGraph.sourceSessions.videoTransport(result, choice) {
                        AppGraph.requireReadingAccount(account)
                    }).also { prepared = it }
                }
                if (!current(epoch, snapshot)) return@launch
                AppGraph.requireReadingAccount(account)
                AppGraph.sourceSessions.requireCurrent(result.authority)
                val neighbours = withContext(Dispatchers.Default) { sourceVideoNeighbours(before.units.orEmpty(), unit) }
                if (!current(epoch, snapshot)) return@launch
                val history = before.detail?.item?.let {
                    AppGraph.sourceLibrary.prepareHistory(account, result.authority.installation, it, unit, privateSession)
                }
                if (!current(epoch, snapshot)) return@launch
                val video = SourceVideoState(unit, result, choice, media, account, snapshot, start,
                    before.detail?.item?.title ?: unit.title, privateSession,
                    neighbours.first, neighbours.second, autoAdvanced, history, origin, quality, preferDub,
                    selected != null || prior?.manualSource == true, playWhenReady)
                videoProgress.adopt(video, before.detail, before.units.orEmpty())
                _state.update { it.copy(video = video, reader = null, imageReader = null) }
                prepared = null
            } finally { prepared?.close() }
        }
    }

    fun leaveUnsavedVideo(video: SourceVideoState) {
        if (_state.value.busy || !_state.value.saveFailed || videoProgress.state.value?.video !== video ||
            video.result.authority.installation.ownerKey != owner) return
        captureVideoPosition()
        launch("The player could not be closed. Try again.") { epoch, snapshot ->
            try { videoProgress.flush()?.await() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The viewer explicitly chose to abandon this failed write. */ }
            if (!current(epoch, snapshot)) return@launch
            videoProgress.discardPending()
            videoProgress.release(video, savePosition = false)
            _state.update { it.copy(video = null, saveFailed = false, message = null) }
        }
    }

    fun readNovel(unit: SourceMediaUnit, preview: Boolean = false) {
        if (unit.media.kind != MediaKind.NOVEL || unit.unavailable != null || unit !in _state.value.units.orEmpty() || resultStamp != stamp()) return
        val chapters = _state.value.units.orEmpty()
        val privateSession = com.anilili.data.privacy.IncognitoMode.on
        launch("This chapter could not be loaded. Retry or return to the chapter list.") { epoch, snapshot ->
            if (!saveBeforeNavigation(epoch, snapshot)) return@launch
            _state.value.imageReader?.closeAndJoin(); _state.value.reader?.images?.closeAndJoin()
            _state.update { it.copy(reader = SourceNovelReaderState(unit, preview), imageReader = null) }
            val text = catalogue.text(owner, route, unit)
            val account = sourceAccount(unit.profileId)
            val origin = AppGraph.readingProgress.captureProgressOrigin(account)
            val reader = withContext(Dispatchers.Default) {
                val document = novelDocument(text)
                val ordered = ascendingReadingChapters(chapters)
                val index = ordered.indexOf(unit)
                SourceNovelReaderState(unit, preview, document,
                    previous = adjacentReadingChapter(ordered, index, -1)?.let(ordered::get),
                    next = adjacentReadingChapter(ordered, index, 1)?.let(ordered::get),
                    chapterLabel = "Chapter ${readingChapterNumber(ordered, index)} of ${readingChapterCount(ordered)}", chapters = ordered)
            }
            val document = reader.document!!
            val (permille, offset) = AppGraph.readingProgress.novelResume(unit.profileId, unit.media, unit.unitId, document.revision)
            val pages = text.illustrations.mapNotNull { it.image }
            val ids = document.illustrations.mapNotNull { it.pageId }
            val imageAnchor = AppGraph.readingProgress.novelImageResume(unit.profileId, unit.media, unit.unitId, document.revision, ids)
                ?: document.imageAnchorAt(permille)
            AppGraph.mediaDatabase.transaction(unit.profileId) { requireAccountScope(account) }
            AppGraph.sourceSessions.requireCurrent(requireNotNull(text.authority))
            val anchor = (offset ?: (permille.toLong() * document.length / 1000).toInt()).coerceIn(0, document.length)
            val history = if (preview) null else prepareHistory(unit, account, privateSession)
            check(AppGraph.readingProgress.isProgressCurrent(unit.profileId, unit.media, origin))
            if (current(epoch, snapshot)) _state.update { it.copy(reader = SourceNovelReaderState(unit, preview, document, anchor,
                reader.previous, reader.next, reader.chapterLabel, account, reader.chapters,
                images = SourceImageReaderState(unit, preview, pages = pages, pageIds = ids, account = account), imageAnchor = imageAnchor,
                hasSavedPosition = offset != null || permille > 0, history = history, privateSession = privateSession, origin = origin)) }
        }
    }

    fun readerPosition(unit: SourceMediaUnit, offset: Int, permille: Int, imageAnchor: String? = null) {
        val reader = _state.value.reader ?: return
        val document = reader.document ?: return
        if (_state.value.busy || reader.unit !== unit || reader.preview || !document.hasContent || !visible.value || resultStamp != stamp()) return
        if (imageAnchor != null && parseImageReadingAnchor(imageAnchor)?.first !in reader.images?.pageIds.orEmpty()) return
        progress.position(NovelProgressMark(unit.profileId, unit.media, unit.unitId, document.revision,
            offset.coerceIn(0, document.length), permille.coerceIn(0, 1000), stamp(), reader.account, imageAnchor,
            privateSession = reader.privateSession || com.anilili.data.privacy.IncognitoMode.on, history = reader.history, origin = reader.origin))
    }

    fun readImages(unit: SourceMediaUnit, preview: Boolean = false, cursor: SourceImageCursor? = null) = openImages(unit, preview, cursor)
    private fun openImages(unit: SourceMediaUnit, preview: Boolean, cursor: SourceImageCursor? = null,
        anchor: SourceImageResumeAnchor? = null, privateSessionOverride: Boolean = false) {
        if (unit.media.kind !in setOf(MediaKind.MANGA, MediaKind.COMIC) || unit.unavailable != null ||
            unit !in _state.value.units.orEmpty() || resultStamp != stamp()) return
        val prior = _state.value.imageReader
        if (cursor != null && (prior == null || !cursor.belongsTo(prior) || cursor.reader.unit !== unit || cursor.reader.preview != preview)) return
        val retained = anchor ?: cursor?.let { SourceImageResumeAnchor.capture(it.reader, it.page, it.fraction) }
        val chapters = _state.value.units.orEmpty()
        val privateSession = retained?.privateSession == true || privateSessionOverride || com.anilili.data.privacy.IncognitoMode.on
        launch("This chapter or its original page could not be loaded. Retry or choose a chapter from the list.",
            retry = { openImages(unit, preview, anchor = retained, privateSessionOverride = privateSession) },
            allowImageReader = true, imageAnchor = retained) { epoch, snapshot ->
            if (!saveBeforeNavigation(epoch, snapshot)) return@launch
            val account = sourceAccount(unit.profileId)
            if (retained != null) {
                check(retained.account == account && retained.unit === unit && retained.preview == preview)
                check(AppGraph.readingProgress.isProgressCurrent(unit.profileId, unit.media, retained.origin))
            }
            if (cursor != null) check(_state.value.imageReader === prior && cursor.belongsTo(requireNotNull(prior)) && cursor.reader.account == account)
            _state.value.imageReader?.closeAndJoin(); _state.value.reader?.images?.closeAndJoin()
            _state.update { it.copy(imageReader = SourceImageReaderState(unit, preview), reader = null) }
            val ordered = withContext(Dispatchers.Default) { ascendingReadingChapters(chapters) }
            val reader = imageChapter(unit, preview, ordered, account, true, privateSession, cursor, retained)
            if (current(epoch, snapshot)) {
                if (reader.pageCount > 0) reader.strip = SourceImageStrip(reader, viewModelScope,
                    load = { next -> imageChapter(next, preview, ordered, account, false, privateSession) }, flush = ::flushImagePosition,
                    verify = {
                        check(current(epoch, snapshot) && _state.value.imageReader === reader)
                        AppGraph.mediaDatabase.transaction(unit.profileId) { requireAccountScope(account) }
                    })
                _state.update { it.copy(imageReader = reader, imageRetry = null) }
            } else reader.closeAndJoin()
        }
    }

    private suspend fun imageChapter(unit: SourceMediaUnit, preview: Boolean, ordered: List<SourceMediaUnit>, account: AccountScope,
        resume: Boolean, privateSession: Boolean, cursor: SourceImageCursor? = null,
        anchor: SourceImageResumeAnchor? = null): SourceImageReaderState {
        val origin = anchor?.origin ?: AppGraph.readingProgress.captureProgressOrigin(account)
        val pages = catalogue.pages(owner, route, unit)
        try {
        val ids = withContext(Dispatchers.Default) { sourcePageIds(pages) }
        val (page, fraction) = anchor?.resolve(unit, account, ids) ?: cursor?.resolve(ids)
            ?: if (resume && pages.isNotEmpty()) AppGraph.readingProgress.imageResume(unit.profileId, unit.media, unit.unitId, ids) else 0 to 0.0
        val index = ordered.indexOf(unit)
        check(index >= 0)
        AppGraph.mediaDatabase.transaction(unit.profileId) { requireAccountScope(account) }
        pages.firstOrNull()?.authority?.let { AppGraph.sourceSessions.requireCurrent(it) }
        val history = if (preview) null else prepareHistory(unit, account, privateSession)
        check(AppGraph.readingProgress.isProgressCurrent(unit.profileId, unit.media, origin))
        cursor?.reader?.origin?.let { check(AppGraph.readingProgress.isProgressCurrent(unit.profileId, unit.media, it)) }
        return SourceImageReaderState(unit, preview, pages, ids, page, fraction,
            adjacentReadingChapter(ordered, index, -1)?.let(ordered::get), adjacentReadingChapter(ordered, index, 1)?.let(ordered::get),
            "Chapter ${readingChapterNumber(ordered, index)} of ${readingChapterCount(ordered)}", account, ordered,
            history = history, privateSession = privateSession, origin = origin)
        } catch (failure: Throwable) { withContext(NonCancellable) { closeSourcePageResourcesAndJoin(pages) }; throw failure }
    }

    fun imagePosition(unit: SourceMediaUnit, page: Int, fraction: Double) {
        val root = _state.value.imageReader ?: return
        val reader = if (root.unit === unit) root else root.strip?.snapshot?.value?.chapters?.singleOrNull { it.unit === unit } ?: return
        if (_state.value.busy || root.strip?.contains(reader) == false || reader.preview || !visible.value || resultStamp != stamp() || page !in reader.pages.indices ||
            !fraction.isFinite() || fraction !in 0.0..1.0) return
        val account = reader.account ?: return
        imageProgress.position(ImageProgressMark(unit.profileId, unit.media, unit.unitId, page, reader.pages.size,
            reader.pageIds[page], fraction, stamp(), account,
            privateSession = reader.privateSession || com.anilili.data.privacy.IncognitoMode.on, history = reader.history, origin = reader.origin))
    }

    suspend fun flushImagePosition() { imageProgress.flush()?.await() }

    override fun onCleared() {
        filterGeneration++; filterWork?.cancel()
        closeFilters()
        videoProgress.cancelResolution(owner, route)
        _state.value.imageReader?.close(); _state.value.reader?.images?.close()
    }
}
