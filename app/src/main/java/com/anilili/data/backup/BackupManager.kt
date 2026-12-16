package com.anilili.data.backup

import android.content.Context
import android.text.format.DateUtils
import com.anilili.BuildConfig
import com.anilili.data.auth.AccountAdoption
import com.anilili.data.auth.AuthManager
import com.anilili.data.auth.MalAuthManager
import com.anilili.data.auth.OpenSubtitlesAuthManager
import com.anilili.data.auth.AccountService
import com.anilili.data.auth.TrackerSession
import com.anilili.data.AppGraph
import com.anilili.data.library.HistoryEntry
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.SearchHistoryStore
import com.anilili.data.settings.SettingsStore
import com.anilili.data.profiles.Profiles
import com.anilili.data.library.LibraryWriteTicket
import com.anilili.diagnostics.DiagnosticsLog
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

internal class PreparedBackupRestore internal constructor(
    internal val document: BackupDocument, internal val profile: String,
    internal val ticket: LibraryWriteTicket?, internal val media: PreparedMediaRestore?,
    internal val policy: BackupTitlePolicy,
) {
    val preview: MediaRestorePreview? get() = media?.preview
    override fun toString() = "PreparedBackupRestore"
}

/**
 * The device half of a backup: reading the stores into a [BackupDocument] and writing one back.
 *
 * Kept apart from [AppBackup] so the file format has no Android in it and can be tested off-device;
 * this is the part that knows which stores exist.
 */
object BackupManager {
    /** Where a backup goes on a device with no document picker — see [fallbackDirectory]. */
    private const val FALLBACK_DIRECTORY = "Backups"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Snapshot everything a backup carries, right now.
     *
     * With a [passphrase], whatever logins [collectCredentials] can carry are sealed into the file
     * under it; without one the file holds no credentials at all.
     */
    suspend fun create(passphrase: String? = null, malHandoff: MalHandoff? = null): BackupDocument =
        Profiles.withActiveProfile(Profiles.storageProfileId) { createCurrent(passphrase, malHandoff) }

    private suspend fun createCurrent(passphrase: String?, malHandoff: MalHandoff?): BackupDocument {
        val ticket = LibraryStore.captureWriteTicket()
        require(ticket == null || ticket.profile == Profiles.storageProfileId) { "The active profile changed. Review the backup again." }
        val settings = SettingsStore.backupSettings()
        val media = ticket?.let { LibraryStore.exportBackup(it) }
        val document = BackupDocument(
            version = if (media == null) 1 else AppBackup.VERSION,
            createdAt = System.currentTimeMillis(),
            appVersion = BuildConfig.VERSION_NAME,
            settings = settings,
            media = media,
            watchlist = if (media == null) LibraryStore.watchlist.value else emptyList(),
            // Rows seeded from a signed-in account are the account's, and the next refresh on the
            // new device recreates them from it. Carrying copies would only race that refresh with
            // a staler picture of the same list.
            history = if (media == null) LibraryStore.history.value.filterNot(HistoryEntry::fromRemote) else emptyList(),
            searchHistory = SearchHistoryStore.history.value,
            customLists = if (media == null) com.anilili.data.library.CustomListStore.lists.value else emptyList(),
            watched = if (media == null) com.anilili.data.library.LocalWatchedStore.entries.value else emptyList(),
        )
        if (passphrase.isNullOrEmpty()) return document
        val credentials = collectCredentials(malHandoff)
        if (credentials.isEmpty) return document
        val sealed = BackupCrypto.seal(
            passphrase = passphrase,
            plaintext = json.encodeToString(BackupCredentials.serializer(), credentials),
            associatedData = document.credentialAssociatedData(),
        )
        return document.copy(credentials = sealed.copy(services = credentials.services()))
    }

    /**
     * The logins that can travel.
     *
     * AniList and OpenSubtitles are read straight out of their stores. MyAnimeList cannot be read
     * out of anything — it has to be *minted*, by an authorization the viewer runs before the
     * backup is written — so it arrives here as [malHandoff] rather than being fetched.
     */
    private fun collectCredentials(malHandoff: MalHandoff?): BackupCredentials {
        val openSubtitles = OpenSubtitlesAuthManager.exportLogin()
        return BackupCredentials(
            aniListToken = AuthManager.current(),
            openSubtitlesUsername = openSubtitles?.first,
            openSubtitlesPassword = openSubtitles?.second,
            malCode = malHandoff?.code,
            malVerifier = malHandoff?.verifier,
            malIssuedAt = malHandoff?.let { System.currentTimeMillis() } ?: 0L,
        )
    }

    /** The PKCE material for a hand-off, generated fresh for every backup that carries one. */
    fun newMalHandoffVerifier(): String = MalAuthManager.newPkceVerifier()

