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
    private var foregroundWaiting = 0
    private val _active = MutableStateFlow<Set<String>>(emptySet())
    val active = _active.asStateFlow()
    private val _foregroundBusy = MutableStateFlow(false)
    val foregroundBusy = _foregroundBusy.asStateFlow()

    suspend fun install(baseUrl: String, identity: String, expectedEntrySha256: String, background: Boolean = false,
        expectedInstallationLifecycle: Long? = null): InstalledExtensionSource = coroutineScope {
        val job = currentCoroutineContext().job
        var owner: String? = null
        val retire = mutex.withLock {
            if (!background) foregroundWaiting++
            signal()
            if (background) emptyList() else jobs.values.filter { it.background }.map { it.job }
        }
        try {
            retire.forEach { it.cancel(SourceWorkCancelled()) }
            retire.joinAll()
            val review = registry.reviewSource(baseUrl, identity)
            require(review.source.entrySha256 == expectedEntrySha256) { "Source offer changed before installation" }
            owner = review.ownerKey
            mutex.withLock {
                if (background && _foregroundBusy.value) throw SourceWorkCancelled()
                check(review.ownerKey !in jobs) { "This source already has an installation in progress" }
                require(jobs.size < 8) { "Installation queue is full" }
                jobs[review.ownerKey] = Install(job, background)
                signal()
            }
            admission.withPermit {
                val staged = registry.stagePackage(baseUrl, identity, expectedEntrySha256, appVersionCode, androidApi, abi)
                check(expectedInstallationLifecycle == null || staged.expectedInstallationLifecycle == expectedInstallationLifecycle) { "Installation changed before update" }
                registry.commitPackage(staged, appVersionCode, androidApi, abi)
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    owner?.let { if (jobs[it]?.job === job) jobs.remove(it) }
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
}
