package app.notebuddy.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The only surface between the UI (`:app`) and the engine (`:core`).
 * `:core` implements it for real; `:app`'s demo flavor implements it with fakes.
 * All suspend functions are main-safe. Failures come back as Result, never as thrown exceptions.
 */
interface NoteBuddyServices {
    val notes: NotesRepository
    val device: DeviceRepository
    val models: ModelRepository
    val processing: ProcessingQueue
    val settings: SettingsRepository
    val recorder: Recorder
    val actions: ActionRunner
}

interface NotesRepository {
    /** All notes, newest first. */
    val notes: StateFlow<List<Note>>
    fun note(uid: String): Flow<Note?>
    /** Case-insensitive match on title, transcript text, tags and speaker labels. */
    fun search(query: String): Flow<List<Note>>
    suspend fun setTitle(uid: String, title: String?): Result<Unit>
    suspend fun setTags(uid: String, tags: List<String>): Result<Unit>
    /** Adds a tag the user typed; a later model pass must not erase it. */
    suspend fun addTag(uid: String, tag: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** Removes a tag, whether the model or the user added it. */
    suspend fun removeTag(uid: String, tag: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit>
    suspend fun knownSpeakers(): List<SpeakerPerson> = emptyList()
    /**
     * Names a speaker for this note only. [personId] links to a known person's stable id without enrolling any
     * voice example, so the label follows the person while recognition is never trained from this action.
     */
    suspend fun identifySpeaker(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> =
        renameSpeaker(uid, speakerId, name)
    /**
     * The only enrollment path: an explicit user request to remember this voice writes a cross-recording
     * example for [personId] (or a new person when null). It must never be called by a plain rename.
     */
    suspend fun rememberSpeakerVoice(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> =
        Result.failure(UnsupportedOperationException())
    suspend fun reviewCorrection(uid: String, correctionId: String, accept: Boolean): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun acceptAllCorrections(uid: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun editTranscriptTurn(uid: String, segment: Int, text: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun finishTranscriptReview(uid: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun learnedCorrections(): List<LearnedCorrection> = emptyList()
    suspend fun forgetCorrection(id: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun editLearnedCorrection(id: String, replacement: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** Forget a person entirely: their name, every stored voice example and the link on matching notes. */
    suspend fun forgetPerson(id: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** Keep the person and their name, but drop every stored voice example so they stop auto-matching. */
    suspend fun forgetPersonVoices(id: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** Remove every person and voice example from the local library. Does not touch note transcripts. */
    suspend fun clearSpeakerLibrary(): Result<Unit> = Result.failure(UnsupportedOperationException())
    suspend fun reprocess(uid: String): Result<Unit>
    /** Re-run only the SUGGEST stage, optionally forcing the remote backend. */
    suspend fun resuggest(uid: String, remote: Boolean): Result<Unit>
    suspend fun delete(uid: String, alsoOnDevice: Boolean): Result<Unit>
    /** Markdown export for the Android share sheet. */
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
    /**
     * Provisions the phone's own hotspot as the device's fallback network, so
     * notes still transfer when the two are on different Wi-Fi. Reading the
     * hotspot SSID/password needs ACCESS_FINE_LOCATION on API 31+, which is why
     * this is opt-in and the permission is requested at the point of use.
     */
    suspend fun provisionHotspotFallback(): Result<Unit>
    /** Drops the fallback network again. */
    suspend fun clearHotspotFallback(): Result<Unit>
    /**
     * Adopt a Note Buddy that Android still has bonded even though the app was
     * reinstalled and lost its own record of it. Returns the address adopted, or
     * null when no bonded Note Buddy is present.
     */
    suspend fun adoptBondedDevice(): Result<String?>
    /** Pulls all pending notes now. Returns how many were transferred. */
    suspend fun syncNow(): Result<Int>
    /** Requires a reachable device; failure leaves the last confirmed mode unchanged. */
    suspend fun setMode(mode: DeviceMode): Result<Unit>
    suspend fun forget(): Result<Unit>
}

interface ModelRepository {
    val models: StateFlow<List<ModelStatus>>
    val allReady: StateFlow<Boolean>
    suspend fun downloadAll(): Result<Unit>
    suspend fun cancel()
    suspend fun delete(id: String): Result<Unit>
}

interface ProcessingQueue {
    val active: StateFlow<ProcessingProgress?>
    /** Number of notes waiting (transfer or transcription). */
    val backlog: StateFlow<Int>
}

interface SettingsRepository {
    val processing: StateFlow<ProcessingSettings>
    suspend fun update(settings: ProcessingSettings): Result<Unit>
}

/** In-app phone-mic recording (P2). One recording at a time; stop queues the note for processing. */
interface Recorder {
    val state: StateFlow<RecordingState>
    suspend fun start(): Result<String>
    suspend fun pause(): Result<Unit>
    suspend fun resume(): Result<Unit>
    suspend fun stop(): Result<Unit>
}

/** Executes or dismisses a suggested action (P3). */
interface ActionRunner {
    suspend fun run(noteUid: String, actionId: String): Result<Unit>
    suspend fun dismiss(noteUid: String, actionId: String): Result<Unit>
}