    fun newMalHandoffState(): String = MalAuthManager.newOAuthState()

    /** A passphrase to offer, so nobody has to invent one at the moment they are asked for it. */
    fun suggestPassphrase(): String = BackupCrypto.generatePassphrase()

    /** The shortest passphrase the seal will accept, for the field that collects one. */
    const val MIN_PASSPHRASE_LENGTH = BackupCrypto.MIN_PASSPHRASE_LENGTH

    /**
     * Apply [document] to this device.
     *
     * Settings are replaced and the two lists are merged — a preference has one value and the
     * backup's is the one being asked for, while a title saved on either device is still a title
     * the viewer saved. [LibraryStore.importWatchlist] pushes the merged result to whichever list
     * service is signed in, so a restore also puts the saves onto the account.
     */
    suspend fun restore(document: BackupDocument, passphrase: String? = null): RestoreSummary = restore(preview(document), passphrase)

    /** Immutable validated input plus the actual originating scope/revision shown in the dialog. */
    internal suspend fun preview(document: BackupDocument, policy: BackupTitlePolicy = BackupTitlePolicy.KEEP_DEVICE): PreparedBackupRestore {
        val frozen = validatedDocument(document)
        val profile = Profiles.storageProfileId
        val incoming = frozen.media?.prepare() ?: frozen.prepareLegacyMedia(profile)
        val ticket = LibraryStore.captureWriteTicket()
        require(ticket == null || ticket.profile == profile) { "The active profile changed. Review the backup again." }
        if (ticket == null) require(frozen.media == null) { "Native library startup must finish before restoring this backup" }
        val media = ticket?.let { LibraryStore.previewBackup(incoming, policy, it) }
        return PreparedBackupRestore(frozen, profile, ticket, media, policy)
    }

    private fun validatedDocument(document: BackupDocument): BackupDocument {
        val frozen = AppBackup.decode(AppBackup.encode(document))
        require(frozen.createdAt >= 0 && frozen.appVersion.length <= 128) { "Invalid backup metadata" }
        SettingsStore.validateBackupSettings(frozen.settings)
        require(frozen.searchHistory.size <= 20_000 && frozen.searchHistory.all { it.length <= 2048 }) { "Invalid backup search history" }
        if (frozen.version >= 2) require(frozen.media != null && frozen.watchlist.isEmpty() && frozen.history.isEmpty() &&
            frozen.customLists.isEmpty() && frozen.watched.isEmpty()) { "Conflicting backup media sections" }
        return frozen
    }

    /** Pure preflight for an explicitly separate recovery profile; never touches the failed actor. */
    internal fun recoveryDocument(document: BackupDocument, profileId: String): BackupDocument {
        com.anilili.data.storage.validateLocalId(profileId)
        val frozen = validatedDocument(document)
        val media = frozen.media?.prepare() ?: frozen.prepareLegacyMedia(profileId)
        return frozen.copy(version = AppBackup.VERSION, settings = SettingsStore.approvedBackupSettings(frozen.settings),
            credentials = null, watchlist = emptyList(), history = emptyList(),
            customLists = emptyList(), watched = emptyList(),
            media = MediaBackup(media.rows.map { BackupMediaRow(it.collection.name, it.value) }, media.listKinds))
    }

    internal suspend fun restore(prepared: PreparedBackupRestore, passphrase: String?): RestoreSummary =
        Profiles.withActiveProfile(prepared.profile) {
            if (prepared.media == null) restoreLegacy(prepared.document, passphrase)
            else restoreNative(prepared, passphrase)
        }

