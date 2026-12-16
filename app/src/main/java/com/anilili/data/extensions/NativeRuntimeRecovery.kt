package com.anilili.data.extensions

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.anilili.BuildConfig
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** Public code/load receipts only. A process death must require an explicit retry, not boot loading. */
internal class NativeRuntimeRecovery(context: Context,
    private val hostBuild: String = "${BuildConfig.APPLICATION_ID}:${BuildConfig.VERSION_CODE}:${BuildConfig.GIT_SHA}",
    private val abi: String = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown") {
    private val root = File(context.noBackupFilesDir.canonicalFile, "native-runtime").absoluteFile
    private val caches = File(context.codeCacheDir.canonicalFile, "native-runtime").absoluteFile
    private val cacheReceipts = File(caches, "receipts")
    private val cacheGuard = File(caches, "control.lock")
    init { require(hostBuild.length in 1..256 && hostBuild.none { it < ' ' }); require(abi.matches(Regex("[A-Za-z0-9_-]{1,64}"))) }

    internal inner class Load internal constructor(private val id: String, private val receipt: JsonObject,
        val optimizedDirectory: File) : Closeable {
        override fun close(): Unit = withStorage {
            if (active[id] !== this) return@withStorage
            try {
                require(read(id) == receipt) { "Native load receipt changed; recovery retained" }
                AtomicFile(marker(id)).delete()
            } finally { active.remove(id) }
        }
        override fun toString() = "NativeRuntimeLoad"
    }

    /** Called immediately before class loading, only after exact-code consent and authority checks. */
    fun begin(packageKey: String, artifact: NativeExtensionArtifact): Load = withStorage {
        directories()
        val id = identity(packageKey, artifact)
        check(id !in active && read(id) == null) { "Interrupted native load requires explicit cache recovery" }
        val entries = requireNotNull(root.listFiles())
        require(entries.size < 256 && entries.all { owned(root, it) && it.isFile && it.length() <= 4096 }) { "Native recovery receipt limit" }
        val receipt = payload(packageKey, artifact, UUID.randomUUID().toString())
        val bytes = extensionCanonical(receipt); require(bytes.size <= 4096)
        val atomic = AtomicFile(marker(id)); val output = atomic.startWrite()
        try { output.write(bytes); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        val optimized = File(caches, id)
        check(owned(caches, optimized) && (optimized.isDirectory || optimized.mkdirs())) { "Native optimized cache unavailable" }
        val cacheReceipt = File(cacheReceipts, "$id.json")
        val expected = payload(packageKey, artifact, "identity")
        val previous = readFile(cacheReceipt)
        require(previous == null || previous == expected) { "Native cache ownership changed" }
        require(requireNotNull(cacheReceipts.listFiles()).size < 256 || previous != null) { "Native optimized cache receipt limit" }
        cacheTree(optimized)
        if (previous == null) {
            // Existing caches from before ownership receipts are claimed only by their exact identity.
            val record = AtomicFile(cacheReceipt); val stream = record.startWrite()
            try { stream.write(extensionCanonical(expected)); record.finishWrite(stream) }
            catch (failure: Throwable) { record.failWrite(stream); throw failure }
        }
        Load(id, receipt, optimized).also { active[id] = it }
    }

    /** Registry-owned cleanup of derived caches; immutable installed/rollback bytes are elsewhere.
     * Validate every path/receipt before deletion and retain live or interrupted load evidence.
     */
    fun collect(retained: Collection<NativePackageCode>, operation: CoroutineContext = EmptyCoroutineContext,
        runtime: Collection<NativeRuntimeLease> = emptyList()): Int = withStorage {
        operation.ensureActive()
        directories()
        require(retained.size <= 1024)
        val keep = retained.mapTo(mutableSetOf()) { identity(it.packageKey, it.artifact) }
        val markers = requireNotNull(root.listFiles()).also { require(it.size <= 256) }
        val protectedIds = active.keys.toMutableSet()
        require(runtime.size <= 32)
        runtime.forEach { protectedIds += identity(it.packageKey, it.artifact, it.host, it.abi) }
        markers.forEach { file ->
            operation.ensureActive()
            require(owned(root, file) && file.name.matches(Regex("[a-f0-9]{64}\\.json"))) { "Unknown recovery receipt preserved" }
            val id = file.name.removeSuffix(".json")
            val value = requireNotNull(read(id))
            validateIdentity(id, value, interrupted = true)
            protectedIds += id
        }
        val records = requireNotNull(cacheReceipts.listFiles()).also { require(it.size <= 256) }
        val indexed = records.associate { file ->
            operation.ensureActive()
            require(owned(cacheReceipts, file) && file.name.matches(Regex("[a-f0-9]{64}\\.json"))) { "Unknown cache receipt preserved" }
            val id = file.name.removeSuffix(".json")
            validateIdentity(id, requireNotNull(readFile(file)), interrupted = false)
            id to file
        }
        val directories = requireNotNull(caches.listFiles()).filter { it != cacheReceipts && it != cacheGuard }.also { require(it.size <= 256) }
        data class Cache(val directory: File, val files: List<File>, val bytes: Long, val modified: Long)
        var count = 0
        var total = 0L
        val candidates = directories.map { directory ->
            require(owned(caches, directory) && directory.isDirectory && directory.name in indexed) { "Unknown optimized cache preserved" }
            val tree = cacheTree(directory, operation)
            count += tree.size; require(count <= 8192) { "Native optimized cache entry limit" }
            val bytes = tree.filter { it.isFile }.sumOf { it.length() }
            total += bytes; require(total <= 256L * 1024 * 1024) { "Native optimized cache scan limit" }
            Cache(directory, tree, bytes, indexed.getValue(directory.name).lastModified())
        }
        val obsolete = candidates.filter { it.directory.name !in keep && it.directory.name !in protectedIds }
        var remaining = total - obsolete.sumOf { it.bytes }
        var remainingCount = candidates.size - obsolete.size
        val victims = obsolete.toMutableList()
        // Derived caches can be regenerated. Prefer current/rollback entries, then oldest caches.
        candidates.filter { it.directory.name in keep && it.directory.name !in protectedIds }.sortedBy { it.modified }.forEach {
            if (remaining > 128L * 1024 * 1024 || remainingCount > 128) { victims += it; remaining -= it.bytes; remainingCount-- }
        }
        victims.forEach { cache ->
            cache.files.asReversed().forEach {
                operation.ensureActive()
                check(it.canonicalFile == it.absoluteFile && it.delete()) { "Native optimized cache cleanup failed" }
            }
            AtomicFile(indexed.getValue(cache.directory.name)).delete()
        }
        val existing = directories.mapTo(mutableSetOf()) { it.name }
        indexed.filterKeys { it !in existing && it !in protectedIds }.values.forEach { AtomicFile(it).delete() }
        victims.size
    }

    private fun validateIdentity(id: String, value: JsonObject, interrupted: Boolean) {
        val key = value.getValue("package").extensionString(64)
        NativeExtensionArtifact(value.getValue("bytes").extensionInteger(1, MAX_NATIVE_EXTENSION_BYTES), value.getValue("artifact").extensionString(64))
        require(EXTENSION_HASH.matches(key))
        require(value.getValue("host").extensionString(256).let { it.isNotEmpty() && it.none { char -> char < ' ' } })
        require(value.getValue("abi").extensionString(64).matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val nonce = value.getValue("nonce").extensionString(36)
        require(if (interrupted) runCatching { UUID.fromString(nonce).toString() == nonce }.getOrDefault(false) else nonce == "identity")
        val identity = JsonObject(value + ("nonce" to JsonPrimitive("identity")))
        require(extensionSha256(extensionCanonical(identity)) == id)
        // Do not substitute this process's host/ABI when validating an older cache receipt.
    }

    private fun cacheTree(cache: File, operation: CoroutineContext = EmptyCoroutineContext): List<File> {
        val files = mutableListOf<File>(); var bytes = 0L
        fun visit(file: File, parent: File, depth: Int) {
            operation.ensureActive()
            require(depth <= 8 && owned(parent, file) && files.size < 1024) { "Unknown optimized cache preserved" }
            files += file
            if (file.isDirectory) requireNotNull(file.listFiles()).forEach { visit(it, file, depth + 1) }
            else { require(file.isFile); bytes += file.length(); require(bytes <= 128L * 1024 * 1024) { "Optimized cache recovery limit" } }
        }
        if (cache.exists()) visit(cache, caches, 0)
        return files
    }

    /** User-initiated retry clears only this package/artifact/host/ABI's cache, never source bytes. */
    fun recover(packageKey: String, artifact: NativeExtensionArtifact): Boolean = withStorage {
        directories(); val id = identity(packageKey, artifact)
        check(id !in active) { "Native load is still active" }
        val receipt = read(id) ?: return@withStorage false
        require(receipt == payload(packageKey, artifact, receipt.getValue("nonce").extensionString(36))) { "Native recovery receipt differs" }
        clearOwnedCache(id)
        true
    }

    /** Explicit scoped repair also works after a clean load left a damaged derived cache receipt. */
    fun clearCache(packageKey: String, artifact: NativeExtensionArtifact): Boolean = withStorage {
        directories(); val id = identity(packageKey, artifact)
        check(id !in active) { "Native load is still active" }
        val receipt = read(id)
        if (receipt != null) require(receipt == payload(packageKey, artifact, receipt.getValue("nonce").extensionString(36))) { "Native recovery receipt differs" }
        clearOwnedCache(id)
    }

    private fun clearOwnedCache(id: String): Boolean {
        val cacheReceipt = File(cacheReceipts, "$id.json")
        checkedFile(cacheReceipt)
        val cache = File(caches, id)
        val ownedFiles = cacheTree(cache)
        val existed = ownedFiles.isNotEmpty() || cacheReceipt.exists() || marker(id).exists()
        // Validate the whole tree before deleting anything; refuse links and foreign paths.
        ownedFiles.asReversed().forEach { check(it.canonicalFile == it.absoluteFile && it.delete()) { "Native optimized cache recovery failed" } }
        AtomicFile(cacheReceipt).delete()
        AtomicFile(marker(id)).delete()
        return existed
    }

    private fun identity(packageKey: String, artifact: NativeExtensionArtifact, host: String = hostBuild, targetAbi: String = abi): String {
        require(EXTENSION_HASH.matches(packageKey))
        return extensionSha256(extensionCanonical(payload(packageKey, artifact, "identity", host, targetAbi)))
    }
    private fun payload(packageKey: String, artifact: NativeExtensionArtifact, nonce: String, host: String = hostBuild, targetAbi: String = abi) = buildJsonObject {
        put("schema", 1); put("package", packageKey); put("artifact", artifact.sha256); put("bytes", artifact.bytes)
        put("host", host); put("abi", targetAbi); put("nonce", nonce)
    }
    private fun marker(id: String) = File(root, "$id.json").also { require(owned(root, it)) }
    private fun read(id: String): JsonObject? {
        return readFile(marker(id))
    }
    private fun readFile(file: File): JsonObject? {
        checkedFile(file)
        val atomic = AtomicFile(file)
        // AtomicFile restores an interrupted replacement from its own backup before reading.
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return null
        return atomic.openRead().use {
            val buffer = ByteArray(4097)
            var size = 0
            while (size < buffer.size) {
                val count = it.read(buffer, size, buffer.size - size)
                if (count == -1) break
                require(count > 0); size += count
            }
            require(size <= 4096)
            val bytes = buffer.copyOf(size)
            extensionJson(bytes, 4096).also { value ->
                value.fields("schema", "package", "artifact", "bytes", "host", "abi", "nonce")
                value.getValue("schema").extensionInteger(1, 1)
            }
        }
    }
    private fun checkedFile(file: File) {
        require(file.canonicalFile == file.absoluteFile)
        listOf(".bak", ".new").forEach { suffix ->
            val companion = File(file.path + suffix)
            require(companion.canonicalFile == companion.absoluteFile) { "Unknown native receipt preserved" }
        }
    }
    private fun directories() {
        for (directory in listOf(root, caches, cacheReceipts)) check(directory.canonicalFile == directory && (directory.isDirectory || directory.mkdirs())) { "Native recovery storage unavailable" }
    }
    /** No SDK, preferences or main-process RPC calls inside this interprocess file lock. */
    private fun <T> withStorage(action: () -> T): T = synchronized(lock) {
        directories(); checkedFile(cacheGuard)
        require(!cacheGuard.exists() || cacheGuard.isFile && cacheGuard.length() == 0L) { "Unknown runtime lock preserved" }
        RandomAccessFile(cacheGuard, "rw").use { file -> file.channel.use { channel -> channel.lock().use { action() } } }
    }
    private fun owned(parent: File, file: File) = file.absoluteFile.parentFile == parent && file.canonicalFile == file.absoluteFile
    private companion object {
        val lock = Any()
        // The hash includes package, exact bytes, host build and ABI. No profile/private data.
        val active = mutableMapOf<String, NativeRuntimeRecovery.Load>()
    }
}
