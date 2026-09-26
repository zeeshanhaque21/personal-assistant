package app.amarnote.domain

import java.time.Instant

/** A voice note recorded on the device and processed on the phone. Keyed by (deviceMac, uid). */
data class Note(
    val uid: String,
    val deviceMac: String,
    val createdAt: Instant,
    val durationMs: Long,
    /** User title, or null to let the UI derive one from the transcript. */
    val title: String?,
    val tags: List<String>,
    val status: NoteStatus,
    /** Absolute path of the verified WAV in app storage once transferred, else null. */
    val audioPath: String?,
    val transcript: Transcript?,
    val sync: SyncState,
    /** Human-readable reason when status is FAILED. */
    val error: String?,
)

enum class NoteStatus { ON_DEVICE, TRANSFERRING, QUEUED, TRANSCRIBING, DIARIZING, READY, FAILED }

data class Transcript(
    val text: String,
    val words: List<Word>,
    /** Consecutive words by the same speaker, in time order. */
    val segments: List<SpeakerSegment>,
    val speakers: List<Speaker>,
    val asrModel: String,
    val diarizationModel: String,
    val processingMs: Long,
)

data class Word(val text: String, val startMs: Long, val endMs: Long, val speakerId: Int?)

data class SpeakerSegment(val speakerId: Int, val startMs: Long, val endMs: Long, val text: String)

/** [label] defaults to "Speaker N" and is user-renamable per note. */
data class Speaker(val id: Int, val label: String)

sealed interface SyncState {
    data object Off : SyncState
    data object Pending : SyncState
    data class Synced(val at: Instant, val url: String) : SyncState
    data class Failed(val message: String) : SyncState
}

enum class LinkState { UNPAIRED, SEARCHING, BLE_CONNECTED, TRANSFERRING, IDLE, OFFLINE }

enum class WifiState { UP, CONNECTING, DOWN, UNCONFIGURED }

data class DeviceState(
    val link: LinkState,
    val name: String?,
    val mac: String?,
    val firmware: String?,
    val batteryPct: Int?,
    val charging: Boolean?,
    val recording: Boolean,
    val pendingNotes: Int,
    val wifi: WifiState?,
    val wifiSsid: String?,
    val ip: String?,
    val sdUsedMb: Int?,
    val sdTotalMb: Int?,
    val lastSeen: Instant?,
)

data class DiscoveredDevice(val name: String, val address: String, val rssi: Int, val pairingMode: Boolean)

enum class PairingStep { IDLE, CONNECTING, AWAITING_PASSKEY, BONDED, FETCHING_TOKEN, DONE, FAILED }

data class PairingState(val step: PairingStep, val deviceName: String?, val error: String?)

enum class ModelState { MISSING, DOWNLOADING, VERIFYING, READY, FAILED }

data class ModelStatus(
    val id: String,
    val displayName: String,
    val purpose: String,
    val sizeBytes: Long,
    val state: ModelState,
    /** 0..1 while DOWNLOADING or VERIFYING, else null. */
    val progress: Float?,
    val error: String?,
)

enum class ProcessingStage { TRANSFER, TRANSCRIBE, DIARIZE, ALIGN, SYNC }

data class ProcessingProgress(val noteUid: String, val stage: ProcessingStage, val fraction: Float?)

data class SyncSettings(
    /** "owner/name", or null when not configured. */
    val githubRepo: String?,
    val branch: String,
    /** Folder inside the repo, e.g. "VoiceNotes" (an Obsidian vault subfolder). */
    val folder: String,
    val tokenConfigured: Boolean,
    val autoSync: Boolean,
)

data class ProcessingSettings(
    /** Only process while charging. */
    val chargingOnly: Boolean,
    /** Delete audio from the device after a verified transfer. */
    val deleteFromDeviceAfterTransfer: Boolean,
)
