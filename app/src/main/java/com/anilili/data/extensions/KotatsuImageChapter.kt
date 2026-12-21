package com.anilili.data.extensions

import java.io.OutputStream
import kotlinx.coroutines.*
import okhttp3.Headers
import okhttp3.Request
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.ParserMangaSource

/** Original SDK page objects and parser remain private until reader/download disposal. */
internal class KotatsuImageChapter private constructor(private val installed: CompiledInstalledSource,
    private val lease: KotatsuSourceExecution.Lease, selection: Selection) : SourceImageChapter {
    private class Selection(val pages: List<MangaPage>, val artwork: SourcePageImage?, val ids: List<String>)
    private val lock = Any()
    private var closed = false
    private var originalPages = selection.pages
    private var artwork = selection.artwork
    private val jobs = mutableSetOf<Job>()
    private var authority: SourceResourceAuthority? = null
    private var verifyOwner: (suspend () -> Unit)? = null
    private var released: (() -> Unit)? = null
    override val generation = lease.generation
    private val ids = selection.ids
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { withContext(NonCancellable) { lease.closeAndJoin() } }
    }.also { it.invokeOnCompletion {
        val callback = synchronized(lock) { released.also { released = null; verifyOwner = null } }
        try { callback?.invoke() } finally { scope.cancel() }
    } }

    fun belongsTo(expected: CompiledInstalledSource) = installed.profileId == expected.profileId
        && installed.installation == expected.installation && installed.authoritySha256 == expected.authoritySha256
        && installed.configurationRevision == expected.configurationRevision

    override fun bind(owner: SourceResourceAuthority, verify: suspend () -> Unit, onClose: () -> Unit) = synchronized(lock) {
        check(!closed && authority == null && owner.profileId == installed.profileId && owner.installation == installed.installation
            && owner.authoritySha256 == installed.authoritySha256)
        authority = owner; verifyOwner = verify; released = onClose
    }

    override fun images(): List<SourcePageImage> = synchronized(lock) {
        check(!closed)
        val owner = requireNotNull(authority)
        ids.mapIndexed { index, id -> SourcePageImage(id, Headers.Builder().build(), owner, SourceImagePage(this, index)) }
    }

    override suspend fun validate() {
        val verify = synchronized(lock) { check(!closed); requireNotNull(verifyOwner) }
        lease.validate(); verify(); currentCoroutineContext().ensureActive()
        synchronized(lock) { check(!closed && lease.current) }
    }

    override suspend fun copy(index: Int, output: OutputStream) = copyOwned(index, output, interactive = false)
    internal suspend fun copyInteractive(index: Int, output: OutputStream) = copyOwned(index, output, interactive = true)
    private suspend fun copyOwned(index: Int, output: OutputStream, interactive: Boolean): Unit = coroutineScope {
        val job = currentCoroutineContext().job
        val selected = synchronized(lock) {
            check(!closed && index in ids.indices)
            (originalPages.getOrNull(index) to artwork).also { jobs.add(job) }
        }
        try { withSourceOperationTimeout(30_000) {
            validate()
            lease.execute { execution ->
                check(execution.generation == generation)
                // Late URL resolution and the actual parser interceptor are essential for expiring
                // URLs and image transforms. The existing private client retains its guards/cookies.
                val api = execution.parser
                val cover = selected.second
                val url = cover?.url ?: api.getPageUrl(requireNotNull(selected.first))
                val request = Request.Builder().url(url).headers(cover?.headers ?: api.getRequestHeaders()).get().build()
                execution.context.httpClient.newBuilder().addInterceptor(api).build().newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "Comics image request failed" }
                    response.body.byteStream().use { input ->
                        val buffer = ByteArray(8192); var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer); if (count < 0) break
                            total += count; require(total <= MAX_SOURCE_IMAGE_BYTES)
                            output.write(buffer, 0, count)
                        }
                        require(total > 0)
                    }
                }
            }
            validate()
        } } catch (failure: KotatsuBrowserRequired) {
            // Late page URL/interceptor work runs outside the original catalogue call. Only
            // this validated concrete chapter can bind the SDK request to its original owner.
            validate()
            val owner = synchronized(lock) { check(!closed); requireNotNull(authority) }
            if (!interactive || selected.second != null || failure.purpose != KotatsuBrowserPurpose.ACTION) throw failure
            throw SourceBrowserActionRequired(CompiledBrowserRequest.issue(installed, owner, failure, SourceMethod.PAGES))
        } finally { synchronized(lock) { jobs.remove(job) } }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true; originalPages = emptyList(); artwork = null; verifyOwner = null; jobs.toList()
        }
        active.forEach { it.cancel(SourceWorkCancelled()) }; cleanup.cancel()
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        close(); synchronized(lock) { jobs.toList() }.joinAll(); cleanup.join()
    }
    override fun toString() = "OwnedKotatsuImageChapter"

    companion object {
        fun pages(installed: CompiledInstalledSource, lease: KotatsuSourceExecution.Lease,
            source: ParserMangaSource, chapter: MangaChapter, pages: List<MangaPage>): KotatsuImageChapter {
            require(source.name == installed.source.metadata.originalName && chapter.source.name == source.name)
            require(pages.size in 1..2000 && pages.all { it.source.name == source.name }
                && pages.map { it.id }.distinct().size == pages.size)
            require(pages.all { it.url.length <= 8192 && (it.preview?.length ?: 0) <= 8192 }
                && pages.sumOf { it.url.toByteArray(Charsets.UTF_8).size.toLong() + (it.preview?.toByteArray(Charsets.UTF_8)?.size ?: 0) } <= 1024 * 1024)
            return KotatsuImageChapter(installed, lease, Selection(pages.toList(), null,
                pages.map { KotatsuModelCodec.pageKey(source, chapter, it) }))
        }

        /** Input has already traversed the standard image URL/header decoder, never an SDK page. */
        fun artwork(installed: CompiledInstalledSource, lease: KotatsuSourceExecution.Lease, image: SourcePageImage): KotatsuImageChapter {
            require(image.native == null)
            return KotatsuImageChapter(installed, lease, Selection(emptyList(), image, listOf("kotatsu-artwork:" +
                extensionSha256(image.url.toByteArray(Charsets.UTF_8)))))
        }
    }
}
