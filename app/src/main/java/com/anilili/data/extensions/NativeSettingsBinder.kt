package com.anilili.data.extensions

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject

private const val SETTINGS_DESCRIPTOR = "com.anilili.native.settings.v1"
private const val CALLBACK_DESCRIPTOR = "com.anilili.native.settings.callback.v1"
private const val REQUEST = IBinder.FIRST_CALL_TRANSACTION
private const val METADATA = REQUEST + 1
private const val ATTACH = REQUEST + 2
private const val CLOSE = REQUEST + 3
private const val REVOKED = IBinder.FIRST_CALL_TRANSACTION
private const val MAX_MESSAGE = 256 * 1024

private inline fun ignoreTransportFailure(action: () -> Unit) { try { action() } catch (_: Exception) { } }

private fun Parcel.readBounded(maximum: Int): ByteArray {
    val count = readInt().also { require(it in 1..maximum) }
    return ByteArray(count).also { readByteArray(it) }
}
private fun Parcel.writeBounded(bytes: ByteArray, maximum: Int) {
    require(bytes.size in 1..maximum); writeInt(bytes.size); writeByteArray(bytes)
}

/** A one-client local capability. It carries neither an exported service nor a reusable credential. */
internal class NativeSettingsBinder(private val rpc: NativeSettingsRpc, descriptor: JsonObject,
    private val retired: () -> Unit, private val uid: () -> Int = Binder::getCallingUid,
    private val expectedUid: Int = Process.myUid(), private val pid: () -> Int = Binder::getCallingPid,
    private val attached: (IBinder, Int) -> Unit = { _, _ -> }) : Binder(), Closeable {
    private val metadata = extensionCanonical(descriptor).also { require(it.size <= 32768) }
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val lock = Any()
    private var client: IBinder? = null
    private var clientPid: Int? = null
    private val died = IBinder.DeathRecipient { finish() }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in REQUEST..CLOSE) return super.onTransact(code, data, reply, flags)
        try {
            check(uid() == expectedUid); data.enforceInterface(SETTINGS_DESCRIPTOR)
            if (code == CLOSE) {
                require((flags and IBinder.FLAG_ONEWAY) == 0 && reply != null)
                requireClient(data.readStrongBinder(), allowClosed = true)
                require(data.dataAvail() == 0)
                finish(); reply.writeNoException(); return true
            }
            check(!closed.get()); require((flags and IBinder.FLAG_ONEWAY) == 0)
            val output = requireNotNull(reply)
            when (code) {
                ATTACH -> {
                    val token = requireNotNull(data.readStrongBinder()); require(data.dataAvail() == 0)
                    rpc.request(kotlinx.serialization.json.buildJsonObject { put("op", kotlinx.serialization.json.JsonPrimitive("current")) })
                    val remotePid = pid().also { require(it > 0) }
                    synchronized(lock) {
                        check(!closed.get() && client == null) { "Native settings already has a client" }
                        token.linkToDeath(died, 0); client = token; clientPid = remotePid
                        // Publish the lifetime watch before close/drain can observe attachment.
                        attached(token, remotePid)
                    }
                    output.writeNoException()
                }
                METADATA -> {
                    requireClient(data.readStrongBinder())
                    require(data.dataAvail() == 0)
                    rpc.request(kotlinx.serialization.json.buildJsonObject { put("op", kotlinx.serialization.json.JsonPrimitive("current")) })
                    check(!closed.get()); output.writeNoException(); output.writeBounded(metadata, 32768)
                }
                REQUEST -> {
                    requireClient(data.readStrongBinder())
                    val bytes = data.readBounded(MAX_MESSAGE); require(data.dataAvail() == 0)
                    val response = extensionCanonical(rpc.request(extensionJson(bytes, MAX_MESSAGE)))
                    check(!closed.get()); require(response.size <= MAX_MESSAGE)
                    output.writeNoException(); output.writeBounded(response, MAX_MESSAGE)
                }
            }
        } catch (_: Exception) { reply?.writeException(NativeSettingsUnavailable()) }
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val token = synchronized(lock) { client }
        try { rpc.close() }
        finally {
            if (token != null) {
                val data = Parcel.obtain()
                try {
                    data.writeInterfaceToken(CALLBACK_DESCRIPTOR)
                    ignoreTransportFailure { token.transact(REVOKED, data, null, IBinder.FLAG_ONEWAY) }
                } finally { data.recycle() }
            } else finish()
        }
    }
    /** Revocation denies RPC immediately; code pins retire only after unload acknowledgement/death. */
    private fun finish() {
        if (!released.compareAndSet(false, true)) return
        closed.set(true)
        val token = synchronized(lock) { client.also { client = null; clientPid = null } }
        try { try { rpc.close() } finally { if (token != null) ignoreTransportFailure { token.unlinkToDeath(died, 0) } } }
        finally { retired() }
    }
    private fun requireClient(token: IBinder?, allowClosed: Boolean = false) = synchronized(lock) {
        // UID and the registered Binder capability/death lease are authority; PID is a freshness check.
        check((allowClosed || !closed.get()) && !released.get() && client != null && client == token && clientPid == pid())
    }
    override fun toString() = "NativeSettingsBinder"
}