    private suspend fun restoreNative(prepared: PreparedBackupRestore, passphrase: String?): RestoreSummary {
        val credentials = unsealCredentials(prepared.document, passphrase)
        // Complete preflight and credential authentication happen before the first write. Media has
        // one transaction; the existing settings/search/auth owners are deliberately separate outcomes.
        return withContext(NonCancellable) {
            var settingsPaused = false
            try {
            withContext(Dispatchers.Main.immediate) { com.anilili.playback.PlaybackService.pauseForProfileSwitch() }
            LibraryStore.quiescePlaybackForProfileSwitch()
            AppGraph.quiesceSourceProgressForProfileSwitch()
            SettingsStore.quiesceForProfileSwitch(); settingsPaused = true
            LibraryStore.withRestoreDeliveryFence(checkNotNull(prepared.ticket)) { fresh ->
            val changed = LibraryStore.restoreBackup(checkNotNull(prepared.media), fresh)
            val warnings = mutableListOf<String>()
            SettingsStore.resumeAfterFailedProfileSwitch(); settingsPaused = false
            val settingsResult = runCatching { SettingsStore.restoreSettings(prepared.document.settings) }
            if (settingsResult.isFailure) warnings += "The library was restored, but settings could not be saved. Review and retry the backup."
            val searches = runCatching { SearchHistoryStore.restoreDurably(prepared.document.searchHistory) }.getOrElse {
                warnings += "The library was restored, but search history could not be saved."
                0
            }
            val logins = if (settingsResult.isSuccess) applyCredentials(credentials, adoptDeviceLibrary = false) else {
                if (credentials != null) warnings += "Backup logins were not applied because settings could not be saved."
                AppliedCredentials(0, emptyList())
            }
            warnings += logins.warnings
            val current = AccountService.captureSession()
            val approved = if (logins.requestedList != null) logins.approvedList
                else fresh.tracker?.takeIf { it == current }
            if (settingsResult.isSuccess && approved != null && approved == current) {
                runCatching { LibraryStore.queueRestoredTrackerChoices(prepared.media, approved) }
                    .onFailure { warnings += "The library was restored, but tracker updates could not be queued. Review the linked account before retrying." }
            } else if (settingsResult.isSuccess && logins.requestedList != null && approved == null) {
                warnings += "Restored titles were kept on this device; no new updates were queued to the previous tracker account."
            }
            if (prepared.media.preview.sourceTitles > 0) warnings += "Source connections are not copied. Install or reconnect the original sources as needed; saved title IDs and progress are kept."
            if (prepared.media.preview.renamedLists.isNotEmpty()) warnings += "Renamed incoming lists: ${prepared.media.preview.renamedLists.joinToString()}."
            RestoreSummary(settingsResult.getOrDefault(0), 0, 0, searches, logins.count,
                warnings = warnings, libraryChanges = changed).also { summary ->
                DiagnosticsLog.event("backup", "restore.applied", mapOf("settings" to summary.settings, "libraryChanges" to changed,
                    "searchHistory" to searches, "logins" to logins.count, "warnings" to warnings.size))
            }
            }
            } finally {
                try { if (settingsPaused) SettingsStore.resumeAfterFailedProfileSwitch() }
                finally { LibraryStore.resumePlaybackAfterFailedProfileSwitch() }
            }
        }
    }

    private suspend fun restoreLegacy(document: BackupDocument, passphrase: String?): RestoreSummary {
        // Unsealed before anything at all is written. A wrong passphrase has to fail the whole
        // restore, not leave the settings already replaced and the logins missing — the viewer's
        // next move is to type it again, and that must not be a second half-restore.
        val credentials = unsealCredentials(document, passphrase)
        val settings = SettingsStore.restoreSettings(document.settings)
        // Logins before the library, so the merge below pushes the restored saves to the account
        // this backup signs the device in to rather than to the one it is replacing.
        val logins = applyCredentials(credentials)
        val summary = RestoreSummary(
            settings = settings,
            watchlist = LibraryStore.importWatchlist(document.watchlist),
            history = LibraryStore.restoreHistory(document.history),
            searchHistory = SearchHistoryStore.restore(document.searchHistory),
            logins = logins.count,
            customLists = com.anilili.data.library.CustomListStore.importLists(document.customLists),
            watched = com.anilili.data.library.LocalWatchedStore.importEntries(document.watched),
            warnings = logins.warnings,
        )
        DiagnosticsLog.event(
            category = "backup",
            name = "restore.applied",
            attributes = mapOf(
                "settings" to summary.settings,
                "watchlist" to summary.watchlist,
                "history" to summary.history,
                "searchHistory" to summary.searchHistory,
                "logins" to summary.logins,
                "customLists" to summary.customLists,
                "watched" to summary.watched,
                "fromVersion" to document.appVersion.ifBlank { "unknown" },
            ),
        )
        return summary
    }

    /**
     * Open the sealed section, or throw the reason it would not open.
     *
     * A file with no credentials restores without a passphrase, which is the common case; one that
     * has them and was given none is left sealed rather than treated as an error, because the rest
     * of the backup is still worth applying.
     */
    private fun unsealCredentials(document: BackupDocument, passphrase: String?): BackupCredentials? {
        val sealed = document.credentials ?: return null
        if (passphrase.isNullOrEmpty()) return null
        val plaintext = BackupCrypto.open(passphrase, sealed, document.credentialAssociatedData())
        return runCatching { json.decodeFromString(BackupCredentials.serializer(), plaintext) }
            .getOrElse { error("The logins in that backup are damaged.") }
            .also { credentials ->
                require(credentials.malIssuedAt >= 0)
                require((credentials.malCode == null) == (credentials.malVerifier == null)) { "Incomplete MyAnimeList backup login" }
                require((credentials.openSubtitlesUsername == null) == (credentials.openSubtitlesPassword == null)) { "Incomplete subtitle backup login" }
                listOfNotNull(credentials.aniListToken, credentials.malCode, credentials.malVerifier,
                    credentials.openSubtitlesUsername, credentials.openSubtitlesPassword).forEach {
                    require(it.isNotBlank() && it.length <= 16_384) { "Invalid backup login" }
                }
            }
    }

