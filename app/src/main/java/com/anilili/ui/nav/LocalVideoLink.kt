package com.anilili.ui.nav

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.anilili.MainActivity
import java.io.File
import java.net.URI

private val localVideoExtensions = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "flv", "3gp", "wmv", "mpg", "mpeg", "ogv")

/** File-manager input never acquires a catalogue identity or opens a network playlist. */
internal fun localVideoUri(context: Context, text: String?, mimeType: String?): String? {
    if (text.isNullOrBlank() || text.length > 16_384 || text.any { it.code < 32 }) return null
    val parsed = runCatching { URI(text) }.getOrNull() ?: return null
    if (parsed.isOpaque || parsed.userInfo != null || parsed.fragment != null) return null
    val uri = Uri.parse(text)
    val extension = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
    if (extension in setOf("m3u8", "m3u", "mpd")) return null
    when (parsed.scheme?.lowercase()) {
        "content" -> {
            val authority = uri.authority ?: return null
            if (authority.isBlank() || uri.path.isNullOrBlank()) return null
            if (authority == context.packageName || authority.startsWith("${context.packageName}.")) return null
            if (mimeType?.startsWith("video/", ignoreCase = true) != true &&
                !(mimeType in setOf(null, "application/octet-stream") && extension in localVideoExtensions)
            ) return null
        }
        "file" -> {
            if (!parsed.authority.isNullOrEmpty() || parsed.query != null || extension !in localVideoExtensions) return null
            val file = runCatching { File(parsed).canonicalFile }.getOrNull() ?: return null
            val path = file.path.replace('\\', '/')
            val sharedRoot = runCatching { Environment.getExternalStorageDirectory().canonicalPath.replace('\\', '/') }
                .getOrNull()?.takeIf { it.length > 1 }
            if (!(sharedRoot?.let { path.startsWith("$it/") } == true ||
                    path.startsWith("/storage/") || path.startsWith("/mnt/media_rw/")) ||
                path.contains("/Android/data/") || path.contains("/Android/obb/")
            ) return null
        }
        else -> return null
    }
    return text
}

internal fun localVideoUri(context: Context, intent: Intent?): String? =
    if (intent?.action == Intent.ACTION_VIEW) localVideoUri(context, intent.dataString, intent.type) else null

/** Only this URI's temporary read grant crosses the link trampoline. */
internal fun localVideoForwardIntent(context: Context, source: Intent, uri: String): Intent =
    Intent(context, MainActivity::class.java).apply {
        action = Intent.ACTION_VIEW
        setDataAndType(Uri.parse(uri), source.type)
        clipData = ClipData.newRawUri("Video", data)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or (source.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

internal fun localVideoTitle(uri: String): String = Uri.parse(uri).lastPathSegment
    ?.substringAfterLast('/')?.filter { it.code >= 32 }?.take(256)?.takeIf(String::isNotBlank) ?: "Video"

internal fun intentDataForDiagnostics(intent: Intent): String =
    if (intent.data?.scheme?.lowercase() in setOf("file", "content")) "local media" else intent.dataString ?: "none"

internal fun routeForDiagnostics(route: String?): String =
    if (route?.startsWith("local-video/") == true) "local-video" else route ?: "none"
