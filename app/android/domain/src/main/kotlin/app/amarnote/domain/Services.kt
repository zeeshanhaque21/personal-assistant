package app.amarnote.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The only surface between the UI (`:app`) and the engine (`:core`).
 * `:core` implements it for real; `:app`'s demo flavor implements it with fakes.
 * All suspend functions are main-safe. Failures come back as Result, never as thrown exceptions.
 */
interface AmarServices {
    val notes: NotesRepository
    val device: DeviceRepository
    val models: ModelRepository
    val sync: SyncRepository
    val processing: ProcessingQueue
    val settings: SettingsRepository
}

interface NotesRepository {
    /** All notes, newest first. */
    val notes: StateFlow<List<Note>>
    fun note(uid: String): Flow<Note?>
    /** Case-insensitive match on title, transcript text, tags and speaker labels. */
    fun search(query: String): Flow<List<Note>>
    suspend fun setTitle(uid: String, title: String?): Result<Unit>
    suspend fun setTags(uid: String, tags: List<String>): Result<Unit>
    suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit>
    suspend fun reprocess(uid: String): Result<Unit>
    suspend fun delete(uid: String, alsoOnDevice: Boolean): Result<Unit>
    /** Markdown export (same format as the GitHub sync) for the Android share sheet. */
    suspend fun exportMarkdown(uid: String): Result<String>
}

interface DeviceRepository {
    val state: StateFlow<DeviceState>
    val discovered: StateFlow<List<DiscoveredDevice>>
    val pairing: StateFlow<PairingState>
    /** Runtime permissions the engine still needs (Android permission strings); the UI requests them. */
    val missingPermissions: StateFlow<List<String>>
    fun onPermissionsChanged()
    suspend fun startScan(): Result<Unit>
    suspend fun stopScan()
    /** Starts LE Secure Connections bonding; Android shows the passkey dialog, the device shows the passkey. */
    suspend fun pair(address: String): Result<Unit>
    suspend fun provisionWifi(ssid: String, password: String): Result<Unit>
    /** Pulls all pending notes now. Returns how many were transferred. */
    suspend fun syncNow(): Result<Int>
    suspend fun forget(): Result<Unit>
}

interface ModelRepository {
    val models: StateFlow<List<ModelStatus>>
    val allReady: StateFlow<Boolean>
    suspend fun downloadAll(): Result<Unit>
    suspend fun cancel()
    suspend fun delete(id: String): Result<Unit>
}

interface SyncRepository {
    val settings: StateFlow<SyncSettings>
    /** A null token keeps the stored one. */
    suspend fun configure(repo: String, branch: String, folder: String, token: String?, autoSync: Boolean): Result<Unit>
    /** Checks repo access with the stored token; returns the repo's HTML URL. */
    suspend fun test(): Result<String>
    suspend fun syncNote(uid: String): Result<Unit>
    suspend fun syncAll(): Result<Int>
    suspend fun clearToken(): Result<Unit>
}

interface ProcessingQueue {
    val active: StateFlow<ProcessingProgress?>
    /** Number of notes waiting (transfer, transcription or sync). */
    val backlog: StateFlow<Int>
}

interface SettingsRepository {
    val processing: StateFlow<ProcessingSettings>
    suspend fun update(settings: ProcessingSettings): Result<Unit>
}
