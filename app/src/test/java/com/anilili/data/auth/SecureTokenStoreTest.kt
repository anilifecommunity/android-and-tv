package com.anilili.data.auth

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22], manifest = Config.NONE, application = Application::class)
class SecureTokenStoreTest {
    @Test @Config(sdk = [22, 35])
    fun failedCredentialSaveOrLogoutCannotPublishMemoryOnlySuccessOrEraseLegacyRecovery() {
        val base = RuntimeEnvironment.getApplication()
        val memory = mutableMapOf<String, String>()
        val disk = mutableMapOf<String, String>()
        var refuse = false
        val delegate = base.getSharedPreferences("credential-commit-fixture", Context.MODE_PRIVATE)
        val preferences = object : SharedPreferences by delegate {
            override fun getString(key: String?, defValue: String?) = memory[key] ?: defValue
            override fun edit(): SharedPreferences.Editor {
                val changes = mutableMapOf<String, String?>()
                return object : SharedPreferences.Editor by delegate.edit() {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        changes[requireNotNull(key)] = value; return this
                    }
                    override fun remove(key: String?): SharedPreferences.Editor {
                        changes[requireNotNull(key)] = null; return this
                    }
                    override fun apply() { fail("Credential persistence used asynchronous apply") }
                    override fun commit(): Boolean {
                        changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                        if (!refuse) { disk.clear(); disk.putAll(memory) }
                        return !refuse
                    }
                }
            }
        }
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String?, mode: Int) = preferences
        }
        val store = SecureTokenStore(context)
        store.save("first-private-fixture")
        val original = disk.toMap()
        refuse = true
        try { store.save("replacement-private-fixture"); fail("Failed credential write reported success") }
        catch (_: java.io.IOException) { }
        assertEquals(original, memory); assertEquals(original, disk)
        assertEquals("first-private-fixture", store.load())
        try { store.clear(); fail("Failed logout reported success") } catch (_: java.io.IOException) { }
        assertEquals(original, memory); assertEquals(original, disk)
        refuse = false
        store.clear()
        assertNull(store.load())
        assertFalse(SecureTokenStore.KEY_TOKEN_ENCRYPTED in disk)
        memory[SecureTokenStore.KEY_TOKEN_LEGACY] = "legacy-private-fixture"
        disk.clear(); disk.putAll(memory)
        refuse = true
        try { store.load(); fail("Failed migration discarded its recovery input") } catch (_: java.io.IOException) { }
        assertEquals("legacy-private-fixture", memory[SecureTokenStore.KEY_TOKEN_LEGACY])
        assertEquals(memory, disk)
        refuse = false
        assertEquals("legacy-private-fixture", store.load())
        assertFalse(SecureTokenStore.KEY_TOKEN_LEGACY in disk)
        memory.clear(); memory.putAll(disk)
        assertEquals("legacy-private-fixture", SecureTokenStore(context).load())
    }

    @Test fun softwareKeyMustBeDurableBeforeCiphertextCanLeaveTheStore() {
        val base = RuntimeEnvironment.getApplication()
        val memory = mutableMapOf<String, String>()
        val disk = mutableMapOf<String, String>()
        var refuse = true
        val delegate = base.getSharedPreferences("key-durability-fixture", Context.MODE_PRIVATE)
        val preferences = object : SharedPreferences by delegate {
            override fun getString(key: String?, defValue: String?) = memory[key] ?: defValue
            override fun edit(): SharedPreferences.Editor {
                val changes = mutableMapOf<String, String?>()
                return object : SharedPreferences.Editor by delegate.edit() {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        changes[requireNotNull(key)] = value; return this
                    }
                    override fun remove(key: String?): SharedPreferences.Editor {
                        changes[requireNotNull(key)] = null; return this
                    }
                    override fun commit(): Boolean {
                        changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                        if (!refuse) { disk.clear(); disk.putAll(memory) }
                        return !refuse
                    }
                }
            }
        }
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String?, mode: Int) = preferences
        }
        val store = SecureTokenStore(context, "source-binding-fixture")
        try { store.encrypt("private-fixture"); fail("Ciphertext returned before its key was stored") }
        catch (_: IllegalStateException) { }
        assertTrue(memory.isEmpty()); assertTrue(disk.isEmpty())
        refuse = false
        val encoded = store.encrypt("private-fixture")
        assertFalse(disk.isEmpty())
        memory.clear(); memory.putAll(disk)
        assertEquals("private-fixture", SecureTokenStore(context, "source-binding-fixture").decrypt(encoded))
        try { SecureTokenStore(context, "another-account-fixture").decrypt(encoded); fail("Wrong AAD accepted") }
        catch (_: java.security.GeneralSecurityException) { }
    }
}
