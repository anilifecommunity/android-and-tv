package com.anilili.data.extensions

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private const val MAX_PLUGIN_MANIFEST_BYTES = 32 * 1024
private const val MAX_PLUGIN_ENTRIES = 10_000
private const val MAX_PLUGIN_DIRECTORY_BYTES = 2 * 1024 * 1024
private const val MAX_PLUGIN_UNPACKED_BYTES = 128L * 1024 * 1024
private val PLUGIN_CLASS = Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+")

internal class CloudStreamArchive private constructor(
    val artifact: NativeExtensionArtifact,
    val pluginClassName: String,
    val pluginVersion: Int?,
    val requiresResources: Boolean,
) {
    override fun toString(): String = "CloudStreamArchive"

    companion object {
        /** Inspection never instantiates code and never grants permission to execute it. */
        suspend fun inspect(files: NativeExtensionFiles, artifact: NativeExtensionArtifact,
            expectedClass: String, expectedVersion: Int?): CloudStreamArchive = withContext(Dispatchers.IO) {
            require(expectedClass.length <= 512 && PLUGIN_CLASS.matches(expectedClass) && (expectedVersion == null || expectedVersion >= -1))
            val operation = currentCoroutineContext()
            files.pin(artifact).use { code ->
                read(code.file, artifact, operation).also {
                    require(it.pluginClassName == expectedClass && it.pluginVersion == expectedVersion) { "Native manifest differs from the reviewed package" }
                }
            }
        }

        /** Parse unreviewed staged metadata for the approval screen, without publishing code. */
        suspend fun inspectStaged(files: NativeExtensionFiles, staged: NativeExtensionFiles.Staged): CloudStreamArchive =
            withContext(Dispatchers.IO) {
                val operation = currentCoroutineContext()
                files.withVerifiedStaging(staged) { file -> read(file, staged.artifact, operation) }
            }

        private fun read(file: File, artifact: NativeExtensionArtifact, operation: CoroutineContext): CloudStreamArchive {
            val entries = boundedDirectory(file)
            return ZipFile(file).use { archive ->
                val names = hashSetOf<String>()
                var manifest: ByteArray? = null
                var count = 0
                var unpacked = 0L
                val rows = archive.entries()
                while (rows.hasMoreElements()) {
                    operation.ensureActive()
                    val row = rows.nextElement()
                    require(++count <= entries) { "Native archive entry limit" }
                    require(row.size in 0..MAX_NATIVE_EXTENSION_BYTES && row.compressedSize in 0..artifact.bytes) { "Native archive entry byte limit" }
                    unpacked += row.size
                    require(unpacked <= MAX_PLUGIN_UNPACKED_BYTES) { "Native archive expanded byte limit" }
                    val name = row.name
                    require(name.length in 1..2048 && name.none { it < ' ' || it == '\u007f' || it == '\\' }
                        && !name.startsWith('/') && ':' !in name && name.split('/').none { it == ".." || it == "." }
                        && names.add(name)) { "Invalid or duplicate native archive entry" }
                    if (name == "manifest.json") {
                        require(!row.isDirectory && row.size in 1..MAX_PLUGIN_MANIFEST_BYTES.toLong()) { "Native manifest byte limit" }
                        manifest = archive.getInputStream(row).use { input ->
                            // Bound independently of the ZIP's uncompressed-size declaration.
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            while (true) {
                                operation.ensureActive()
                                val n = input.read(buffer, 0, minOf(buffer.size, MAX_PLUGIN_MANIFEST_BYTES - output.size() + 1))
                                if (n == -1) break
                                require(n > 0 && n <= MAX_PLUGIN_MANIFEST_BYTES - output.size()) { "Native manifest byte limit" }
                                output.write(buffer, 0, n)
                            }
                            output.toByteArray().also { require(it.size.toLong() == row.size) { "Damaged native manifest" } }
                        }
                    }
                }
                require(count == entries) { "Damaged native archive directory" }
                val value = extensionJson(requireNotNull(manifest) { "Native manifest is missing" }, MAX_PLUGIN_MANIFEST_BYTES)
                val className = value.getValue("pluginClassName").extensionString(512, PLUGIN_CLASS)
                // Native archives may omit a version or declare the legacy -1 sentinel. Their
                // reviewed code hash/lifecycle remains authoritative; never invent version1.
                val version = (value["version"] as? JsonPrimitive)?.takeIf {
                    Regex("-?(?:0|[1-9][0-9]*)").matches(it.content)
                }?.longOrNull?.takeIf { it in -1..Int.MAX_VALUE.toLong() }?.toInt()
                val resources = value.sourceBoolean("requiresResources") ?: false
                operation.ensureActive()
                CloudStreamArchive(artifact, className, version, resources)
            }
        }

        /** Bound ZIP metadata before ZipFile allocates its central-directory index. No extraction. */
        private fun boundedDirectory(file: File): Int = RandomAccessFile(file, "r").use { input ->
            require(input.length() >= 22) { "Invalid native archive" }
            val tail = ByteArray(minOf(input.length(), 65_557L).toInt())
            val start = input.length() - tail.size
            input.seek(start); input.readFully(tail)
            fun short(at: Int): Int = (tail[at].toInt() and 255) or ((tail[at + 1].toInt() and 255) shl 8)
            fun uint(at: Int): Long = short(at).toLong() or (short(at + 2).toLong() shl 16)
            val end = (tail.size - 22 downTo 0).firstOrNull { at ->
                uint(at) == 0x06054b50L && at + 22 + short(at + 20) == tail.size
            } ?: error("Native archive directory is missing")
            val entries = short(end + 10)
            val size = uint(end + 12)
            val offset = uint(end + 16)
            require(short(end + 4) == 0 && short(end + 6) == 0 && short(end + 8) == entries
                && entries in 1..MAX_PLUGIN_ENTRIES && size in 1..MAX_PLUGIN_DIRECTORY_BYTES.toLong()
                && offset + size == start + end) { "Unsupported or oversized native archive directory" }
            entries
        }
    }
}
