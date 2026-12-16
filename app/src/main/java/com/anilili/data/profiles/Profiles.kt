package com.anilili.data.profiles

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import androidx.datastore.core.CorruptionException
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.library.WatchNextManager
import com.anilili.data.remote.ListProgressSyncWorker
import com.anilili.data.settings.SettingsStore
import com.anilili.data.backup.BackupDocument
import com.anilili.data.backup.BackupManager
import com.anilili.data.backup.AppBackup
import com.anilili.data.backup.prepare
import com.anilili.diagnostics.DiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/** One person on a shared television: a name, a picture, and their own copy of the account data. */
@Serializable
data class LocalProfile(
    val id: String,
    val name: String,
    /**
     * A character portrait from AniList, or the `file://` URL of the viewer's own picture (see
     * [ProfilePictures]); null draws the coloured initial instead.
     */
    val avatarUrl: String? = null,
    val colorIndex: Int = 0,
    val createdAt: Long = 0L,
    /** Whether this profile has been offered the "connect AniList / MAL" step once. */
    val accountStepDone: Boolean = false,
    /**
     * The profile's 4-digit lock, as `salt:sha256(salt + pin)` in hex, or null when it has none.
     * Never the PIN itself: the profile list is a plain SharedPreferences file.
     */
    val pinHash: String? = null,
) {
    val locked: Boolean get() = pinHash != null
}

/**
 * Netflix-style local profiles.
 *
 * What belongs to a profile is exactly what says who is watching: the library (history, Continue
 * Watching, the watchlist and the account's list statuses), the sign-ins (AniList, MAL, Discord,
 * OpenSubtitles — one encrypted file), the search history, and the settings — theme, player,
 * subtitles, content filters. The handful of settings that describe the television itself (layout
 * detection, secure DNS, where downloads go, cache and buffer sizes) are carried across every switch
 * by SettingsStore, so they behave as if nothing were split.
 *
 * **A switch restarts the process.** Every holder of that data — AuthManager, MalAuthManager,
 * LibraryStore, Discord's presence, every ViewModel that has already fetched the account's lists —
 * is a process singleton that read it once. Re-initialising them in place would have to find and
 * reset every one of those caches, and a single one missed would show one person another person's
 * list. So the active profile's files simply *are* the ordinary SharedPreferences files, and a
 * switch snapshots them and installs the other profile's copies, in a fresh process, before anything
 * has opened them ([init] runs ahead of every store in `MiruroApp.onCreate`). Nothing else in the
 * app knows profiles exist.
 */
object Profiles {
    private const val PREFS = "anilili_profiles"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_ACTIVE = "active"
    private const val KEY_PENDING = "pending_switch"
    private const val KEY_SWITCH_SAVED = "switch_saved"
    private const val KEY_LOGIN_COOKIES_STALE = "login_cookies_stale"
    private const val KEY_REMOVALS = "pending_profile_removals_v1"
    private const val KEY_RECOVERY = "pending_profile_recovery_v1"
    private const val PROFILE_DIR = "profiles"
    const val MAX_PROFILES = 5
    const val MAX_NAME_LENGTH = 20
    const val MASTER_CODE_LENGTH = 8
    private const val MASTER_CODE_HASH =
        "7f4760418ed125a7dfc808e635a74521:7cde5cd3cd5a26c443de36fcfa4ba128dc76a106e2a7bca60ebbfb68a3ae14ba"

    /** The SharedPreferences files that travel with a profile. */
    private val PROFILE_PREFS = listOf(
        "miruro_library",
        SecureTokenStore.PREFS_NAME,
        "anilili_search_history",
    )

    /**
     * The settings DataStore, which travels too: theme, player, subtitles, content filters. The few
     * settings that describe the television itself are copied back across by SettingsStore — see
     * its DEVICE_KEYS.
     */
    private const val SETTINGS_FILE = "anilili_settings.preferences_pb"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val listSerializer = ListSerializer(LocalProfile.serializer())
    private val removalSerializer = ListSerializer(PendingProfileRemoval.serializer())
    private val recoverySerializer = PendingProfileRecovery.serializer()
    private val lifecycleMutex = Mutex()
    private var removals = emptyList<PendingProfileRemoval>()
    private val _removingIds = MutableStateFlow<Set<String>>(emptySet())
    val removingIds = _removingIds.asStateFlow()
    private val _restartRequired = MutableStateFlow(false)
    internal val restartRequired = _restartRequired.asStateFlow()
    private val _pendingRecovery = MutableStateFlow<PendingProfileRecovery?>(null)
    internal val pendingRecovery = _pendingRecovery.asStateFlow()
    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private var initializationComplete = false

