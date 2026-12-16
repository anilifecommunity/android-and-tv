package com.anilili.data.extensions

import android.content.Context
import java.io.File
import java.io.IOException

/** Exact suffixed browser directories only. Caller holds settings admission until process absence. */
internal object NativeSettingsBrowserFiles {
    fun remove(context: Context, domain: String, requireInactive: () -> Unit): Int {
        val name = "webview_${nativeSettingsBrowserSuffix(domain)}"
        val targets = listOf(File(context.applicationInfo.dataDir).canonicalFile to "app_$name", context.cacheDir.canonicalFile to name)
        val ordered = mutableListOf<File>()
        var entries = 0
        fun inspect(file: File, expectedParent: File, depth: Int) {
            requireInactive()
            check(++entries <= 20_000 && depth <= 64) { "Native browser cleanup limit" }
            check(file.canonicalFile == File(expectedParent, file.name)) { "Native browser child leaves its owner" }
            if (file.isDirectory) {
                val children = file.listFiles() ?: throw IOException("Native browser files cannot be read")
                children.forEach { inspect(it, file, depth + 1) }
            } else check(file.isFile) { "Unknown native browser entry" }
            ordered += file
        }
        for ((parent, child) in targets) {
            requireInactive()
            val target = File(parent, child)
            check(target.canonicalFile == target) { "Native browser directory leaves its owner" }
            if (!target.exists()) continue
            check(target.isDirectory) { "Native browser directory is damaged" }
            inspect(target, parent, 0)
        }
        for (file in ordered) {
            requireInactive()
            check(file.canonicalFile == file) { "Native browser cleanup path changed" }
            if (!file.delete()) throw IOException("Native browser files could not be removed")
        }
        return ordered.size
    }
}
