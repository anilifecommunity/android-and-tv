package com.anilili.data.extensions

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Identity only: never rewrite the actual Page objects or transport arguments. */
internal fun mihonPageIdentities(sourceId: String, chapterId: String, pages: List<Page>): List<String> {
    val locators = pages.groupingBy { it.url }.eachCount()
    val images = pages.groupingBy { it.imageUrl }.eachCount()
    fun transportContext(value: String): Boolean {
        // MD@Home uses "host,refresh endpoint,fetched-at" as request state, including for
        // single-page chapters. It is not a page locator; preserve it for getImageRequest.
        val fields = value.split(',')
        return fields.size == 3 && fields[0].toHttpUrlOrNull() != null && fields[1].toHttpUrlOrNull() != null
            && fields[2].toLongOrNull() != null
    }
    return pages.mapIndexed { index, page -> extensionSha256(extensionCanonical(buildJsonArray {
        add("mihon-page-v1"); add(sourceId); add(chapterId)
        when {
            page.url.isNotBlank() && locators[page.url] == 1 && !transportContext(page.url) -> { add("page"); add(page.url) }
            !page.imageUrl.isNullOrBlank() && images[page.imageUrl] == 1 -> { add("image"); add(page.imageUrl) }
            else -> { add("position"); add(index) }
        }
    })) }
}

/** Actual Page instances remain in their approved SDK scope through reader/download disposal. */
internal class MihonImageChapter internal constructor(private val installed: NativeInstalledPackage,
    private val lease: MihonSourceSessions.Lease, override val generation: String, chapterId: String, pages: List<Page>,
    private val verifyInstallation: suspend () -> Unit) : SourceImageChapter {
    private val lock = Any()
    private var closed = false
    private var nativePages = pages.toList()
    private val jobs = mutableSetOf<Job>()
    private var authority: SourceResourceAuthority? = null
    private var verifyOwner: (suspend () -> Unit)? = null
    private var released: (() -> Unit)? = null
    init {
        require(pages.size in 1..2000 && pages.sumOf { it.url.toByteArray(Charsets.UTF_8).size.toLong() + (it.imageUrl?.toByteArray(Charsets.UTF_8)?.size ?: 0) } <= 1024 * 1024)
        require(pages.all { it.url.length <= 8192 && (it.imageUrl?.length ?: 0) <= 8192 })
    }
    private val ids = mihonPageIdentities(installed.source.sourceId, chapterId, pages)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { withContext(NonCancellable) { lease.close() } }
    }.also { it.invokeOnCompletion {
        val callback = synchronized(lock) { released.also { released = null; verifyOwner = null } }
        try { callback?.invoke() } finally { scope.cancel() }
    } }

    fun belongsTo(expected: NativeInstalledPackage) = installed.profileId == expected.profileId
        && installed.installation == expected.installation && installed.authoritySha256 == expected.authoritySha256

    override fun bind(owner: SourceResourceAuthority, verify: suspend () -> Unit, onClose: () -> Unit) = synchronized(lock) {
        check(!closed && authority == null && owner.profileId == installed.profileId && owner.installation == installed.installation
            && owner.authoritySha256 == installed.authoritySha256)
        authority = owner; verifyOwner = verify; released = onClose
    }

    override fun images(): List<SourcePageImage> = synchronized(lock) {
        check(!closed)
        val owner = requireNotNull(authority)
        ids.mapIndexed { index, id -> SourcePageImage("mihon-page:$id", Headers.Builder().build(), owner, SourceImagePage(this, index)) }
    }

    override suspend fun validate() {
        val verify = synchronized(lock) { check(!closed && lease.current); requireNotNull(verifyOwner) }
        verifyInstallation(); verify(); currentCoroutineContext().ensureActive()
        synchronized(lock) { check(!closed && lease.current) }
    }

    override suspend fun copy(index: Int, output: OutputStream) = coroutineScope {
        val job = currentCoroutineContext().job
        val page = synchronized(lock) { check(!closed); nativePages[index].also { jobs.add(job) } }
        try { withTimeout(30_000) {
            validate()
            lease.execute(::validate) { execution ->
                check(execution.id == generation) { "Comics image scope changed" }
                execution.loaded.withSource(installed.source) { api ->
                    val response = if (api is HttpSource) {
                        if (page.imageUrl == null) page.imageUrl = api.getImageUrl(page)
                        api.getImage(page)
                    } else {
                        // A plain Source exposes only an explicit image URL, never a local URI.
                        val url = requireNotNull(page.imageUrl) { "Comics source has no supported image request" }
                        execution.network.client.newCall(Request.Builder().url(url).get().build()).execute()
                    }
                    response.use {
                        check(it.isSuccessful) { "Comics image request failed" }
                        it.body.byteStream().use { input ->
                            val bytes = ByteArray(8192); var total = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(bytes); if (count < 0) break
                                total += count; require(total <= MAX_SOURCE_IMAGE_BYTES)
                                output.write(bytes, 0, count)
                            }
                            require(total > 0)
                        }
                    }
                }
            }
        } } finally { synchronized(lock) { jobs.remove(job) } }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true; nativePages = emptyList()
            verifyOwner = null
            jobs.toList()
        }
        // Stay registered with the controller until actual SDK cleanup has finished, so a
        // profile/settings barrier also joins chapters a UI has already synchronously closed.
        active.forEach { it.cancel(SourceWorkCancelled()) }; cleanup.cancel()
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        close(); synchronized(lock) { jobs.toList() }.joinAll(); cleanup.join()
    }
    override fun toString() = "OwnedComicsImageChapter"

    companion object {
        suspend fun pages(api: Source, source: NativeSourceDescription, request: MihonCatalogLocator.Chapter): List<Page> {
            val chapter = request.parent?.let { parent ->
                val updated = api.getMangaUpdate(parent.manga, listOf(request.chapter), true, true)
                require(updated.chapters.size <= 20_000)
                requireNotNull(updated.chapters.singleOrNull { MihonModelCodec.chapterIdentity(it) == request.id }) {
                    "Comics chapter identity changed"
                }
            } ?: request.chapter
            require(source.engine == "mihon")
            return api.getPageList(chapter).also { require(it.size in 1..2000) }
        }
    }
}