    private val _profiles = MutableStateFlow<List<LocalProfile>>(emptyList())
    val profiles: StateFlow<List<LocalProfile>> = _profiles.asStateFlow()

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId.asStateFlow()

    /**
     * The settings file of the profile just switched away from, in the process that switch
     * started; SettingsStore copies the TV's own settings out of it. Null otherwise.
     */
    var outgoingSettingsFile: File? = null
        private set

    /** Set in the process a switch started, so the account-scoped schedulers can be re-run. */
    var justSwitched: Boolean = false
        private set

    val active: LocalProfile? get() = _profiles.value.firstOrNull { it.id == _activeId.value }

    internal val storageProfileId: String get() = _activeId.value ?: "default"

    /** A backup cannot read or replace this person's live files while a profile restart is prepared. */
    internal suspend fun <T> withActiveProfile(expected: String, action: suspend () -> T): T = lifecycleMutex.withLock {
        check(storageProfileId == expected && (!::prefs.isInitialized || prefs.getString(KEY_PENDING, null) == null)) {
            "The active profile changed. Review the backup again."
        }
        action()
    }

    /**
     * Must run before any store opens a per-profile file: a SharedPreferences instance is
     * cached for the life of the process, so a file replaced after it was read would be written back
     * over by the stale copy.
     */
    fun init(context: Context) {
        if (::prefs.isInitialized && initializationComplete) return
        initializationComplete = false
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        outgoingSettingsFile = null
        justSwitched = false
        val storedProfiles = prefs.getString(KEY_PROFILES, null)?.let { json.decodeFromString(listSerializer, it) }.orEmpty()
        storedProfiles.forEach { com.anilili.data.storage.validateLocalId(it.id) }
        check(storedProfiles.map { it.id }.distinct().size == storedProfiles.size) { "Duplicate local profile identities" }
        val storedActive = prefs.getString(KEY_ACTIVE, null)
        check(if (storedProfiles.isEmpty()) storedActive == null else storedProfiles.any { it.id == storedActive }) {
            "The active local profile is not available"
        }
        _profiles.value = storedProfiles
        _activeId.value = storedActive
        removals = prefs.getString(KEY_REMOVALS, null)?.let { json.decodeFromString(removalSerializer, it) }.orEmpty()
        check(removals.map { it.id }.distinct().size == removals.size) { "Duplicate profile cleanup journal" }
        _removingIds.value = removals.mapTo(mutableSetOf()) { it.id }
        check(storageProfileId !in _removingIds.value) { "The active profile cannot have a removal journal" }
        _pendingRecovery.value = prefs.getString(KEY_RECOVERY, null)?.let { json.decodeFromString(recoverySerializer, it) }
        check(_pendingRecovery.value?.profile?.id !in _removingIds.value) { "Recovery profile is being removed" }
        _pendingRecovery.value?.let { check(it.ready == _profiles.value.any { profile -> profile.id == it.profile.id }) { "Recovery registry is incomplete" } }
        applyPendingSwitch()
        initializationComplete = true
    }

