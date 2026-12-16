package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** Manual and scheduled updates share one bounded owner; listing never starts installation. */
internal class SourcePackageInstaller(
    private val registry: ExtensionRepositoryRegistry,
    conservativeMemory: Boolean,
    private val appVersionCode: Long,
    private val androidApi: Int,
    private val abi: String,
) {
    private val admission = Semaphore(if (conservativeMemory) 1 else 2)
    private val mutex = Mutex()
    private data class Install(val job: Job, val background: Boolean)
    private val jobs = mutableMapOf<String, Install>()
    private val requests = mutableMapOf<Job, Boolean>()
    private var paused = false
    private var foregroundWaiting = 0
    private val _active = MutableStateFlow<Set<String>>(emptySet())
    val active = _active.asStateFlow()
    private val _foregroundBusy = MutableStateFlow(false)
    val foregroundBusy = _foregroundBusy.asStateFlow()

    suspend fun install(baseUrl: String, identity: String, expectedEntrySha256: String, background: Boolean = false,
        expectedInstallationLifecycle: Long? = null): InstalledExtensionSource = managedWork(background) { job ->
        val review = registry.reviewSource(baseUrl, identity)
        require(review.source.entrySha256 == expectedEntrySha256) { "Source offer changed before installation" }
        claim(review.ownerKey, job, background)
        admission.withPermit {
            currentCoroutineContext().ensureActive()
            val staged = registry.stagePackage(baseUrl, identity, expectedEntrySha256, appVersionCode, androidApi, abi)
            check(expectedInstallationLifecycle == null || staged.expectedInstallationLifecycle == expectedInstallationLifecycle) { "Installation changed before update" }
            registry.commitPackage(staged, appVersionCode, androidApi, abi)
        }
    }

    /** Native byte review and approved discovery re-enter this same bounded installer owner. */
    suspend fun <T> nativeWork(packageKey: String, background: Boolean = false, action: suspend () -> T): T {
        require(EXTENSION_HASH.matches(packageKey))
        return managedWork(background) { job ->
            claim(packageKey, job, background)
            admission.withPermit { currentCoroutineContext().ensureActive(); action() }
        }
    }

    private suspend fun claim(owner: String, job: Job, background: Boolean) = mutex.withLock {
        check(!paused); job.ensureActive()
        if (background && _foregroundBusy.value) throw SourceWorkCancelled()
        check(owner !in jobs) { "This source already has an installation in progress" }
        jobs[owner] = Install(job, background); signal()
    }

    private suspend fun <T> managedWork(background: Boolean, action: suspend (Job) -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        val retire = mutex.withLock {
            check(!paused) { "Source installation is paused for profile handoff" }
            require(requests.size < 8) { "Installation queue is full" }
            requests[job] = background
            if (!background) foregroundWaiting++
            signal()
            if (background) emptyList() else requests.filterValues { it }.keys.toList()
        }
        try {
            retire.forEach { it.cancel(SourceWorkCancelled()) }
            retire.joinAll()
            currentCoroutineContext().ensureActive(); action(job)
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    jobs.entries.removeAll { it.value.job === job }
                    requests.remove(job)
                    if (!background) foregroundWaiting--
                    signal()
                }
            }
        }
    }

    private fun signal() {
        _active.value = jobs.keys.toSet()
        _foregroundBusy.value = foregroundWaiting > 0 || jobs.values.any { !it.background }
    }

    suspend fun cancel(ownerKey: String) {
        val work = mutex.withLock { jobs[ownerKey]?.job }
        work?.cancelAndJoin()
    }

    suspend fun pauseForProfileSwitch(revokePrivateContexts: suspend () -> Unit = {}) = withContext(NonCancellable) {
        val work = mutex.withLock {
            paused = true
            requests.keys.toList().also { list -> list.forEach { it.cancel(SourceWorkCancelled()) }; signal() }
        }
        try { revokePrivateContexts() } finally { work.joinAll() }
    }

    suspend fun resumeAfterFailedProfileSwitch() = mutex.withLock { paused = false; signal() }
}