/** Always use bounded Parcel transport, including same-process tests; no local-interface shortcut. */
internal class NativeSettingsBinderClient(private val binder: IBinder, private val onRetired: () -> Unit,
    private val uid: () -> Int = Binder::getCallingUid, private val expectedUid: Int = Process.myUid()) : NativeSettingsRpc {
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val died = IBinder.DeathRecipient { retireClient() }
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != REVOKED) return super.onTransact(code, data, reply, flags)
            try {
                check(uid() == expectedUid); data.enforceInterface(CALLBACK_DESCRIPTOR); require(data.dataAvail() == 0)
                retireClient()
                reply?.writeNoException()
            } catch (_: Exception) { reply?.writeException(NativeSettingsUnavailable()) }
            return true
        }
    }
    init {
        try { binder.linkToDeath(died, 0); exchange(ATTACH, { it.writeStrongBinder(callback) }) { Unit } }
        catch (_: Exception) { ignoreTransportFailure { binder.unlinkToDeath(died, 0) }; throw NativeSettingsUnavailable() }
    }
    private fun retireClient() {
        if (!closed.compareAndSet(false, true)) return
        ignoreTransportFailure { binder.unlinkToDeath(died, 0) }
        onRetired()
    }
    private fun <T> exchange(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            check(!closed.get()); data.writeInterfaceToken(SETTINGS_DESCRIPTOR)
            if (code != ATTACH) data.writeStrongBinder(callback)
            write(data)
            check(binder.transact(code, data, reply, 0)); reply.readException()
            return read(reply).also { require(reply.dataAvail() == 0); check(!closed.get()) }
        } catch (_: Exception) { throw NativeSettingsUnavailable() }
        finally { data.recycle(); reply.recycle() }
    }
    fun descriptor(): JsonObject = exchange(METADATA, {}) { extensionJson(it.readBounded(32768), 32768) }
    override fun request(value: JsonObject): JsonObject = exchange(REQUEST,
        { it.writeBounded(extensionCanonical(value), MAX_MESSAGE) }, { extensionJson(it.readBounded(MAX_MESSAGE), MAX_MESSAGE) })
    override fun close() {
        // Call only after the owned SDK load/unload scope is drained, including after revocation.
        if (!released.compareAndSet(false, true)) return
        closed.set(true)
        ignoreTransportFailure { binder.unlinkToDeath(died, 0) }
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SETTINGS_DESCRIPTOR)
            data.writeStrongBinder(callback)
            // One-way Binder calls do not preserve the caller PID used by this capability.
            ignoreTransportFailure { check(binder.transact(CLOSE, data, reply, 0)); reply.readException() }
        } finally { data.recycle(); reply.recycle() }
    }
    override fun toString() = "NativeSettingsBinderClient"
}