    private fun applyPendingSwitch() {
        val target = prefs.getString(KEY_PENDING, null) ?: return
        val current = _activeId.value
        if (current == null || target == current || _profiles.value.none { it.id == target }) {
            if (!prefs.edit().remove(KEY_PENDING).remove(KEY_SWITCH_SAVED).commit()) {
                throw IOException("Profile switch state could not be saved")
            }
            return
        }
        val outgoing = profileDir(current).apply { mkdirs() }
        val incoming = profileDir(target)
        val recovery = _pendingRecovery.value?.takeIf { it.ready && it.profile.id == target }
        val files = liveFiles()
        val marker = "$current:$target"
        ProfileFileSwitch.apply(
            files, outgoing, incoming,
            saved = prefs.getString(KEY_SWITCH_SAVED, null) == marker,
            prepareIncoming = {
                val inherited = File(incoming, SETTINGS_FILE)
                if (recovery != null) {
                    val files = ProfileRecoveryFiles(File(appContext.filesDir, PROFILE_DIR))
                    val input = files.readInput(recovery)
                    runBlocking(Dispatchers.IO) { SettingsStore.writeInactiveBackupSettings(files.settingsFile(target), input.settings) }
                    files.writeSearch(target, input.searchHistory)
                } else if (!inherited.exists()) {
                    File(outgoing, SETTINGS_FILE).takeIf(File::exists)?.let { source ->
                        try {
                            runBlocking(Dispatchers.IO) { SettingsStore.copySettingsForNewProfile(source, inherited) }
                        } catch (error: CorruptionException) {
                            DiagnosticsLog.throwable("New profile starts with defaults: inherited settings unreadable", error)
                        }
                    }
                }
            },
            markSaved = {
                if (!prefs.edit().putString(KEY_SWITCH_SAVED, marker).commit()) {
                    throw IOException("Profile snapshot could not be committed")
                }
            },
        )
        val beforeActive = prefs.getString(KEY_ACTIVE, null)
        val beforePending = prefs.getString(KEY_PENDING, null)
        val beforeSaved = prefs.getString(KEY_SWITCH_SAVED, null)
        val beforeRecovery = prefs.getString(KEY_RECOVERY, null)
        val hadStale = prefs.contains(KEY_LOGIN_COOKIES_STALE)
        val beforeStale = prefs.getBoolean(KEY_LOGIN_COOKIES_STALE, false)
        val editor = prefs.edit()
            .putString(KEY_ACTIVE, target)
            .remove(KEY_PENDING)
            .remove(KEY_SWITCH_SAVED)
            .putBoolean(KEY_LOGIN_COOKIES_STALE, true)
        if (recovery != null) editor.remove(KEY_RECOVERY)
        if (!editor.commit()) {
            val rollback = prefs.edit().putString(KEY_ACTIVE, beforeActive).putString(KEY_PENDING, beforePending)
                .putString(KEY_SWITCH_SAVED, beforeSaved).putString(KEY_RECOVERY, beforeRecovery)
            if (hadStale) rollback.putBoolean(KEY_LOGIN_COOKIES_STALE, beforeStale) else rollback.remove(KEY_LOGIN_COOKIES_STALE)
            rollback.commit()
            throw IOException("Active profile could not be committed")
        }
        // A recovery profile uses validated settings. Its failed predecessor file is retained for
        // repair, never read back as device carry-over that could fail the restored startup again.
        outgoingSettingsFile = if (recovery == null) File(outgoing, SETTINGS_FILE) else null
        if (recovery != null) _pendingRecovery.value = null
        _activeId.value = target
        justSwitched = true
        DiagnosticsLog.event("Profiles switched from=$current to=$target")
    }

    /** Where each per-profile file lives while its profile is the active one. */
    private fun liveFiles(): List<File> {
        val sharedPrefs = File(appContext.applicationInfo.dataDir, "shared_prefs")
        return PROFILE_PREFS.map { File(sharedPrefs, "$it.xml") } +
            File(File(appContext.filesDir, "datastore"), SETTINGS_FILE)
    }

    private fun profileDir(id: String) = File(File(appContext.filesDir, PROFILE_DIR), id)

    /**
     * [id]'s saved settings file while it is *not* the active profile, or null — for the active
     * profile (read its live settings instead; this file is the one SettingsStore has open) and for
     * a profile never opened yet, which will start from the active profile's settings anyway.
     */
    fun savedSettingsFile(id: String): File? {
        if (!::appContext.isInitialized || id == _activeId.value) return null
        return File(profileDir(id), SETTINGS_FILE).takeIf(File::exists)
    }

    /** The first profile adopts everything already on the device, so an update loses nothing. */
    @Synchronized
    fun createFirst(name: String, avatarUrl: String?, colorIndex: Int): LocalProfile {
        check(_profiles.value.isEmpty() && _activeId.value == null) { "First profile already exists" }
        // Keep the unprofiled database scope and encrypted source-binding identity.
        val profile = newProfile(name, avatarUrl, colorIndex).copy(id = "default")
        _profiles.value = listOf(profile)
        _activeId.value = profile.id
        persist()
        return profile
    }

