package com.anilili.data.profiles

import android.util.AtomicFile
import com.anilili.data.backup.AppBackup
import com.anilili.data.backup.BackupDocument
import com.anilili.data.storage.validateLocalId
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable
internal data class PendingProfileRecovery(val profile: LocalProfile, val inputSha256: String, val ready: Boolean = false) {
    init {
        validateLocalId(profile.id)
        require(Regex("[0-9a-f]{64}").matches(inputSha256))
        require(profile.avatarUrl == null && profile.pinHash == null)
    }
    override fun toString() = "PendingProfileRecovery"
}

internal const val RECOVERY_BACKUP_FILE = "recovery-backup.json"
internal fun recoveryBackupHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it) }

/** Owned inactive-profile staging. The registry journal must be committed before creating these files. */
internal class ProfileRecoveryFiles(private val root: File) {
    private fun directory(id: String, create: Boolean): File {
        validateLocalId(id)
        check(root.canonicalFile == File(root.parentFile.canonicalFile, root.name)) { "Recovery root leaves its owner" }
        val directory = File(root, id)
        check(directory.canonicalFile == File(root.canonicalFile, id)) { "Recovery profile leaves its owner" }
        if (create) check(directory.isDirectory || directory.mkdirs()) { "Recovery profile directory could not be created" }
        return directory
    }
    private fun file(id: String, name: String, create: Boolean): File {
        val directory = directory(id, create)
        val file = File(directory, name)
        for (suffix in listOf("", ".bak", ".new")) {
            val part = File(directory, name + suffix)
            check(part.canonicalFile == File(directory.canonicalFile, part.name)) { "Recovery file leaves its owner" }
        }
        return file
    }
    fun settingsFile(id: String): File = file(id, "anilili_settings.preferences_pb", true)

    fun writeInput(pending: PendingProfileRecovery, document: BackupDocument) {
        require(!pending.ready)
        require(document.version == 2 && document.media != null && document.credentials == null && document.watchlist.isEmpty() &&
            document.history.isEmpty() && document.customLists.isEmpty() && document.watched.isEmpty()) { "Recovery input must contain local data only" }
        val bytes = AppBackup.encode(document).toByteArray(Charsets.UTF_8)
        require(recoveryBackupHash(bytes) == pending.inputSha256) { "Recovery input differs from the journal" }
        val target = file(pending.profile.id, RECOVERY_BACKUP_FILE, true)
        val atomic = AtomicFile(target)
        if (target.exists() || File(target.parentFile, "${target.name}.bak").exists()) {
            readInput(pending)
            return
        }
        val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) }
        catch (error: Throwable) { atomic.failWrite(stream); throw error }
        readInput(pending) // AtomicFile logs some filesystem failures; readback is the success gate.
    }

    fun readInput(pending: PendingProfileRecovery): BackupDocument {
        val target = file(pending.profile.id, RECOVERY_BACKUP_FILE, false)
        val bytes = AtomicFile(target).openRead().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size().toLong() + count > AppBackup.MAX_SOURCE_BYTES) throw IOException("Recovery backup is too large")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        require(recoveryBackupHash(bytes) == pending.inputSha256) { "Recovery backup differs from the journal" }
        return AppBackup.decode(bytes.toString(Charsets.UTF_8)).also {
            require(it.version == 2 && it.media != null && it.credentials == null) { "Invalid local recovery backup" }
        }
    }
}
