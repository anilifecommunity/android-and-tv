package com.anilili.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.anilili.BuildConfig
import com.anilili.data.cache.AppCache
import com.anilili.data.remote.AniListClient
import com.anilili.data.remote.AniZipClient
import com.anilili.data.remote.AniSkipClient
import com.anilili.data.remote.AnivexaClient
import com.anilili.data.remote.AppDns
import com.anilili.data.remote.JikanClient
import com.anilili.data.remote.KonohaClient
import com.anilili.data.remote.MalClient
import com.anilili.data.remote.MiruroEmbedResolver
import com.anilili.data.remote.PipeClient
import com.anilili.data.remote.OpenSubtitlesClient
import com.anilili.data.remote.TmdbClient
import com.anilili.diagnostics.DiagnosticsHttpEventListener
import com.anilili.data.device.isTelevision
import com.anilili.data.device.hasConservativeMemoryBudget
import com.anilili.data.extensions.ExtensionRepositoryRegistry
import com.anilili.data.extensions.SourceSessionController
import com.anilili.data.extensions.SourceCatalogRepository
import com.anilili.data.extensions.SourceImageRepository
import com.anilili.data.extensions.closeSourcePageResourcesAndJoin
import com.anilili.data.extensions.SourcePackageInstaller
import com.anilili.data.extensions.NativeSourcePreferences
import com.anilili.data.extensions.NativeExtensionFiles
import com.anilili.data.extensions.NativeRuntimeRecovery
import com.anilili.data.extensions.NativePackageClient
import com.anilili.data.extensions.NativePackageInstaller
import com.anilili.data.extensions.CloudStreamPluginLoader
import com.anilili.data.extensions.MihonPluginLoader
import com.anilili.data.extensions.MihonArchiveInspector
import com.anilili.data.extensions.NativeSettingsBroker
import com.anilili.data.extensions.NativeSourceRuntime
import com.anilili.data.extensions.CompiledSourceRuntime
import com.anilili.data.extensions.KotatsuBundledInventory
import com.anilili.data.extensions.CompiledSourceInventory
import com.anilili.data.extensions.CompiledSourceSettingsVisit
import com.anilili.data.extensions.NativeSourceBrowserFactory
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.MediaDatabase
import com.anilili.data.library.ApplicationStartup
import com.anilili.data.library.LegacyLibraryRuntime
import com.anilili.data.library.LegacyLibraryStartup
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LibraryStartupState
import com.anilili.data.reading.*
import com.anilili.data.model.ReadingDownload
import com.anilili.data.model.withoutCleanupReceipt
import com.anilili.data.model.ReadingDownloadFailure
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.requirePhysicalProgress
import com.anilili.playback.PlaybackStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Cache
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Tiny manual DI container. Built once from [MiruroApp.onCreate] and read by ViewModels.
 * Avoids pulling in Hilt for a project this size.
 */
object AppGraph {
    private lateinit var applicationContext: Context
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var startupConfigured = false
    private var startupContext: Context? = null
    internal val legacyLibraryRuntime by lazy {
        LegacyLibraryRuntime(mediaDatabase, { Profiles.storageProfileId }, LibraryStore::acceptCommitted)
    }
    private val legacyLibraryStartup by lazy {
        LegacyLibraryStartup(legacyLibraryRuntime, applicationScope,
            rawLibrary = { applicationContext.getSharedPreferences("miruro_library", Context.MODE_PRIVATE).all },
            rawLegacySettings = { applicationContext.getSharedPreferences("anilili_settings", Context.MODE_PRIVATE).all })
    }
    private val applicationStartup by lazy {
        ApplicationStartup(applicationScope, bootstrap = { bootstrapApplication(checkNotNull(startupContext)) },
            initializeSettings = { SettingsStore.init(checkNotNull(startupContext), it) })
    }
    internal val applicationStartupState get() = applicationStartup.state
    internal fun startApplication(context: Context) {
        startupContext = context.applicationContext
        startupConfigured = true
        applicationStartup.start()
    }
    internal fun retryApplicationStartup() = applicationStartup.retry()
    internal fun hasStartupFailed() = applicationStartupState.value is LibraryStartupState.Failed