    /** A new, empty profile. It starts signed out with nothing watched. */
    @Synchronized
    fun add(name: String, avatarUrl: String?, colorIndex: Int): LocalProfile? {
        if (_profiles.value.size >= MAX_PROFILES) return null
        val profile = newProfile(name, avatarUrl, colorIndex)
        _profiles.value = _profiles.value + profile
        persist()
        return profile
    }

    @Synchronized
    fun update(profile: LocalProfile) {
        check(profile.id !in _removingIds.value) { "Profile removal is unfinished" }
        check(profile.id != _pendingRecovery.value?.profile?.id) { "Finish recovery before editing this profile" }
        _profiles.value = _profiles.value.map { if (it.id == profile.id) profile else it }
        persist()
    }

    /** The active profile cannot be deleted: its data is the live data. Switch away first. */
    suspend fun delete(id: String): Boolean = delete(id, removalWork())

    internal suspend fun delete(id: String, work: ProfileRemovalWork): Boolean = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            check(id != _pendingRecovery.value?.profile?.id) { "Discard the pending recovery before removing this profile" }
            if (id == (_activeId.value ?: "default") || id == prefs.getString(KEY_PENDING, null)) return@withContext false
            if (_profiles.value.none { it.id == id } && removals.none { it.id == id }) return@withContext false
            val recorded = removals.firstOrNull { it.id == id }?.scopes.orEmpty()
            val pending = PendingProfileRemoval(id, recorded + work.scopes(id))
            synchronized(this@Profiles) { commitRemovalRegistry(_profiles.value, removals.filterNot { it.id == id } + pending) }
            // The accepted removal is recoverable after navigation/process interruption. Nothing
            // can select this profile until its journal is consumed; retry resumes the same owners.
            withContext(NonCancellable) {
                work.removeFiles(id, pending.scopes)
                work.purgeRecords(id, pending.scopes)
                synchronized(this@Profiles) {
                    val remaining = _profiles.value.filterNot { it.id == id }
                    ProfilePictures.removeOwned(appContext, _profiles.value.firstOrNull { it.id == id }?.avatarUrl, remaining.map { it.avatarUrl })
                    commitRemovalRegistry(remaining, removals.filterNot { it.id == id })
                }
                DiagnosticsLog.event("Profiles removal completed")
                true
            }
        }
    }

    internal suspend fun recoverPendingRemovals(work: ProfileRemovalWork = removalWork()) {
        for (id in removingIds.value.toList()) {
            try { delete(id, work) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { DiagnosticsLog.throwable("Profile removal remains unfinished", error) }
        }
    }

    private fun removalWork() = ProfileRemovalWork(
        scopes = { id -> com.anilili.data.AppGraph.mediaDatabase.profileStorageScopes(id) { _activeId.value } },
        removeFiles = { id, scopes ->
            ListProgressSyncWorker.cancelProfile(appContext, id)
            com.anilili.data.remote.SimklSyncWorker.cancelProfile(appContext, id)
            com.anilili.playback.ExternalPlaybackReturns.removeProfile(appContext, id)
            com.anilili.data.reminder.EpisodeAlertLedger.deleteProfile(appContext, id)
            com.anilili.data.reminder.AniListNotificationPushManager.clearDelivered(appContext, id)
            com.anilili.data.AppGraph.nativeSettingsBroker.removeInactiveBrowserData(id) { _activeId.value ?: "default" }
            com.anilili.data.reading.ReadingProfileFiles.remove(appContext.filesDir, id, scopes) { _activeId.value }
            removeSavedProfileFiles(id)
        },
        purgeRecords = { id, scopes -> com.anilili.data.AppGraph.mediaDatabase.purgeInactiveProfile(id, scopes) { _activeId.value }; Unit },
    )

    internal fun removeSavedProfileFiles(id: String) {
        check(id != (_activeId.value ?: "default") && id != prefs.getString(KEY_PENDING, null))
        val root = File(appContext.filesDir, PROFILE_DIR)
        check(root.canonicalFile == File(appContext.filesDir.canonicalFile, PROFILE_DIR)) { "Profile root leaves app storage" }
        val directory = profileDir(id)
        check(directory.canonicalFile == File(root.canonicalFile, id)) { "Profile path leaves its owner" }
        if (!directory.exists()) return
        check(directory.isDirectory)
        val allowed = (PROFILE_PREFS.map { "$it.xml" } + listOf(SETTINGS_FILE, RECOVERY_BACKUP_FILE))
            .flatMap { name -> listOf(name, "$name.bak", "$name.new", "$name.tmp") }.toSet()
        val files = directory.listFiles() ?: throw IOException("Profile files could not be read")
        check(files.all { it.name in allowed && it.isFile && it.canonicalFile == File(directory.canonicalFile, it.name) }) { "Profile contains unknown files" }
        files.forEach { if (!it.delete()) throw IOException("Profile file could not be removed") }
        if (!directory.delete()) throw IOException("Profile directory could not be removed")
    }

    /** A failed commit changes neither the visible registry nor its pending-cleanup view. */
    private fun commitRemovalRegistry(profiles: List<LocalProfile>, pending: List<PendingProfileRemoval>) {
        val previousProfiles = prefs.getString(KEY_PROFILES, null)
        val previousRemovals = prefs.getString(KEY_REMOVALS, null)
        if (!prefs.edit().putString(KEY_PROFILES, json.encodeToString(listSerializer, profiles))
                .putString(KEY_REMOVALS, json.encodeToString(removalSerializer, pending)).commit()) {
            prefs.edit().putString(KEY_PROFILES, previousProfiles).putString(KEY_REMOVALS, previousRemovals).commit()
            throw IOException("Profile removal state could not be saved")
        }
        removals = pending
        _removingIds.value = pending.mapTo(mutableSetOf()) { it.id }
        _profiles.value = profiles
    }

    /** A failed current actor is never asked to restore its own live files. */
    internal suspend fun prepareRecovery(document: BackupDocument, name: String = "Restored viewer"): PendingProfileRecovery =
        prepareRecovery(document, name, recoveryWork())

    internal suspend fun prepareRecovery(document: BackupDocument, name: String, work: ProfileRecoveryWork): PendingProfileRecovery =
        lifecycleMutex.withLock { withContext(Dispatchers.IO) {
            check(initializationComplete) { "Repair the local profile registry before creating a recovery profile" }
            val existing = _pendingRecovery.value
            check(existing?.phase != ProfileRecoveryPhase.DISCARDING) { "Finish discarding the pending recovery first" }
            val profile = existing?.profile ?: newProfile(name, null, 0).copy(id = UUID.randomUUID().toString())
            check(profile.id != storageProfileId && profile.id != prefs.getString(KEY_PENDING, null)) { "Recovery target is active" }
            check(existing != null || _profiles.value.none { it.id == profile.id } && !profileDir(profile.id).exists()) { "Recovery target already exists" }
            val input = BackupManager.recoveryDocument(document, profile.id)
            val hash = recoveryBackupHash(AppBackup.encode(input).toByteArray(Charsets.UTF_8))
            val pending = existing ?: PendingProfileRecovery(profile, hash)
            require(pending.inputSha256 == hash) { "A different backup is already being recovered. Finish or discard it first." }
            if (pending.ready) return@withContext pending
            if (existing == null || _profiles.value.isEmpty() && _activeId.value == null) synchronized(this@Profiles) {
                // The unprofiled legacy owner already uses native ID default. Give that owner a
                // durable registry identity before adding a second profile; no media/file moves.
                if (_profiles.value.isEmpty() && _activeId.value == null) {
                    val original = newProfile("Original viewer", null, 0).copy(id = "default")
                    commitRecoveryRegistry(listOf(original), pending, original.id)
                } else commitRecoveryRegistry(_profiles.value, pending)
            }
            // The journal precedes every owned byte/row; interruption leaves one retryable ID.
            withContext(NonCancellable) {
                work.files.writeInput(pending, input)
                finishRecovery(pending, work)
            }
        } }

    internal suspend fun resumeRecovery(): PendingProfileRecovery = resumeRecovery(recoveryWork())
    internal suspend fun resumeRecovery(work: ProfileRecoveryWork): PendingProfileRecovery = lifecycleMutex.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            val pending = checkNotNull(_pendingRecovery.value) { "There is no pending recovery" }
            check(pending.phase != ProfileRecoveryPhase.DISCARDING) { "Finish discarding the pending recovery first" }
            if (pending.ready) pending else finishRecovery(pending, work)
        }
    }

    private suspend fun finishRecovery(pending: PendingProfileRecovery, work: ProfileRecoveryWork): PendingProfileRecovery {
        val id = pending.profile.id
        check(id != storageProfileId && id != prefs.getString(KEY_PENDING, null) && _profiles.value.none { it.id == id }) { "Recovery target is not inactive" }
        val input = BackupManager.recoveryDocument(work.files.readInput(pending), id)
        work.writeSettings(work.files.settingsFile(id), input.settings)
        work.files.writeSearch(id, input.searchHistory)
        work.restoreMedia(id, checkNotNull(input.media).prepare())
        check(id != storageProfileId) { "Recovery target became active" }
        return pending.copy(phase = ProfileRecoveryPhase.READY).also { ready ->
            synchronized(this@Profiles) { commitRecoveryRegistry(_profiles.value + pending.profile, ready) }
        }
    }

    internal suspend fun discardRecovery() = discardRecovery(recoveryWork())
    internal suspend fun discardRecovery(work: ProfileRecoveryWork) = lifecycleMutex.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            val pending = _pendingRecovery.value ?: return@withContext
            check(pending.profile.id != storageProfileId && pending.profile.id != prefs.getString(KEY_PENDING, null)) { "Recovery target is active" }
            if (pending.phase != ProfileRecoveryPhase.DISCARDING) synchronized(this@Profiles) {
                commitRecoveryRegistry(_profiles.value.filterNot { it.id == pending.profile.id }, pending.copy(phase = ProfileRecoveryPhase.DISCARDING))
            }
            work.discard(pending.profile.id)
            synchronized(this@Profiles) { commitRecoveryRegistry(_profiles.value.filterNot { it.id == pending.profile.id }, null) }
        }
    }

    /** Narrow restart from a failed startup; normal switches still require their own quiescence. */
    internal suspend fun restartRecoveredProfile(activity: Activity, isStartupFailed: () -> Boolean) {
        prepareRecoveryRestart(isStartupFailed, recoveryWork())
        activity.startActivity(Intent(activity, ProfileRestartActivity::class.java).putExtra(ProfileRestartActivity.EXTRA_PID, Process.myPid())
            .putExtra(ProfileRestartActivity.EXTRA_LEANBACK_SEEN, SettingsStore.leanbackLauncherSeen.value))
        activity.finishAffinity()
    }

    internal suspend fun prepareRecoveryRestart(isStartupFailed: () -> Boolean, work: ProfileRecoveryWork): String = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            check(isStartupFailed()) { "Recovery restart is available only after failed startup" }
            val pending = checkNotNull(_pendingRecovery.value) { "There is no prepared recovery" }
            val id = pending.profile.id
            check(pending.ready && id != storageProfileId && _profiles.value.any { it.id == id }) { "Recovery profile is not ready" }
            check(prefs.getString(KEY_PENDING, null).let { it == null || it == id }) { "A different profile switch is pending" }
            val input = BackupManager.recoveryDocument(work.files.readInput(pending), id)
            work.writeSettings(work.files.settingsFile(id), input.settings)
            work.files.writeSearch(id, input.searchHistory)
            work.restoreMedia(id, checkNotNull(input.media).prepare())
            check(isStartupFailed()) { "Startup recovered. Use the normal profile switch instead." }
            val previousPending = prefs.getString(KEY_PENDING, null)
            val previousSaved = prefs.getString(KEY_SWITCH_SAVED, null)
            val request = prefs.edit().putString(KEY_PENDING, id)
            if (previousPending != id) request.remove(KEY_SWITCH_SAVED)
            if (!request.commit()) {
                prefs.edit().putString(KEY_PENDING, previousPending).putString(KEY_SWITCH_SAVED, previousSaved).commit()
                throw IOException("Recovery restart could not be prepared")
            }
            id
        }
    }

    private fun recoveryWork() = ProfileRecoveryWork(
        files = ProfileRecoveryFiles(File(appContext.filesDir, PROFILE_DIR)),
        writeSettings = SettingsStore::writeInactiveBackupSettings,
        restoreMedia = { id, media ->
            val database = com.anilili.data.AppGraph.mediaDatabase
            database.restoreRecoveryProfile(id, media, activeProfile = { storageProfileId })
        },
        discard = { id ->
            val database = com.anilili.data.AppGraph.mediaDatabase
            val scopes = database.profileStorageScopes(id) { activeId.value }
            removeSavedProfileFiles(id)
            database.purgeInactiveProfile(id, scopes) { activeId.value }
        },
    )

    private fun commitRecoveryRegistry(profiles: List<LocalProfile>, pending: PendingProfileRecovery?, active: String? = _activeId.value) {
        val previousProfiles = prefs.getString(KEY_PROFILES, null)
        val previousRecovery = prefs.getString(KEY_RECOVERY, null)
        val previousActive = prefs.getString(KEY_ACTIVE, null)
        if (!prefs.edit().putString(KEY_PROFILES, json.encodeToString(listSerializer, profiles))
                .putString(KEY_RECOVERY, pending?.let { json.encodeToString(recoverySerializer, it) }).putString(KEY_ACTIVE, active).commit()) {
            prefs.edit().putString(KEY_PROFILES, previousProfiles).putString(KEY_RECOVERY, previousRecovery).putString(KEY_ACTIVE, previousActive).commit()
            throw IOException("Recovery profile state could not be saved")
        }
        _profiles.value = profiles
        _activeId.value = active
        _pendingRecovery.value = pending
    }

    /** Sets [id]'s lock to [pin] (4 digits), or removes it when [pin] is null. */
    fun setPin(id: String, pin: String?) {
        val profile = _profiles.value.firstOrNull { it.id == id } ?: return
        update(profile.copy(pinHash = pin?.let(::hashPin)))
        DiagnosticsLog.event("Profiles lock ${if (pin == null) "removed" else "set"} id=$id")
    }

    /** Whether [pin] opens [profile]; always true for a profile with no lock. */
    fun pinMatches(profile: LocalProfile, pin: String): Boolean {
        val stored = profile.pinHash ?: return true
        val salt = stored.substringBefore(':', missingDelimiterValue = "")
        return hashPin(pin, salt) == stored
    }

    /**
     * Whether [code] is the master code, which resets any profile's lock on any install — the way
     * back for someone who has forgotten their PIN, handed out on request. Only its hash ships, so
     * the code is not one search of the APK away; it is still the same for everyone, which is
     * acceptable only because the lock keeps a housemate out rather than guarding an account (the
     * sign-ins behind it each have their own password).
     */
    fun masterCodeMatches(code: String): Boolean {
        val salt = MASTER_CODE_HASH.substringBefore(':')
        return code.length == MASTER_CODE_LENGTH && hashPin(code, salt) == MASTER_CODE_HASH
    }

    fun markAccountStepDone() {
        val current = active ?: return
        if (!current.accountStepDone) update(current.copy(accountStepDone = true))
    }

    /**
     * Whether the AniList / MAL website sessions in the WebView cookie jar may belong to another
     * profile. The login page would otherwise sign the new person straight in as the last one.
     * Consumed by the login screen, which is the one place a WebView is being built anyway.
     */
    fun consumeLoginCookiesStale(): Boolean {
        if (!::prefs.isInitialized || !prefs.getBoolean(KEY_LOGIN_COOKIES_STALE, false)) return false
        prefs.edit().remove(KEY_LOGIN_COOKIES_STALE).apply()
        return true
    }

    /**
     * Switch to [id] and restart into it. Suspends while the outgoing profile's work is settled,
     * then hands the restart to [ProfileRestartActivity], which runs in a process of its own so it
     * can outlive this one.
     */
    suspend fun switchTo(activity: Activity, id: String): Boolean = lifecycleMutex.withLock {
        check(id !in _removingIds.value) { "Finish removing this profile before switching" }
        check(id != _pendingRecovery.value?.profile?.id) { "Finish the recovery restart before switching to this profile" }
        check(prefs.getString(KEY_PENDING, null) == null) { "A profile restart is already pending" }
        if (id == _activeId.value || _profiles.value.none { it.id == id }) return@withLock false
        DiagnosticsLog.event("Profiles switch requested to=$id")
        var settingsPaused = false
        var restartWriteAttempted = false
        try {
            com.anilili.data.AppGraph.awaitApplicationReady(appContext)
            withContext(Dispatchers.Main.immediate) { com.anilili.playback.PlaybackService.pauseForProfileSwitch() }
            com.anilili.data.library.LibraryStore.quiescePlaybackForProfileSwitch()
            com.anilili.data.AppGraph.quiesceSourceProgressForProfileSwitch()
            SettingsStore.quiesceForProfileSwitch()
            settingsPaused = true
            withContext(Dispatchers.IO) {
                // Native progress stays with its original profile. Simkl signals carry their
                // original owner; ambiguous old work is retained, never reassigned or cancelled.
                ListProgressSyncWorker.cancelProfile(appContext, storageProfileId)
                WatchNextManager.removeAll(appContext)
                com.anilili.data.reminder.EpisodeAlertLedger.dismiss(appContext, storageProfileId)
                // An empty commit also awaits older apply() writes to each outgoing file.
                PROFILE_PREFS.forEach { name ->
                    if (!appContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().commit()) {
                        throw IOException("Profile changes could not be saved")
                    }
                }
            }
            // Once recorded, finish the handoff even if the picker coroutine is cancelled.
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                withContext(Dispatchers.IO) {
                    restartWriteAttempted = true
                    if (!prefs.edit().putString(KEY_PENDING, id).remove(KEY_SWITCH_SAVED).commit()) {
                        throw IOException("Profile switch request could not be saved")
                    }
                }
                activity.startActivity(
                    Intent(activity, ProfileRestartActivity::class.java)
                        .putExtra(ProfileRestartActivity.EXTRA_PID, Process.myPid())
                        .putExtra(ProfileRestartActivity.EXTRA_LEANBACK_SEEN, SettingsStore.leanbackLauncherSeen.value),
                )
                activity.finishAffinity()
            }
            true
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                val originalStillOwnsFiles = !restartWriteAttempted || withContext(Dispatchers.IO) {
                    prefs.edit().remove(KEY_PENDING).remove(KEY_SWITCH_SAVED).commit()
                }
                if (originalStillOwnsFiles) {
                    if (settingsPaused) SettingsStore.resumeAfterFailedProfileSwitch()
                    com.anilili.data.AppGraph.resumeSourceWorkAfterFailedProfileSwitch()
                    com.anilili.data.library.LibraryStore.resumePlaybackAfterFailedProfileSwitch()
                } else {
                    _restartRequired.value = true
                    throw IOException("Profile restart could not finish. Restart Anilife before changing settings.", error)
                }
            }
            throw error
        }
    }

    /** No live file swap: the next process reads the actual durable switch journal. */
    internal fun restartAfterFailedSwitch(activity: Activity) {
        check(_restartRequired.value) { "A restart is not required" }
        activity.startActivity(Intent(activity, ProfileRestartActivity::class.java)
            .putExtra(ProfileRestartActivity.EXTRA_PID, Process.myPid())
            .putExtra(ProfileRestartActivity.EXTRA_LEANBACK_SEEN, SettingsStore.leanbackLauncherSeen.value))
        activity.finishAffinity()
    }

    internal fun hashPin(pin: String, salt: String = newSalt()): String {
        val digest = MessageDigest.getInstance("SHA-256").digest((salt + pin).toByteArray())
        return salt + ":" + digest.joinToString("") { "%02x".format(it) }
    }

    private fun newSalt(): String =
        ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

    private fun newProfile(name: String, avatarUrl: String?, colorIndex: Int) = LocalProfile(
        id = UUID.randomUUID().toString().take(12),
        name = name.trim().take(MAX_NAME_LENGTH).ifEmpty { "Viewer" },
        avatarUrl = avatarUrl,
        colorIndex = colorIndex,
        createdAt = System.currentTimeMillis(),
    )

    private fun persist() {
        prefs.edit()
            .putString(KEY_PROFILES, json.encodeToString(listSerializer, _profiles.value))
            .putString(KEY_ACTIVE, _activeId.value)
            .apply()
        ProfilePictures.prune(appContext, _profiles.value.map { it.avatarUrl })
    }
}
