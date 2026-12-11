package com.anilili.data.extensions

import android.app.Application
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceImageRepositoryTest {
    private lateinit var server: MockWebServer
    private val leases = mutableListOf<SourceImageFile>()
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val directory get() = File(context.cacheDir, "source-page-staging")
    private val authority = SourceResourceAuthority(InstalledExtensionSource("a".repeat(64), "https://source.example/",
        "quickjs:fixture", "Fixture", "1", 1, "b".repeat(64), 1, true, null), "profile", "c".repeat(64), "d".repeat(64))
    private val image get() = SourcePageImage("https://images.example/page", Headers.headersOf("Authorization", "private-page-test"), authority)
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")

    @Before fun start() {
        // Legacy graphics otherwise invents a bitmap for malformed bytes, unlike Android.
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        server = MockWebServer().apply { start() }
    }
    @After fun stop() { leases.forEach { it.close() }; server.shutdown() }
    private fun repository(conservative: Boolean = true, verify: suspend (SourceResourceAuthority) -> Unit = {}) = SourceImageRepository(context, conservative, verify) {
        SourceHttpBroker(OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            val target = server.url("/page").newBuilder().host("127.0.0.1").build()
            chain.proceed(original.newBuilder().url(target).build()).newBuilder().request(original).build()
        }.build())
    }
    private fun enqueueImage() { server.enqueue(MockResponse().setBody(Buffer().write(png))) }
    private suspend fun SourceImageRepository.loadTracked() = load(image).also { leases.add(it) }

    @Test fun privateImageLeaseKeepsBytesUntilClosed() = runBlocking {
        var checked = 0
        val repository = repository { assertSame(authority, it); checked++ }
        enqueueImage()
        val result = repository.loadTracked()
        assertEquals(1, result.width); assertEquals(1, result.height)
        assertArrayEquals(png, result.file.readBytes())
        assertEquals(directory.canonicalFile, result.file.canonicalFile.parentFile)
        assertEquals("private-page-test", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        assertTrue(checked >= 2)
        assertEquals("SourceImageFile", result.toString())
        result.close(); result.close()
        assertFalse(result.file.exists())
    }

    @Test fun nativeBytesUseTheSameValidatedPrivateLeaseWithoutMakingNetworkRequests() = runBlocking {
        val repository = repository()
        var checks = 0
        val result = repository.stage(validate = { checks++ }) { it.write(png) }.also(leases::add)
        assertEquals(3, checks); assertEquals(0, server.requestCount)
        assertArrayEquals(png, result.file.readBytes())
        assertEquals(directory.canonicalFile, result.file.canonicalFile.parentFile)
        result.close(); assertFalse(result.file.exists())
    }

    @Test fun nativeInvalidOversizedRetiredAndCanceledCopiesReturnTheirFilesAndPermits() = runBlocking<Unit> {
        val repository = repository()
        for (bytes in listOf("not an image".toByteArray(), ByteArray(MAX_SOURCE_IMAGE_BYTES + 1))) {
            try { repository.stage(validate = {}) { it.write(bytes) }; fail("Invalid native bytes accepted") }
            catch (failure: IOException) { assertEquals("Source image could not be loaded", failure.message) }
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        }
        var checks = 0
        try { repository.stage(validate = { check(++checks < 3) }) { it.write(png) }; fail("Retired native image accepted") }
        catch (_: IOException) { }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        val started = CompletableDeferred<Unit>()
        val task = async(Dispatchers.Default) {
            repository.stage(validate = {}) { it.write(png); started.complete(Unit); awaitCancellation() }
        }
        withTimeout(3000) { started.await(); task.cancelAndJoin() }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(withTimeout(3000) { repository.stage(validate = {}) { it.write(png) } }.also(leases::add).file.isFile)
        assertEquals(0, server.requestCount)
    }

    @Test fun streamedAggregateLimitRejectsAFourthLargeLeaseAndRecoversAfterRelease() = runBlocking<Unit> {
        val repository = repository(conservative = false)
        val padded = ByteArray(MAX_SOURCE_IMAGE_BYTES).also { png.copyInto(it) }
        repeat(3) {
            server.enqueue(MockResponse().setBody(Buffer().write(padded)))
            repository.loadTracked()
        }
        assertEquals(MAX_SOURCE_STAGING_BYTES, directory.listFiles().orEmpty().sumOf { it.length() })
        server.enqueue(MockResponse().setBody(Buffer().write(padded)))
        try { repository.load(image); fail("Aggregate staging limit exceeded") }
        catch (failure: IOException) { assertEquals("Source image could not be loaded", failure.message) }
        assertEquals(3, directory.listFiles().orEmpty().size)
        assertEquals(MAX_SOURCE_STAGING_BYTES, directory.listFiles().orEmpty().sumOf { it.length() })
        leases.first().close()
        server.enqueue(MockResponse().setBody(Buffer().write(padded)))
        assertTrue(withTimeout(5000) { repository.loadTracked() }.file.isFile)
        assertEquals(MAX_SOURCE_STAGING_BYTES, directory.listFiles().orEmpty().sumOf { it.length() })
    }

    @Test fun allocationFailureReturnsEveryPermitAndDeletesPartialStaging() = runBlocking<Unit> {
        val repository = SourceImageRepository(context, true, verify = {}) { throw OutOfMemoryError("private fixture") }
        repeat(4) {
            try { withTimeout(5000) { repository.load(image) }; fail("Allocation failure accepted") }
            catch (error: IOException) { assertEquals("Source image could not be loaded", error.message) }
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun missingStaleAndInvalidImagesLeaveNoFiles() = runBlocking<Unit> {
        val repository = repository()
        try { repository.load(SourcePageImage(image.url, image.headers)); fail("Unbound resource") }
        catch (_: IOException) { }
        assertEquals(0, server.requestCount)
        var current = true
        val stale = repository { check(current); current = false }
        try { stale.load(image); fail("Changed authority") } catch (_: IOException) { }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody("not an image"))
        try { repository.load(image); fail("Invalid image published") }
        catch (failure: IOException) { assertEquals("Source image could not be loaded", failure.message) }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        enqueueImage()
        assertTrue(repository.loadTracked().file.isFile)
    }

    @Test fun staleAfterTransferCannotPublishAFile() = runBlocking<Unit> {
        var checks = 0
        val repository = repository { check(++checks < 3) }
        enqueueImage()
        try { repository.load(image); fail("Stale image published") } catch (_: IOException) { }
        assertEquals(1, server.requestCount)
        assertEquals(3, checks)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun nativeRegionOwnerClosesItsPageLease() = runBlocking {
        enqueueImage()
        val image = repository().loadTracked()
        val decoder = com.anilili.data.reading.SourceTileDecoder.open(image)
        try {
            val tile = requireNotNull(decoder.decode(0, 0, 512, 512, 1))
            try { assertEquals(1, tile.width); assertEquals(1, tile.height) } finally { tile.recycle() }
        } finally { decoder.close() }
        decoder.close()
        assertFalse(image.file.exists())
    }

    @Test fun boundedFilesResumeWhenAnImageLeavesTheWindow() = runBlocking {
        val repository = repository()
        repeat(3) { enqueueImage() }
        val first = repository.loadTracked()
        repository.loadTracked()
        val third = async { repository.loadTracked() }
        yield(); delay(50)
        assertFalse(third.isCompleted)
        assertEquals(2, directory.listFiles().orEmpty().size)
        first.close()
        val result = withTimeout(3000) { third.await() }
        assertTrue(result.file.isFile)
        assertEquals(2, directory.listFiles().orEmpty().size)
    }

    @Test fun cancellationRemovesPartialFilesAndReturnsThePermit() = runBlocking {
        val repository = repository()
        server.enqueue(MockResponse().setBody(Buffer().write(png)).setBodyDelay(30, TimeUnit.SECONDS))
        val task = async(Dispatchers.Default) { repository.loadTracked() }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
        withTimeout(3000) { task.cancelAndJoin() }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        enqueueImage()
        assertTrue(repository.loadTracked().file.isFile)
    }
}
