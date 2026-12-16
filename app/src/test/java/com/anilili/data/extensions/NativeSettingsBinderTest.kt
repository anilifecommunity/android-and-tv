package com.anilili.data.extensions

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.anilili.data.auth.SecureTokenStore
import java.io.Closeable
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Actual bounded Parcel serialization; ART/process launch and native plugin dialogs remain separate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeSettingsBinderTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val owner = "a".repeat(64)
    private var uid = 101
    private var pid = 202
    private var retired = 0
    private var callbacks = 0
    private lateinit var storage: NativeSourcePreferences
    private lateinit var local: NativeSourcePreferences.NativePreferenceContext
    private lateinit var server: NativeSettingsBinder
    private lateinit var client: NativeSettingsBinderClient
    private lateinit var remote: NativeSettingsPrivateContext
    @Before fun open() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        storage = NativeSourcePreferences(context) { "viewer" }
        local = storage.open("viewer", owner, NativePreferencePurpose.USER_SETTINGS)
        val endpoint = NativeSettingsPreferencesEndpoint(local) {}
        server = NativeSettingsBinder(endpoint, buildJsonObject { put("owner", owner) }, { retired++ }, uid = { uid }, expectedUid = 101, pid = { pid })
        client = NativeSettingsBinderClient(server, {
            callbacks++; if (this::remote.isInitialized) remote.retire()
        }, uid = { uid }, expectedUid = 101)
        remote = NativeSettingsPrivateContext(context, client)
    }
    @After fun close() { remote.close(); client.close(); server.close(); storage.pause() }

    @Test fun singleClientRoundTripsThroughExistingEncryptedOwnerAndRetirementClosesLocalResources() {
        assertEquals(JsonPrimitive(owner), client.descriptor()["owner"])
        val prefs = remote.getSharedPreferences("plugin", 0)
        assertTrue(prefs.edit().putString("server", "private-settings-fixture").commit())
        assertEquals("private-settings-fixture", local.getSharedPreferences("plugin", 0).getString("server", null))
        assertTrue(runCatching { NativeSettingsBinderClient(server, {}, uid = { uid }, expectedUid = 101) }.exceptionOrNull() is NativeSettingsUnavailable)
        assertEquals("private-settings-fixture", prefs.getString("server", null))
        var resources = 0
        remote.onClose(Closeable { resources++ })
        server.close()
        assertEquals(0, retired); assertEquals(1, callbacks); assertEquals(1, resources)
        assertTrue(runCatching { prefs.all }.isFailure)
        server.close(); assertEquals(0, retired)
        // The SDK owner sends this only after unload, rather than releasing code at revocation.
        client.close(); assertEquals(1, retired)
    }

    @Test fun wrongUidOrDifferentProcessCannotUseAttachedConnection() {
        val current = buildJsonObject { put("op", "current") }
        uid = 999
        assertTrue(runCatching { client.request(current) }.exceptionOrNull() is NativeSettingsUnavailable)
        uid = 101; pid = 999
        assertTrue(runCatching { client.request(current) }.exceptionOrNull() is NativeSettingsUnavailable)
        pid = 202
        assertTrue(client.request(current).getValue("current").jsonPrimitive.boolean)
        assertEquals(0, retired)
    }

    private fun refused(wrongToken: Boolean = false, write: (Parcel) -> Unit) {
        val source = storage.open("viewer", owner, NativePreferencePurpose.USER_SETTINGS)
        val validation = NativeSettingsBinder(NativeSettingsPreferencesEndpoint(source) {}, JsonObject(emptyMap()), {}, uid = { 101 }, expectedUid = 101, pid = { 202 })
        val token = Binder()
        val attach = Parcel.obtain(); val attached = Parcel.obtain()
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            attach.writeInterfaceToken("com.anilili.native.settings.v1"); attach.writeStrongBinder(token)
            assertTrue(validation.transact(IBinder.FIRST_CALL_TRANSACTION + 2, attach, attached, 0)); attached.readException()
            data.writeInterfaceToken("com.anilili.native.settings.v1"); data.writeStrongBinder(if (wrongToken) Binder() else token); write(data)
            assertTrue(validation.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0))
            val failure = runCatching { reply.readException() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("Native source settings are no longer available", failure?.message)
            assertTrue(local.getSharedPreferences("plugin", 0).all.isEmpty())
        } finally { attach.recycle(); attached.recycle(); data.recycle(); reply.recycle(); validation.close() }
    }

    @Test fun oversizedLengthsInvalidJsonAndTrailingFieldsFailBeforePreferenceMutation() {
        refused(wrongToken = true) {}
        refused { it.writeInt(Int.MAX_VALUE) }
        refused { it.writeInt(2); it.writeByteArray(byteArrayOf(0xc3.toByte(), 0x28)) }
        refused {
            val bytes = "{\"op\":\"current\"}".toByteArray()
            it.writeInt(bytes.size); it.writeByteArray(bytes); it.writeInt(123)
        }
    }

    @Test fun clientRejectsOversizedReplyBeforeAllocatingRemoteProvidedLength() {
        val fake = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                reply?.writeNoException()
                if (code == IBinder.FIRST_CALL_TRANSACTION) reply?.writeInt(Int.MAX_VALUE)
                return true
            }
        }
        val view = NativeSettingsBinderClient(fake, {})
        try { assertTrue(runCatching { view.request(buildJsonObject { put("op", "current") }) }.exceptionOrNull() is NativeSettingsUnavailable) }
        finally { view.close() }
    }

    @Test fun mainProcessDeathRetiresClientExactlyOnceWithoutCallingTheDeadEndpoint() {
        var death: IBinder.DeathRecipient? = null
        var notified = 0
        val fake = object : Binder() {
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { death = recipient }
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean { reply?.writeNoException(); return true }
        }
        val view = NativeSettingsBinderClient(fake, { notified++ })
        val died = requireNotNull(death)
        died.binderDied(); died.binderDied()
        assertEquals(1, notified)
        assertTrue(runCatching { view.request(buildJsonObject { put("op", "current") }) }.isFailure)
        view.close(); assertEquals(1, notified)
    }
}
