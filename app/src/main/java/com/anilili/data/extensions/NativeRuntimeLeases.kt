package com.anilili.data.extensions

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Public device-local file ownership only. A lease never grants code execution or profile access. */
internal class NativeRuntimeLease(val nonce: String, val packageKey: String, val artifact: NativeExtensionArtifact,
    val host: String, val abi: String, val instance: String, val createdAt: Long) {
    init {
        require(UUID.fromString(nonce).toString() == nonce && UUID.fromString(instance).toString() == instance)
        require(EXTENSION_HASH.matches(packageKey))
        require(host.length in 1..256 && host.none { it < ' ' || it == '\u007f' } && Charsets.UTF_8.newEncoder().canEncode(host))
        require(abi.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(createdAt in 1..MAX_EXTENSION_INTEGER)
    }
    val fingerprint: String get() = extensionSha256(extensionCanonical(NativeRuntimeLeaseCodec.encode(this)))
    override fun toString() = "NativeRuntimeLease"
}

/** Main-process pin plus its durable cross-process reference. Release after process death/prelaunch failure. */
internal class NativeRuntimeHandle internal constructor(val lease: NativeRuntimeLease,
    private val pin: NativeExtensionFiles.CodeLease, private val release: suspend () -> Unit) {
    private val lock = Mutex()
    private var finished = false
    suspend fun closeAndJoin() = withContext(NonCancellable) { lock.withLock {
        if (!finished) {
            try { release(); finished = true } finally { pin.close() }
        }
    } }
    override fun toString() = "NativeRuntimeHandle"
}

internal object NativeRuntimeLeaseCodec {
    fun encode(lease: NativeRuntimeLease) = buildJsonObject {
        put("schema", 1); put("nonce", lease.nonce); put("package", lease.packageKey)
        put("artifact", buildJsonObject { put("bytes", lease.artifact.bytes); put("sha256", lease.artifact.sha256) })
        put("host", lease.host); put("abi", lease.abi); put("instance", lease.instance); put("createdAt", lease.createdAt)
    }
    fun decode(value: JsonObject): NativeRuntimeLease {
        value.fields("schema", "nonce", "package", "artifact", "host", "abi", "instance", "createdAt")
        value.getValue("schema").extensionInteger(1, 1)
        val artifact = value.getValue("artifact").extensionObject().also { it.fields("bytes", "sha256") }
        return NativeRuntimeLease(value.getValue("nonce").extensionString(36), value.getValue("package").extensionString(64),
            NativeExtensionArtifact(artifact.getValue("bytes").extensionInteger(1, MAX_NATIVE_EXTENSION_BYTES), artifact.getValue("sha256").extensionString(64)),
            value.getValue("host").extensionString(256), value.getValue("abi").extensionString(64), value.getValue("instance").extensionString(36),
            value.getValue("createdAt").extensionInteger())
    }
}

/** Caller holds the existing registry transaction; no second database, private data or cloud rows. */
internal fun SQLiteDatabase.nativeRuntimeLeases(): List<NativeRuntimeLease> =
    query("extension_native_runtime_leases", null, null, null, null, null, "created_at,nonce", "33").use { rows ->
        require(rows.count <= 32) { "Native runtime lease limit" }
        buildList {
            while (rows.moveToNext()) {
                fun text(key: String) = rows.getString(rows.getColumnIndexOrThrow(key))
                fun number(key: String) = rows.getLong(rows.getColumnIndexOrThrow(key))
                val bytes = text("payload").toByteArray(Charsets.UTF_8)
                require(bytes.size in 1..8192 && extensionSha256(bytes) == text("payload_sha256")) { "Damaged runtime lease preserved" }
                val lease = NativeRuntimeLeaseCodec.decode(extensionJson(bytes, 8192))
                require(lease.nonce == text("nonce") && lease.packageKey == text("package_key")
                    && lease.artifact.sha256 == text("artifact_sha256") && lease.artifact.bytes == number("artifact_bytes")
                    && lease.host == text("host") && lease.abi == text("abi") && lease.instance == text("instance") && lease.createdAt == number("created_at"))
                add(lease)
            }
        }
    }

internal fun SQLiteDatabase.insertNativeRuntimeLease(lease: NativeRuntimeLease) {
    require(nativeRuntimeLeases().size < 32) { "Close or recover previous native settings before opening another" }
    val bytes = extensionCanonical(NativeRuntimeLeaseCodec.encode(lease)).also { require(it.size <= 8192) }
    insertOrThrow("extension_native_runtime_leases", null, ContentValues().apply {
        put("nonce", lease.nonce); put("package_key", lease.packageKey); put("artifact_sha256", lease.artifact.sha256); put("artifact_bytes", lease.artifact.bytes)
        put("host", lease.host); put("abi", lease.abi); put("instance", lease.instance); put("created_at", lease.createdAt)
        put("payload", bytes.toString(Charsets.UTF_8)); put("payload_sha256", extensionSha256(bytes))
    })
}

internal fun SQLiteDatabase.releaseNativeRuntimeLease(lease: NativeRuntimeLease): Boolean {
    val actual = nativeRuntimeLeases().singleOrNull { it.nonce == lease.nonce } ?: return false
    require(actual.fingerprint == lease.fingerprint) { "Native runtime ownership changed" }
    check(delete("extension_native_runtime_leases", "nonce=? AND payload_sha256=?", arrayOf(lease.nonce, lease.fingerprint)) == 1)
    return true
}