    /** What taking on the unsealed logins actually achieved. */
    private class AppliedCredentials(val count: Int, val warnings: List<String>,
        val requestedList: AccountService? = null, val approvedList: TrackerSession? = null)

    /**
     * Take on the unsealed logins.
     *
     * Nothing in here throws. A list service that refuses its credential is a disappointment, not a
     * reason to abandon a restore that has already replaced the settings — so the failure comes
     * back as a warning and the rest of the backup still lands.
     */
    private suspend fun applyCredentials(credentials: BackupCredentials?, adoptDeviceLibrary: Boolean = true): AppliedCredentials {
        if (credentials == null) return AppliedCredentials(0, emptyList())
        var applied = 0
        val requested = when {
            credentials.hasAniList -> AccountService.ANILIST
            credentials.hasMalHandoff -> AccountService.MAL
            else -> null
        }
        val approvedLogins = mutableMapOf<AccountService, TrackerSession>()
        val warnings = mutableListOf<String>()
        // Each sealed provider handoff is independent. Only a successfully restored current
        // primary can authorize this backup's subsequent primary saved/list choices.
        if (credentials.hasMalHandoff) {
            runCatching {
                AccountAdoption.adoptMalCode(credentials.malCode!!, credentials.malVerifier!!, adoptDeviceLibrary)
            }.onSuccess {
                applied++
                AccountService.captureSession(AccountService.MAL)?.let { approvedLogins[AccountService.MAL] = it }
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                DiagnosticsLog.throwable("MAL hand-off from a backup was refused", error)
                // The age is the useful part of the explanation: MAL never says whether a code was
                // spent or simply expired, and "made four days ago" answers it better than either.
                val age = credentials.malIssuedAt.takeIf { it > 0L }
                    ?.let { " The sign-in in it was made ${DateUtils.getRelativeTimeSpanString(it)}." }
                    .orEmpty()
                warnings += "MyAnimeList refused the sign-in in that backup.$age It works once " +
                    "and expires quickly — pair this device from your phone, or sign in here."
            }
        }
        if (credentials.hasAniList) {
            // The same path a paired phone's token takes on a television, so a restored login and
            // a paired one leave the device in exactly the same state.
            runCatching { AccountAdoption.adoptAniList(credentials.aniListToken!!, adoptDeviceLibrary) }
                .onSuccess { applied++; AccountService.captureSession(AccountService.ANILIST)?.let { approvedLogins[AccountService.ANILIST] = it } }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    warnings += "AniList sign-in could not finish. Check the linked account before retrying."
                }
        }
        if (credentials.hasOpenSubtitles) {
            runCatching { OpenSubtitlesAuthManager.adoptLogin(
                credentials.openSubtitlesUsername!!,
                credentials.openSubtitlesPassword!!,
            ) }.onSuccess { applied++ }
                .onFailure { warnings += "OpenSubtitles sign-in could not finish. Sign in again in Settings." }
        }
        val approved = requested?.let { approvedLogins[it] }?.takeIf { it == AccountService.captureSession() }
        return AppliedCredentials(applied, warnings, requested, approved)
    }

    /**
     * Where backups go when the system has no document picker to ask.
     *
     * Android TV builds routinely ship without DocumentsUI, so `CREATE_DOCUMENT` has nothing to
     * open and the viewer would be told to pick a folder that cannot be picked. The app's own
     * external files directory needs no picker and no permission, is readable over adb and by any
     * file manager the viewer sideloaded, and is the same place the rest of the app's exports can
     * be found.
     */
    fun fallbackDirectory(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, FALLBACK_DIRECTORY)

    /** Write [document] into [fallbackDirectory], returning the file it landed in. */
    fun writeFallback(context: Context, document: BackupDocument): File {
        val directory = fallbackDirectory(context).apply { mkdirs() }
        val file = uniqueFile(directory, AppBackup.fileName())
        file.writeText(AppBackup.encode(document))
        return file
    }

    /** The most recent backup sitting in [fallbackDirectory], for a restore with no picker. */
    fun latestFallback(context: Context): File? = fallbackDirectory(context)
        .listFiles { file -> file.isFile && file.name.endsWith(".json") }
        ?.maxByOrNull(File::lastModified)

    /** `Anilili-backup-20260823.json`, then `-2`, `-3`… so today's second backup keeps the first. */
    private fun uniqueFile(directory: File, name: String): File {
        val file = File(directory, name)
        if (!file.exists()) return file
        val stem = name.substringBeforeLast(".json")
        return generateSequence(2) { it + 1 }
            .map { File(directory, "$stem-$it.json") }
            .first { !it.exists() }
    }
}
