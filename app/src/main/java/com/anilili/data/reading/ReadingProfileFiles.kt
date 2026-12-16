package com.anilili.data.reading

import com.anilili.data.extensions.extensionSha256
import com.anilili.data.model.READING_DOWNLOAD_FOLDER
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.profileStorageAccount
import com.anilili.data.storage.validateLocalId
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray

/** The existing published chapter namespace, shared by creation and profile removal. */
internal fun readingScopeOwnerKey(account: AccountScope) = extensionSha256(buildJsonArray {
    add(account.profileId); add(account.binding?.accountId); add(account.binding?.remoteProfileId)
}.toString().toByteArray(Charsets.UTF_8))

internal val READING_CHAPTER_FILE_NAME = Regex("([0-9]{5}\\.image(\\.json)?|chapter\\.(cbz|txt)|manifest\\.json)(\\.part)?")

/** Only an inactive profile's recorded guest/account owners; no recursion into unknown directories. */
internal object ReadingProfileFiles {
    fun remove(filesDir: File, profileId: String, scopes: Set<String>, activeProfile: () -> String?) {
        validateLocalId(profileId)
        require(profileId != "." && profileId != ".." && "guest" in scopes)
        val owners = scopes.mapNotNull { profileStorageAccount(profileId, it) }.map(::readingScopeOwnerKey).distinct()
        fun inactive() { check((activeProfile() ?: "default") != profileId) { "Switch away before removing chapter files" } }
        inactive()
        val root = confined(filesDir, "reading-chapters")
        if (!root.exists()) return
        check(root.isDirectory) { "Chapter root is not a directory" }
        for (owner in owners) {
            inactive()
            val directory = confined(root, owner)
            if (!directory.exists()) continue
            check(directory.isDirectory) { "Chapter owner is not a directory" }
            val chapters = directory.list() ?: throw IOException("Chapter ownership could not be read")
            check(chapters.all(READING_DOWNLOAD_FOLDER::matches)) { "Unknown chapter folders" }
            for (chapter in chapters) {
                val current = confined(directory, chapter)
                check(current.isDirectory) { "Chapter is not a directory" }
                val files = current.listFiles() ?: throw IOException("Chapter files could not be read")
                check(files.size <= 4016 && files.all { READING_CHAPTER_FILE_NAME.matches(it.name) && confined(current, it.name).isFile }) {
                    "Chapter contains unknown files"
                }
                for (file in files) {
                    inactive()
                    if (!confined(current, file.name).delete()) throw IOException("Chapter file could not be removed")
                }
                inactive()
                if (!current.delete()) throw IOException("Chapter folder could not be removed")
            }
            inactive()
            if (!directory.delete()) throw IOException("Chapter ownership folder could not be removed")
        }
    }

    private fun confined(parent: File, name: String): File = File(parent, name).also {
        check(it.canonicalFile == File(parent.canonicalFile, name)) { "Chapter path leaves its owner" }
    }
}