    /** WorkManager may start before Application.onCreate; production must wait even then. */
    internal suspend fun awaitApplicationReady(context: Context? = null) {
        if (startupConfigured || context?.applicationContext is com.anilili.MiruroApp) applicationStartup.awaitReady()
    }

    internal suspend fun readyForBackgroundWork(context: Context): Boolean = try {
        awaitApplicationReady(context)
        true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { false } // The existing work stays pending; failed startup owns recovery.

    private suspend fun bootstrapApplication(context: Context): LegacyLibraryStartup = withContext(Dispatchers.IO) {
        // No per-profile preference/cipher/DataStore is opened until the pending file switch lands.
        Profiles.init(context)
        com.anilili.data.privacy.IncognitoMode.init(context)
        com.anilili.data.remote.CloudflareClearanceStore.init(context, applicationScope)
        init(context)
        com.anilili.data.auth.AuthManager.init(context)
        com.anilili.data.auth.MalAuthManager.init(context, httpClient)
        com.anilili.data.auth.SimklAuthManager.init(context, httpClient)
        com.anilili.data.auth.OpenSubtitlesAuthManager.init(context, openSubtitles)
        com.anilili.data.discord.DiscordAuthManager.init(context, httpClient)
        LibraryStore.init(context, legacyLibraryRuntime)
        com.anilili.data.library.SearchHistoryStore.init(context)
        NetworkIdentity.init(context)
        ProviderSpeed.init(context)
        com.anilili.data.settings.SettingsSearchHistory.init(context)
        legacyLibraryStartup
    }
    internal val mediaDatabase by lazy { MediaDatabase(applicationContext) }
    internal val trackerReview by lazy { com.anilili.data.library.TrackerReviewStore(mediaDatabase, legacyLibraryRuntime) }
    internal val readingProgress by lazy { ReadingProgressStore(mediaDatabase) }
    internal val videoProgress by lazy { com.anilili.data.storage.VideoProgressStore(mediaDatabase) }
    internal val sourceLibrary by lazy { com.anilili.data.library.SourceLibraryStore(applicationContext, mediaDatabase) }
    internal val sourceGroups by lazy { com.anilili.data.library.SourceGroupStore(mediaDatabase) }
    internal val sourceLists by lazy { com.anilili.data.library.SourceListStore(mediaDatabase) }
    private val sourceProgressScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    internal fun cleanupNativeSources(action: suspend () -> Unit) {
        sourceProgressScope.launch(Dispatchers.IO) { action() }
    }
    private fun sourceProgressStamp() = Profiles.activeId.value to SettingsStore.extensionConfigurationRevision.value
    private val sourceNovelProgressHolder = lazy { ReadingProgressWriter<NovelProgressMark>(sourceProgressScope,
        accept = { sourceProgressStamp() == it.stamp }, save = {
            it.account?.let { account -> requireReadingAccount(account) }
            readingProgress.save(it.profileId, it.media, it.unitId, it.permille, 1000, it.privateSession,
                textOffset = it.offset, textRevision = it.revision, account = it.account, novelImageAnchor = it.imageAnchor, history = it.history, origin = it.origin)
        }, failed = {}) }
    internal val sourceNovelProgress by sourceNovelProgressHolder
    private val sourceImageProgressHolder = lazy { ReadingProgressWriter<ImageProgressMark>(sourceProgressScope,
        accept = { sourceProgressStamp() == it.stamp }, save = {
            requireReadingAccount(it.account)
            readingProgress.save(it.profileId, it.media, it.unitId, it.page, it.total, it.privateSession,
                pageFraction = it.fraction, pageId = it.pageId, account = it.account, history = it.history, origin = it.origin)
        }, failed = {}) }
    internal val sourceImageProgress by sourceImageProgressHolder
    private val sourceVideoPlaybackHolder = lazy { com.anilili.playback.SourceVideoPlayback(
        sourceProgressScope,
        stamp = ::sourceProgressStamp,
        verify = { video -> withContext(Dispatchers.Default) {
            sourceSessions.requireCurrent(video.result.authority)
            requireReadingAccount(video.account)
            mediaDatabase.transaction(video.account.profileId) {
                requireAccountScope(video.account)
                requirePhysicalProgress(video.origin, video.unit.media.target)
            }
            com.anilili.playback.LocalStreamProxy.checkSourceSession(video.media.session.key)
        } },
        save = { video, position, duration, privateSession ->
            requireReadingAccount(video.account)
            videoProgress.save(video.account, video.unit.media, video.unit.unitId, position, duration, privateSession, history = video.history, origin = video.origin)
        }, incognito = { com.anilili.data.privacy.IncognitoMode.on },
        playable = { result -> result.sources.any { com.anilili.ui.sources.sourceVideoSupported(it) } },
        preferred = { video -> com.anilili.ui.sources.initialSourceVideo(video.result.sources, video.requestedQuality, video.preferredDub) },
        prepareVariant = { video, index ->
            var prepared: com.anilili.playback.SourceVideoMedia? = null
            try {
                val media = withContext(Dispatchers.IO) {
                    val source = video.result.sources[index]
                    com.anilili.ui.sources.sourceVideoMedia(source, sourceSessions.videoTransport(video.result, index) {
                        requireReadingAccount(video.account)
                    }).also { prepared = it }
                }
                prepared = null
                media
            } finally { prepared?.close() }
        },
        captions = { video -> withContext(Dispatchers.IO) {
            requireReadingAccount(video.account)
            com.anilili.ui.sources.sourceVideoCaptions(video.result.sources[video.selected], video.media.session)
        } }) }
    internal val sourceVideoPlayback by sourceVideoPlaybackHolder

    internal suspend fun quiesceSourceProgressForProfileSwitch() = withContext(Dispatchers.Main.immediate) {
        if (sourceVideoPlaybackHolder.isInitialized()) sourceVideoPlayback.capture()
        com.anilili.data.reading.ReadingProgressWriters.process.flushAll()
        val pauseSourceCalls: suspend () -> Unit = {
            if (sourceSessionsHolder.isInitialized()) sourceSessions.pauseForProfileSwitch {
                if (nativeSourcePreferencesHolder.isInitialized()) nativeSourcePreferences.pause()
            } else if (nativeSourcePreferencesHolder.isInitialized()) nativeSourcePreferences.pause()
        }
        if (sourceInstallerHolder.isInitialized()) sourceInstaller.pauseForProfileSwitch(pauseSourceCalls)
        else pauseSourceCalls()
    }
    internal suspend fun resumeSourceWorkAfterFailedProfileSwitch() = withContext(Dispatchers.Main.immediate) {
        if (nativeSourcePreferencesHolder.isInitialized()) nativeSourcePreferences.resume()
        if (sourceSessionsHolder.isInitialized()) sourceSessions.resumeAfterFailedProfileSwitch()
        if (sourceInstallerHolder.isInitialized()) sourceInstaller.resumeAfterFailedProfileSwitch()
    }
    internal val readingTranslation by lazy { NativeReadingTranslation(applicationContext) }
    internal val readingOnlineTranslation by lazy { ReadingOnlineTranslation(ReadingTranslationCredentials(applicationContext)) }
    internal val readerPreferences by lazy { com.anilili.data.reading.ReaderPreferencesStore(mediaDatabase) }
    internal val sourceRegistry by lazy { ExtensionRepositoryRegistry(mediaDatabase) }
    internal val sourceCatalog by lazy { SourceCatalogRepository(sourceSessions) }
    internal val sourceImages by lazy {
        SourceImageRepository(applicationContext, hasConservativeMemoryBudget(applicationContext), sourceSessions::requireCurrent,
            nativeContext = sourceSessions::nativeResourceContext, managedArtwork = sourceSessions::copyManagedArtwork)
    }
    private val readingScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    internal val readingDownloads by lazy { ReadingDownloadStore(mediaDatabase) }
    internal val readingChapterFiles by lazy { ReadingChapterFiles(applicationContext, sourceImages, ::requireReadingAccount) }
    internal val readingNovelExport by lazy { ReadingNovelExport(applicationContext, readingChapterFiles) { account, record ->
        requireReadingAccount(account)
        check(readingDownloads.get(account, record.id)?.withoutCleanupReceipt() == record.withoutCleanupReceipt() &&
            !(SettingsStore.hideAdultContent.value && record.isAdult == true))
    } }
    private val readingDownloadJobs by lazy { ReadingDownloadJobs(applicationContext, ::requireReadingAccount) }
    private val readingDownloadInvalidations by lazy {
        MutableStateFlow(0L).also { revision -> readingScope.launch {
            SettingsStore.awaitLoaded()
            val accounts = combine(mediaDatabase.changes, Profiles.activeId) { _, profile -> mediaDatabase.accountScope(profile ?: "default") }.distinctUntilChanged()
            combine(accounts, sourceRegistry.changes, SettingsStore.extensionConfigurationRevision, SettingsStore.extensionSourceChoices) { a, b, c, d -> listOf(a, b, c, d) }
                .drop(1).collect { revision.update { it + 1 } }
        } }
    }
    internal val readingDownloadQueue by lazy {
        val paused = combine(PlaybackStatus.isPlaying, sourceSessions.foregroundBusy) { playing, browsing -> playing || browsing }
            .stateIn(readingScope, SharingStarted.Eagerly, PlaybackStatus.isPlaying.value || sourceSessions.foregroundBusy.value)
        ReadingDownloadQueue(readingDownloads, readingDownloadJobs,
            account = { SettingsStore.awaitLoaded(); mediaDatabase.accountScope(Profiles.activeId.value ?: "default") },
            verify = ::requireReadingAccount, paused = paused, invalidations = readingDownloadInvalidations,
            execute = ::downloadReadingChapter, discard = readingChapterFiles::remove,
            recover = readingChapterFiles::recoverPublished, committed = readingChapterFiles::cleanupStaging)
    }
    internal suspend fun requireReadingAccount(account: AccountScope) {
        SettingsStore.awaitLoaded()
        check((Profiles.activeId.value ?: "default") == account.profileId)
        mediaDatabase.transaction(account.profileId) { requireAccountScope(account) }
        check((Profiles.activeId.value ?: "default") == account.profileId)
    }

    private suspend fun downloadReadingChapter(account: AccountScope, record: ReadingDownload, job: ReadingDownloadJob,
        progress: suspend (ReadingDownload) -> Unit): ReadingDownload {
        fun requireSpace(additional: Long) {
            if (com.anilili.playback.DownloadStorage.freeBytes(applicationContext) <= com.anilili.playback.DownloadStorage.HEADROOM_BYTES + additional)
                throw ReadingDownloadException(ReadingDownloadFailure.STORAGE)
        }
        val unit = job.unit(account, record)
        val chapter = if (record.ref.kind == MediaKind.NOVEL) {
            requireSpace(2L * MAX_CHAPTER_TEXT_BYTES + 65557)
            sourceCatalog.text(record.sourceOwnerKey, job.route, unit, background = true)
        } else null
        val pages = chapter?.illustrations?.mapNotNull { it.image }
            ?: sourceCatalog.pages(record.sourceOwnerKey, job.route, unit, background = true)
        try {
        if (chapter == null) check(pages.isNotEmpty())
        val illustrations = chapter?.let(::novelIllustrations).orEmpty()
        val ids = if (chapter != null) illustrations.mapNotNull { it.pageId } else sourcePageIds(pages)
        val text = chapter?.let { readingChapterFiles.saveText(account, record, it.text, it.styles, illustrations) }
        if (chapter != null) sourceSessions.requireCurrent(requireNotNull(chapter.authority))
        if (text != null) progress(record.copy(bytes = text.bytes))
        val saved = arrayOfNulls<ReadingChapterPage>(pages.size)
        val next = java.util.concurrent.atomic.AtomicInteger()
        val connections = if (hasConservativeMemoryBudget(applicationContext)) 2 else 4
        val progressLock = Mutex(); var completed = 0; var bytes = text?.bytes ?: 0L
        coroutineScope {
            List(minOf(connections, pages.size)) { launch(Dispatchers.IO) {
                while (true) {
                    val index = next.getAndIncrement(); if (index >= pages.size) break
                    requireReadingAccount(account)
                    var page = try { readingChapterFiles.stagedPage(account, record, index, ids[index]) }
                        catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
                    if (page == null) {
                        requireSpace(connections * 2L * com.anilili.data.extensions.MAX_SOURCE_IMAGE_BYTES)
                        repeat(3) { attempt -> if (page == null) {
                            try { sourceImages.load(pages[index]).use { page = readingChapterFiles.savePage(account, record, index, ids[index], it) } }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { if (attempt == 2) throw failure; delay(400L * (attempt + 1)) }
                        } }
                    }
                    saved[index] = requireNotNull(page)
                    progressLock.withLock {
                        completed++; bytes += requireNotNull(page).bytes
                        progress(record.copy(pageCount = if (chapter == null) pages.size else 0,
                            pagesDone = if (chapter == null) completed else 0, bytes = bytes))
                    }
                }
            } }.joinAll()
        }
        val ready = saved.map { requireNotNull(it) }
        requireSpace(ready.sumOf { it.bytes } + (text?.bytes ?: 0L) + 1024L * (pages.size + if (text == null) 0 else 1) + 65557)
        if (chapter != null) sourceSessions.requireCurrent(requireNotNull(chapter.authority))
        return readingChapterFiles.publish(account, record, ready, text)
        } finally { withContext(NonCancellable) { closeSourcePageResourcesAndJoin(pages) } }
    }
    private val sourceInstallerHolder = lazy {
        SourcePackageInstaller(sourceRegistry, hasConservativeMemoryBudget(applicationContext),
            BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
    }
    internal val sourceInstaller by sourceInstallerHolder
    private val nativeSourcePreferencesHolder = lazy {
        NativeSourcePreferences(applicationContext) { Profiles.activeId.value ?: "default" }
    }
    internal val nativeSourcePreferences by nativeSourcePreferencesHolder
    internal val nativePackages by lazy { sourceRegistry.nativePackages(nativeSourcePreferences) }
    private val nativeExtensionFiles by lazy { NativeExtensionFiles(applicationContext) }
    private val nativeRuntimeRecovery by lazy { NativeRuntimeRecovery(applicationContext) }
    private val nativePluginLoader by lazy { CloudStreamPluginLoader(nativeExtensionFiles, applicationContext, recovery = nativeRuntimeRecovery) }
    private val mihonPluginLoader by lazy { MihonPluginLoader(nativeExtensionFiles, applicationContext, recovery = nativeRuntimeRecovery) }
    internal val nativePackageInstaller by lazy {
        NativePackageInstaller(sourceRegistry, nativePackages, sourceInstaller, nativeSourcePreferences,
            nativeExtensionFiles, NativePackageClient(nativeExtensionFiles), nativePluginLoader, nativeRuntimeRecovery,
            mihonPluginLoader, MihonArchiveInspector(applicationContext)) {
            Profiles.activeId.value ?: "default"
        }
    }
    private val nativeSourceRuntime by lazy { NativeSourceRuntime(nativePackages, nativeSourcePreferences, nativeExtensionFiles,
        nativePluginLoader, mihonPluginLoader, MihonArchiveInspector(applicationContext)) }
    internal val compiledSources by lazy { CompiledSourceRuntime(nativeSourcePreferences,
        { KotatsuBundledInventory.read(applicationContext) }, SettingsStore::compiledChoicesForProfile,
        { Profiles.activeId.value ?: "default" }, hasConservativeMemoryBudget(applicationContext),
        browserFactory = { NativeSourceBrowserFactory(it, browserProfiles = nativePackages.browserProfiles) }) }
    internal suspend fun openCompiledSourceBrowser(original: CompiledSourceInventory): com.anilili.data.extensions.CompiledSourceBrowserVisit {
        withContext(Dispatchers.Main.immediate) {
            check(original.profileId == (Profiles.activeId.value ?: "default"))
            if (sourceVideoPlaybackHolder.isInitialized()) sourceVideoPlayback.quiesceForSettings()
            com.anilili.data.reading.ReadingProgressWriters.process.flushAll()
        }
        val admission = sourceSessions.freezeForSettings()
        try {
            val installed = requireNotNull(compiledSources.load(original.profileId, original.source.ownerKey))
            check(installed.installation == original.installation && SettingsStore.isExtensionSourceEnabled(original.source.ownerKey))
            return compiledSources.openBrowser(installed, sourceSessions::retainCompiledBrowser, release = admission::release)
        } catch (failure: Throwable) { withContext(NonCancellable) { admission.release() }; throw failure }
    }
    internal suspend fun openCompiledSourceBrowser(request: com.anilili.data.extensions.CompiledBrowserRequest): com.anilili.data.extensions.CompiledSourceBrowserVisit {
        sourceSessions.compiledBrowserTarget(request)
        withContext(Dispatchers.Main.immediate) {
            check(request.authority.profileId == (Profiles.activeId.value ?: "default"))
            if (sourceVideoPlaybackHolder.isInitialized()) sourceVideoPlayback.quiesceForSettings()
            com.anilili.data.reading.ReadingProgressWriters.process.flushAll()
        }
        val admission = sourceSessions.freezeForSettings()
        try {
            val installed = requireNotNull(compiledSources.load(request.authority.profileId, request.authority.installation.ownerKey))
            request.requireOriginal(installed)
            check(SettingsStore.isExtensionSourceEnabled(installed.source.ownerKey))
            return compiledSources.openBrowser(installed, sourceSessions::retainCompiledBrowser, request.privateUrl, admission::release)
        } catch (failure: Throwable) { withContext(NonCancellable) { admission.release() }; throw failure }
    }
    internal suspend fun openCompiledSourceSettings(original: CompiledSourceInventory): CompiledSourceSettingsVisit {
        withContext(Dispatchers.Main.immediate) {
            check(original.profileId == (Profiles.activeId.value ?: "default"))
            if (sourceVideoPlaybackHolder.isInitialized()) sourceVideoPlayback.quiesceForSettings()
            com.anilili.data.reading.ReadingProgressWriters.process.flushAll()
        }
        val admission = sourceSessions.freezeForSettings()
        try {
            val installed = requireNotNull(compiledSources.load(original.profileId, original.source.ownerKey))
            check(installed.installation == original.installation)
            return compiledSources.openSettings(installed, transaction = { action ->
                SettingsStore.withCompiledSourceInstalled(original.source.ownerKey, original.choice.lifecycle, original.profileId, action)
            }, release = { admission.release() })
        } catch (failure: Throwable) { withContext(NonCancellable) { admission.release() }; throw failure }
    }
    internal val nativeSettingsBroker by lazy {
        NativeSettingsBroker(applicationContext, nativePackages, nativeSourcePreferences, nativeExtensionFiles,
            sourceRegistry.changes, sourceProgressScope, quiesce = { installed ->
                withContext(Dispatchers.Main.immediate) {
                    check(installed.profileId == (Profiles.activeId.value ?: "default")) { "Source settings profile changed" }
                    if (sourceVideoPlaybackHolder.isInitialized()) sourceVideoPlayback.quiesceForSettings()
                    com.anilili.data.reading.ReadingProgressWriters.process.flushAll()
                }
                sourceSessions.freezeForSettings()
            })
    }
    private val sourceSessionsHolder = lazy {
        SourceSessionController(sourceRegistry, hasConservativeMemoryBudget(applicationContext),
            BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            profileId = { Profiles.activeId.value ?: "default" },
            isEnabled = SettingsStore::isExtensionSourceEnabled,
            settings = { SettingsStore.extensionSourceConfiguration(it.baseUrl, it.identity) },
            preferenceChanges = merge(SettingsStore.extensionSourceChoices.map { Unit }, SettingsStore.extensionConfigurationRevision.map { Unit },
                SettingsStore.compiledSourceChoices.map { Unit }),
            playing = PlaybackStatus.isPlaying,
            bootstrap = { withContext(Dispatchers.IO) {
                applicationContext.assets.open("extensions/predecessor-bootstrap.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } },
            nativeRuntime = nativeSourceRuntime,
            compiledRuntime = compiledSources,
        )
    }
    internal val sourceSessions by sourceSessionsHolder
    lateinit var repository: MiruroRepository
        private set

    /**
     * Whether [init] has run. Unit tests build the app's value types directly and never construct
     * the graph, so anything reachable from one of those — a `DetailData` getter, say — has to ask
     * before it reads, or it throws `UninitializedPropertyAccessException` in a test that is not
     * otherwise about the graph at all.
     */
    val isReady: Boolean get() = ::repository.isInitialized
    lateinit var httpClient: OkHttpClient
        private set
    lateinit var openSubtitles: OpenSubtitlesClient
        private set

    /** Direct AniList access for the few callers outside the repository (profile avatars). */
    lateinit var aniList: AniListClient
        private set

    /** The metadata cache and the metadata tree's client, for Settings → Re-download metadata. */
    lateinit var metadataCache: AppCache
        private set
    lateinit var konoha: KonohaClient
        private set

    /**
     * TV boxes are memory/CPU-starved; non-UI layers use this to throttle background work. It also
     * picks which APK the updater downloads, which is the one place a wrong answer is durable —
     * a box misread as a phone updates itself to the phone build and stays there.
     *
     * Seeded in [init] from the device's own signals, before settings have been read off disk, and
     * refreshed by `SettingsStore` once they have. That ordering is why this is a var: `init` runs
     * on the startup path and cannot wait for a disk read, but the viewer's layout override and the
     * remembered leanback-launcher observation both live in that read.
     */
    var isTv: Boolean = false
        private set

    /** See [isTv]: called once the persisted television signals are available. */
    fun refreshIsTv(value: Boolean) {
        isTv = value
    }

    /** Hardware pressure hints used to keep background work and playback conservative. */
    var isLowRamDevice: Boolean = false
        private set
    var memoryClassMb: Int = 0
        private set

    @Synchronized fun init(context: Context) {
        if (::repository.isInitialized) return
        applicationContext = context.applicationContext

        isTv = isTelevision(context)
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        isLowRamDevice = activityManager?.isLowRamDevice == true
        memoryClassMb = activityManager?.memoryClass ?: 0

        // Kilobytes of integers, and every card asks it during the first grid pass, so it is read
        // here rather than deferred behind a coroutine that would land after first paint.
        DubIndex.load(context)

        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            explicitNulls = false
        }

        // Before the client that reads it: the resolver stays the system one until settings load,
        // but the cache directory has to be known by the time the first lookup happens.
        AppDns.attach(context)

        if (!::httpClient.isInitialized) httpClient = OkHttpClient.Builder()
            .addInterceptor(com.anilili.data.remote.MegaPlayCdnHealthInterceptor())
            .withLegacyTrustAnchors()
            .dns(AppDns)
            .addInterceptor(AppDns.InterceptionRetry)
            .eventListenerFactory(DiagnosticsHttpEventListener.Factory)
            .cache(Cache(File(context.applicationContext.cacheDir, "http"), 50L * 1024 * 1024))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        if (!::openSubtitles.isInitialized) openSubtitles = OpenSubtitlesClient(
            client = httpClient,
            json = json,
            apiKey = BuildConfig.OPEN_SUBTITLES_API_KEY,
            userAgent = "Anilife v${BuildConfig.VERSION_NAME}",
        )

        val listClient = if (::aniList.isInitialized) aniList else AniListClient(httpClient, json).also { aniList = it }
        val cache = if (::metadataCache.isInitialized) metadataCache else AppCache(context, json).also { metadataCache = it }
        // Hoisted out of the constructor call below because AnivexaClient needs it too: XFDM is
        // searched by Chinese name, and Konoha's per-title record is where those names live.
        val konohaClient = if (::konoha.isInitialized) konoha else KonohaClient(context, httpClient, json, cache).also { konoha = it }
        DubIndex.refresh(context, konohaClient)
        com.anilili.data.recs.Recommendations.attach(context, httpClient, konohaClient)
        repository = MiruroRepository(
            // TMDB credentials belong to the server-side Media Index job and must never ship in
            // a recoverable APK. The static index remains available; live TMDB fallback is off.
            tmdb = TmdbClient(httpClient, json, cache, readToken = ""),
            aniList = listClient,
            pipe = PipeClient(json, MiruroEmbedResolver(httpClient, json)),
            anivexa = AnivexaClient(context, httpClient, json, listClient, cache, konohaClient),
            jikan = JikanClient(httpClient, json),
            aniSkip = AniSkipClient(httpClient, json),
            mal = MalClient(httpClient, json),
            konoha = konohaClient,
            cache = cache,
            localCatalog = LocalCatalog(context, json),
            aniZip = AniZipClient(httpClient, json, cache),
        )
    }
}
