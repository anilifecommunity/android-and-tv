package com.anilili.data.extensions

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativePackageClientTest {
    private lateinit var files: NativeExtensionFiles
    private lateinit var root: File
    private val url = "https://download.example/fixture.cs3"
    private val requests = CopyOnWriteArrayList<Request>()
    private val responses = ConcurrentHashMap<String, (Request) -> Response>()
    private val calls = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request(); requests += request
        requireNotNull(responses[request.url.toString()])(request)
    }.build()

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        files = NativeExtensionFiles(context); root = File(context.noBackupFilesDir, "native-extensions")
    }
    @After fun clean() {
        root.listFiles()?.forEach { assertTrue(it.delete()) }
        if (root.exists()) assertTrue(root.delete())
    }
    private fun offer(version: Int? = 7, address: String = url) = CloudStreamPluginOffer("https://repository.example/repo.json",
        "https://repository.example/plugins.json", "Fixture", true, "Fixture", address, version, "en", listOf("Anime"), null, "a".repeat(64))
    private fun response(request: Request, bytes: ByteArray = byteArrayOf(), status: Int = 200) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(status).body(bytes.toResponseBody()).build()
    private fun zip(version: Int = 7, large: Boolean = false): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            archive.putNextEntry(ZipEntry("manifest.json"))
            archive.write("""{"pluginClassName":"fixture.NotLoaded","version":$version}""".toByteArray()); archive.closeEntry()
            if (large) {
                val content = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
                archive.putNextEntry(ZipEntry("classes.dex").apply {
                    method = ZipEntry.STORED; size = content.size.toLong(); compressedSize = size
                    crc = CRC32().apply { update(content) }.value
                })
                archive.write(content); archive.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test fun streamsLargeArchiveForHashAndManifestReviewWithoutPublicationOrExecution() = runBlocking<Unit> {
        val bytes = zip(large = true); responses[url] = { response(it, bytes) }
        var checks = 0
        NativePackageClient(files, calls).cloudStream(offer()) { checks++ }.use { candidate ->
            assertEquals(NativeExtensionArtifact(bytes.size.toLong(), extensionSha256(bytes)), candidate.staged.artifact)
            assertEquals("fixture.NotLoaded", candidate.archive.pluginClassName)
            assertEquals(1, root.listFiles()!!.size); assertTrue(root.listFiles()!!.single().name.endsWith(".part"))
            assertFalse(File(root, "${candidate.staged.artifact.sha256}.native").exists())
        }
        assertTrue(checks >= 3); assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun redirectsUseFreshAnonymousRequestsAndDoNotChangeOfferIdentity() = runBlocking<Unit> {
        val destination = "https://assets.example/package.cs3?public-download=temporary"
        responses[url] = { response(it, status = 302).newBuilder().header("Location", destination).build() }
        responses[destination] = { response(it, zip()) }
        val original = offer()
        NativePackageClient(files, calls).cloudStream(original) { }.use { candidate -> assertSame(original, candidate.offer) }
        assertEquals(listOf(url, destination), requests.map { it.url.toString() })
        requests.forEach { assertNull(it.header("Authorization")); assertNull(it.header("Cookie")); assertEquals("GET", it.method) }
    }

    @Test fun privateInsecureCredentialedAndLoopingRedirectsStopBeforeCodeStaging() = runBlocking<Unit> {
        for (destination in listOf("http://assets.example/package", "https://localhost/package", "https://user:password@assets.example/package", url)) {
            requests.clear()
            responses[url] = { response(it, status = 302).newBuilder().header("Location", destination).build() }
            assertTrue(runCatching { NativePackageClient(files, calls).cloudStream(offer()) { } }.isFailure)
            assertEquals(1, requests.size); assertTrue(root.listFiles().orEmpty().isEmpty())
        }
        requests.clear()
        for (hop in 0..5) {
            val current = if (hop == 0) url else "https://download.example/hop$hop"
            responses[current] = { response(it, status = 307).newBuilder().header("Location", "/hop${hop + 1}").build() }
        }
        assertTrue(runCatching { NativePackageClient(files, calls).cloudStream(offer()) { } }.isFailure)
        assertEquals(6, requests.size)
    }

    @Test fun oversizedAndTruncatedBodiesAndMalformedArchivesRemoveStaging() = runBlocking<Unit> {
        for ((length, content) in listOf(MAX_NATIVE_EXTENSION_BYTES + 1 to byteArrayOf(1), 1000L to zip(), -1L to byteArrayOf(1, 2))) {
            var closed = false
            responses[url] = { request ->
                val source = object : ForwardingSource(Buffer().write(content)) { override fun close() { closed = true; super.close() } }.buffer()
                response(request).newBuilder().body(object : ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = length
                    override fun source() = source
                }).build()
            }
            assertTrue(runCatching { NativePackageClient(files, calls).cloudStream(offer()) { } }.isFailure)
            assertTrue(closed); assertTrue(root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun changedOfferOrVersionCannotYieldCandidateAndDoesNotRemovePriorBytes() = runBlocking<Unit> {
        val bytes = zip(); val artifact = NativeExtensionArtifact(bytes.size.toLong(), extensionSha256(bytes))
        files.stage(artifact) { bytes.inputStream() }.use { files.commit(it) }
        responses[url] = { response(it, zip(8)) }
        assertTrue(runCatching { NativePackageClient(files, calls).cloudStream(offer()) { } }.isFailure)
        responses[url] = { response(it, bytes) }
        var checks = 0
        assertTrue(runCatching { NativePackageClient(files, calls).cloudStream(offer()) { check(++checks < 3) } }.isFailure)
        assertEquals(artifact.sha256, files.verifiedFile(artifact).nameWithoutExtension)
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun cancellationCancelsActiveCallAndRemovesItsPartialFile() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CountDownLatch(1)
        var cancelled = false
        responses[url] = { request ->
            val source = object : Source {
                override fun timeout() = Timeout.NONE
                override fun close() { release.countDown() }
                override fun read(sink: Buffer, byteCount: Long): Long {
                    entered.complete(Unit); release.await(10, TimeUnit.SECONDS); throw IOException("fixture closed")
                }
            }.buffer()
            response(request).newBuilder().body(object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source() = source
            }).build()
        }
        val factory = Call.Factory { request ->
            val delegate = calls.newCall(request)
            object : Call by delegate { override fun cancel() { cancelled = true; release.countDown(); delegate.cancel() } }
        }
        val job = launch { NativePackageClient(files, factory).cloudStream(offer()) { }.close() }
        try { withTimeout(5000) { entered.await(); job.cancelAndJoin() } }
        finally { release.countDown(); job.cancelAndJoin() }
        assertTrue(cancelled); assertTrue(root.listFiles().orEmpty().isEmpty())
    }
}
