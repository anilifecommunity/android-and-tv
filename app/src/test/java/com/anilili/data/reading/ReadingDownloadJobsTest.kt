package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.storage.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingDownloadJobsTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val root get() = File(context.filesDir, "reading-download-jobs")
    private val account = AccountScope("profile", null)
    private val job = ReadingDownloadJob("reading-download", "https://source.example/chapter?token=fixture-secret", "d".repeat(64), "Group")
    private val record: ReadingDownload get() {
        val source = MediaSourceRef("quickjs", "repository", "source", "title", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
        val unit = SourceMediaUnit(account.profileId, job.configurationSha256, ref, "chapter-1", job.locator,
            "Chapter 1.5", "1.5", null, job.scanlator, null, null, null, null, null)
        return ReadingDownload(readingDownloadId("a".repeat(64), unit), ref, unit.unitId, "a".repeat(64), "Series", unit.title,
            ReadingDownloadStatus.QUEUED, "c".repeat(32), 1, sourceOrdinal = unit.ordinal)
    }
    private suspend fun unavailable(block: suspend () -> Unit) {
        try { block(); fail("Invalid job accepted") } catch (failure: IOException) {
            assertEquals("Download source information is unavailable", failure.message)
        }
    }
    @Before fun start() { root.deleteRecursively() }
    @After fun stop() { root.deleteRecursively() }

    @Test fun encryptedJobReopensWithIdentityAndNoPortableOrCleartextLocator() = runBlocking<Unit> {
        val jobs = ReadingDownloadJobs(context) { check(it == account) }
        jobs.save(account, record, job)
        val file = root.listFiles()!!.single()
        assertFalse(file.readText().contains("fixture-secret")); assertFalse(file.readText().contains("source.example"))
        assertFalse(file.name.contains("profile"))
        val reopened = ReadingDownloadJobs(context) { check(it == account) }.load(account, record)
        assertEquals(job, reopened)
        val unit = reopened.unit(account, record)
        assertEquals(record.unitId, unit.unitId); assertEquals("1.5", unit.ordinal); assertEquals(job.locator, unit.locator)
        assertEquals("ReadingDownloadJob", job.toString())
        jobs.save(account, record, job); assertEquals(job, jobs.load(account, record))
        jobs.remove(account, record); assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test fun copiedCiphertextCannotCrossAccountFolderOrSourceIdentity() = runBlocking<Unit> {
        val jobs = ReadingDownloadJobs(context) { }
        jobs.save(account, record, job)
        val original = root.listFiles()!!.single().readBytes()
        val next = record.copy(folderId = "e".repeat(32))
        jobs.save(account, next, job)
        root.listFiles()!!.single { !it.readBytes().contentEquals(original) }.writeBytes(original)
        unavailable { jobs.load(account, next) }
        val another = AccountScope("profile", CloudBinding("other-account", "remote"))
        unavailable { jobs.load(another, record) }
        unavailable { jobs.save(account, record.copy(sourceOwnerKey = "f".repeat(64)), job) }
        assertEquals(job, jobs.load(account, record))
    }

    @Test fun damagedOversizedAndRetiredJobsFailWithoutLeakingSecrets() = runBlocking<Unit> {
        var active = true
        val jobs = ReadingDownloadJobs(context) { check(active) }
        jobs.save(account, record, job)
        val file = root.listFiles()!!.single()
        val original = file.readBytes()
        for (bytes in listOf(byteArrayOf(1, 2, 3), ByteArray(65537))) {
            file.writeBytes(bytes); unavailable { jobs.load(account, record) }
        }
        file.writeBytes(original); active = false
        unavailable { jobs.load(account, record) }; unavailable { jobs.remove(account, record) }
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun cancellationBeforeCommitLeavesAnExistingJobIntact() = runBlocking<Unit> {
        ReadingDownloadJobs(context) { }.save(account, record, job)
        val original = root.listFiles()!!.single().readBytes()
        var checks = 0; val started = CompletableDeferred<Unit>()
        val jobs = ReadingDownloadJobs(context) { if (++checks == 2) { started.complete(Unit); awaitCancellation() } }
        val write = async(Dispatchers.Default) { jobs.save(account, record, job) }
        withTimeout(3000) { started.await(); write.cancelAndJoin() }
        assertEquals(1, root.listFiles()!!.size)
        assertArrayEquals(original, root.listFiles()!!.single().readBytes())
    }
}
