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
    private val jobs = mutableMapOf<String, Job>()
    private val _active = MutableStateFlow<Set<String>>(emptySet())
    val active = _active.asStateFlow()

    suspend fun install(baseUrl: String, identity: String, expectedEntrySha256: String): InstalledExtensionSource = coroutineScope {
        val review = registry.reviewSource(baseUrl, identity)
        require(review.source.entrySha256 == expectedEntrySha256) { "Source offer changed before installation" }
        val owner = review.ownerKey
        val job = currentCoroutineContext().job
        mutex.withLock {
            check(owner !in jobs) { "This source already has an installation in progress" }
            require(jobs.size < 8) { "Installation queue is full" }
            jobs[owner] = job
            _active.value = jobs.keys.toSet()
        }
        try {
            admission.withPermit {
                val staged = registry.stagePackage(baseUrl, identity, expectedEntrySha256, appVersionCode, androidApi, abi)
                registry.commitPackage(staged, appVersionCode, androidApi, abi)
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { jobs.remove(owner, job); _active.value = jobs.keys.toSet() }
            }
        }
    }

    suspend fun cancel(ownerKey: String) {
        val work = mutex.withLock { jobs[ownerKey] }
        work?.cancelAndJoin()
    }
}
