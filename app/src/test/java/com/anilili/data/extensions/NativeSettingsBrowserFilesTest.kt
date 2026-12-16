package com.anilili.data.extensions

import android.app.Application
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeSettingsBrowserFilesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val domain = extensionSha256(java.util.UUID.randomUUID().toString().toByteArray())
    private fun data(key: String = domain) = File(context.applicationInfo.dataDir, "app_webview_${nativeSettingsBrowserSuffix(key)}")
    private fun cache(key: String = domain) = File(context.cacheDir, "webview_${nativeSettingsBrowserSuffix(key)}")
    private fun put(root: File, name: String = "Default/Cookies"): File = File(root, name).apply {
        check(parentFile!!.isDirectory || parentFile!!.mkdirs()); writeText("private fixture")
    }

    @Test fun cleanupRemovesOnlyExactOwnedDataAndCacheAndCanBeRetried() {
        put(data()); put(cache(), "Cache/entry")
        val other = put(data("b".repeat(64)))
        val application = put(File(context.applicationInfo.dataDir, "app_webview"))
        val first = NativeSettingsBrowserFiles.remove(context, domain) {}
        assertTrue(first >= 6); assertFalse(data().exists()); assertFalse(cache().exists())
        assertTrue(other.exists()); assertTrue(application.exists())
        assertEquals(0, NativeSettingsBrowserFiles.remove(context, domain) {})
    }

    @Test fun revokedInactiveOwnershipStopsBeforeDeletingFiles() {
        val cookie = put(data()); val cached = put(cache())
        var checks = 0
        assertTrue(runCatching { NativeSettingsBrowserFiles.remove(context, domain) {
            check(++checks < 3) { "Profile became active" }
        } }.isFailure)
        assertTrue(cookie.exists()); assertTrue(cached.exists())
    }

    @Test fun aSymlinkEscapeIsRejectedDuringPreflightWithoutDeletingOwnedOrForeignFiles() {
        val cookie = put(data())
        val outside = put(File(context.filesDir, "outside-browser-fixture"))
        val link = File(data(), "linked-private-data")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            assertTrue(runCatching { NativeSettingsBrowserFiles.remove(context, domain) {} }.isFailure)
            assertTrue(cookie.exists()); assertTrue(outside.exists()); assertTrue(link.exists())
        } finally { Files.delete(link.toPath()) }
    }

    @Test fun excessiveDepthPreservesTheDirectoryForExplicitRecovery() {
        var current = data()
        repeat(65) { current = File(current, "nested") }
        val deepest = put(current)
        assertTrue(runCatching { NativeSettingsBrowserFiles.remove(context, domain) {} }.isFailure)
        assertTrue(deepest.exists())
    }

    @Test fun redirectedCacheRootCannotCausePartialDataDeletion() {
        val cookie = put(data())
        val outside = put(File(context.filesDir, "outside-cache-fixture"))
        Files.createSymbolicLink(cache().toPath(), outside.parentFile!!.toPath())
        try {
            assertTrue(runCatching { NativeSettingsBrowserFiles.remove(context, domain) {} }.isFailure)
            assertTrue(cookie.exists()); assertTrue(outside.exists())
        } finally { Files.delete(cache().toPath()) }
    }
}
