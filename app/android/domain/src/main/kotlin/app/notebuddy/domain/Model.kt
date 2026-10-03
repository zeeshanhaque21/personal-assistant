package app.notebuddy.domain

import java.time.Instant

/** A voice note, recorded on the ESP32 device or on the phone, processed on the phone. Keyed by (origin, uid). */
data class Note(
    val uid: String,
    val origin: NoteOrigin,
    val createdAt: Instant,
    val durationMs: Long,
    /** User title, or null to let the UI derive one from the transcript. */
    val title: String?,
    val tags: List<String>,
    val status: NoteStatus,
    /** Absolute path of the verified WAV in app storage once transferred or recorded, else null. */
    val audioPath: String?,
    val transcript: Transcript?,
    /** Human-readable reason when status is FAILED. */
    val error: String?,
    /** LLM summary, once the SUGGEST stage has run. */
    val summary: String? = null,
    val suggestions: List<SuggestedAction> = emptyList(),
    /** User edits are never replaced by a later model pass. */
    val titleIsUserEdited: Boolean = false,
    /** Enrichment can fail without making a durable transcript unusable. */
    val enrichmentError: String? = null,
    /** True when a later transcript edit invalidated generated metadata that has not been refreshed yet. */
    val titleProvisional: Boolean = false,
    val summaryStale: Boolean = false,
    val actionsStale: Boolean = false,
    /** User-added tags a later model pass must not erase. */
    val tagsManuallyAdded: List<String> = emptyList(),
    /** A transcript change landed while enrichment was running; refresh once it settles. */
    val reviewDirty: Boolean = false,
    /**
     * Time and location captured at recording start. Null for notes that predate this feature or that were
     * recorded with no context available. Never invented: a null context is "unknown", not midnight at (0,0).
     */
    val recordingContext: RecordingContext? = null,
)

/**
 * Phone-supplied recording context, frozen at recording start.
 *
 * Absence vs stale vs zero is load-bearing. A missing coordinate is not (0,0), a missing time is not epoch 0,
 * and an old fix is kept with its age rather than replaced by "now". The device has no GPS, so a location here
 * is where the PHONE was when this note started, never a claim about the device's current position.
 */
data class RecordingContext(
    /** Phone UTC time when the context update was sent, epoch ms, or null when unknown. */
    val startedAtUtcMs: Long? = null,
    /** When the phone gathered this update, epoch ms, or null when unknown. */
    val contextSyncedAtUtcMs: Long? = null,
    /** IANA id, best-effort (e.g. America/Los_Angeles), or null. */
    val timezoneId: String? = null,
    /** UTC offset in minutes in effect at the fix/sync time, or null. */
    val timezoneOffsetMinutes: Int? = null,
    /** Latest permitted fix, or null. Present only as a lat/lon pair. */
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** When the fix was taken (may be older than the update), epoch ms, or null. */
    val locationFixUtcMs: Long? = null,
    /** Horizontal accuracy in metres, or null. */
    val accuracyMeters: Float? = null,
    /** Android reported an approximate location; the nearby address must be labelled approximate. */
    val approximate: Boolean = false,
    /**
     * The phone believed its clock was set when this context was gathered (the device's `rctx_time_ok`).
     * This is the PHONE's own claim, distinct from the device's clock trust (`rctx_clock_ok`): a phone flag
     * never makes a device clock believable, and a precise start time is only shown when the device trusted it.
     */
    val timeSynchronized: Boolean = false,
    /** A nearby address reverse-geocoded from the fix, or null. Always approximate, never block on it. */
    val nearbyAddress: String? = null,
    /** Which reverse-geocoding provider produced [nearbyAddress], or null. */
    val geocodingProvider: String? = null,
    /** When [nearbyAddress] was produced, epoch ms, or null. */
    val geocodedAtUtcMs: Long? = null,
    /** Explicit update intent, never inferred from a missing fix. */
    val clearLocation: Boolean = false,
    /** Zero is legacy; keep the received version rather than relabelling old context. */
    val contextVersion: Int = CURRENT_VERSION,
) {
    /** True when a usable location fix is present (both coordinates). */
    val hasLocation: Boolean get() = latitude != null && longitude != null

    /**
     * The instant "freshness" is measured against: the recording-start context, never the wall clock at the
     * moment the note is viewed. The recording start (or, when only the sync time survived a legacy device
     * payload, [contextSyncedAtUtcMs]) is the real anchor; the fix itself is the LAST resort and only when no
     * start/sync time exists at all, so a fix with no start time is never treated as its own fresh anchor.
     * Returns null when the note carries no time anchor at all (legacy context-less note), so nothing is invented.
     */
    fun recordingAnchorMs(): Long? = startedAtUtcMs ?: contextSyncedAtUtcMs ?: locationFixUtcMs

    /**
     * True when the fix was already old at recording start, so an old location is never shown as the recording's
     * current position just because it is being viewed soon after. Measuring against [recordingAnchorMs] (not a
     * view-time clock) is what makes a cached fix stay identifiable as old.
     *
     * A context with a location but no start/sync time at all has nothing to judge the fix against: its age is
     * UNKNOWN, reported as false by this method and surfaced as uncertainty by the caller rather than guessed.
     */
    fun isStale(): Boolean {
        val fix = locationFixUtcMs ?: return false
        if (startedAtUtcMs == null && contextSyncedAtUtcMs == null) return false
        val anchor = recordingAnchorMs() ?: return false
        return hasLocation && anchor > fix && anchor - fix >= STALE_FIX_MS
    }

    /** True when the context carries a fix whose age cannot be judged because no start/sync time survived. */
    val fixAgeUnknown: Boolean
        get() = hasLocation && locationFixUtcMs != null && startedAtUtcMs == null && contextSyncedAtUtcMs == null

    /** True when the fix is old enough to be labelled stale rather than a current position, judged at [nowMs]. */
    fun isStale(nowMs: Long): Boolean {
        val fix = locationFixUtcMs ?: return false
        return hasLocation && nowMs > fix && nowMs - fix >= STALE_FIX_MS
    }

    companion object {
        const val CURRENT_VERSION: Int = 1

        fun isVersionAccepted(version: Int): Boolean = version in 0..CURRENT_VERSION

        /** A fix older than this is shown as an old fix, not as "now". */
        const val STALE_FIX_MS: Long = 30L * 60L * 1000L

    }

    /** True when this context was written by a build that predates versioning. */
    val isLegacy: Boolean get() = contextVersion == 0
}

/** Where a note's audio came from. Device notes are keyed by the device MAC; phone notes by "phone". */
sealed interface NoteOrigin {
    data class Device(val mac: String) : NoteOrigin
    data object Phone : NoteOrigin
}

enum class NoteStatus { ON_DEVICE, TRANSFERRING, RECORDING, QUEUED, TRANSCRIBING, DIARIZING, SUGGESTING, READY, FAILED }

data class Transcript(
    val text: String,
    val words: List<Word>,
    /** Consecutive words by the same speaker, in time order. */
    val segments: List<SpeakerSegment>,
    val speakers: List<Speaker>,
    val asrModel: String,
    val diarizationModel: String,
    val processingMs: Long,
    /** Original ASR, retained when the readable transcript is corrected. */
    val rawText: String? = null,
    val review: TranscriptReview? = null,
)

enum class CorrectionDecision { PENDING, ACCEPTED, REJECTED, BULK_ACCEPTED, MANUAL }
data class TranscriptCorrection(
    val id: String, val segment: Int, val start: Int, val end: Int,
    val original: String, val replacement: String,
    val decision: CorrectionDecision = CorrectionDecision.PENDING,
)
data class TranscriptReview(
    val approved: Boolean = false,
    val corrections: List<TranscriptCorrection> = emptyList(),
    /**
     * The corrected readable text at the moment review was completed. A later turn edit revokes the approval
     * so a note already carrying learned corrections is not silently re-approved without the user.
     */
    val approvedText: String? = null,
)
data class LearnedCorrection(val id: String, val original: String, val replacement: String, val personId: String?)

data class Word(val text: String, val startMs: Long, val endMs: Long, val speakerId: Int?)

data class SpeakerSegment(val speakerId: Int, val startMs: Long, val endMs: Long, val text: String, val rawText: String? = null)

/** [label] defaults to "Speaker N" and is user-renamable per note. */
data class Speaker(
    val id: Int, val label: String,
    val personId: String? = null,
    val identity: SpeakerIdentity = SpeakerIdentity.UNKNOWN,
    val voiceEmbedding: List<Float> = emptyList(),
    val embeddingModel: String? = null,
    /** Isolated speech window used to build [voiceEmbedding]; lets the UI play a short excerpt. */
    val excerptStartMs: Long? = null,
    val excerptEndMs: Long? = null,
)

enum class SpeakerIdentity { UNKNOWN, MATCHED, CONFIRMED, LABELED, UNAVAILABLE }

/**
 * True when a speaker still needs a human decision and should surface in the identification prompt.
 * A per-note [SpeakerIdentity.LABELED] name is a decision already made, so it is not pending.
 */
val Speaker.needsIdentification: Boolean
    get() = identity == SpeakerIdentity.UNKNOWN || identity == SpeakerIdentity.MATCHED || identity == SpeakerIdentity.UNAVAILABLE

/** True only when this speaker is backed by a stored, cross-recording voice example that can be reused. */
val Speaker.hasRememberedVoice: Boolean
    get() = identity == SpeakerIdentity.CONFIRMED

/** A stable global person. [id] never changes with [name]; duplicate names get distinct ids. */
data class SpeakerPerson(
    val id: String,
    val name: String,
    /** Confirmed recordings backing recognition; two independent sources are needed before auto-matching. */
    val exampleCount: Int = 0,
    val sourceCount: Int = 0,
)

enum class LinkState { UNPAIRED, SEARCHING, BLE_CONNECTED, TRANSFERRING, IDLE, OFFLINE }

enum class WifiState { UP, CONNECTING, DOWN, UNCONFIGURED }

enum class DeviceMode(val wireName: String) {
    STANDBY("standby"), ALWAYS_ON("always_on");

    companion object {
        fun fromWire(value: String): DeviceMode? = entries.firstOrNull { it.wireName == value }
    }
}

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
    /** "home" = the LAN address, "fallback" = this phone's hotspot, else not connected. */
    val network: String? = null,
    /** Last device-confirmed mode, never an optimistic phone-side selection. */
    val mode: DeviceMode? = null,
    val captureActive: Boolean = false,
    val captureDroppedChunks: Long = 0,
    val deviceHotspotCapable: Boolean = false,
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

enum class ProcessingStage { TRANSFER, TRANSCRIBE, DIARIZE, ALIGN, SUGGEST }

/** [fraction] is 0..1 when known. [doneMs]/[totalMs] let the UI show "Transcribing 42/180 min". */
data class ProcessingProgress(
    val noteUid: String,
    val stage: ProcessingStage,
    val fraction: Float?,
    val doneMs: Long? = null,
    val totalMs: Long? = null,
)

enum class SttEngine { PARAKEET, GOOGLE_ON_DEVICE, MLKIT_BASIC }

enum class LlmBackend { ON_DEVICE, REMOTE, AUTO }

data class ProcessingSettings(
    /** Only process while charging. */
    val chargingOnly: Boolean,
    /** Delete audio from the device after a verified transfer. */
    val deleteFromDeviceAfterTransfer: Boolean,
    val sttEngine: SttEngine = SttEngine.PARAKEET,
    val llmBackend: LlmBackend = LlmBackend.ON_DEVICE,
    /** OpenAI-compatible base URL for the remote LLM backend, e.g. https://host/v1. */
    val remoteLlmUrl: String = "https://moonscapenas.time-mora.ts.net/v1",
    val remoteLlmModel: String = "llamacpp/qwen38-flash-next-iq3xxs",
    /** Archive audio as Opus after processing to save space. */
    val archiveOpus: Boolean = false,
)

enum class ActionType { SUMMARIZE, CALENDAR_EVENT, EMAIL_DRAFT, REMINDER, CONTACT, SMS_DRAFT, ALARM_TIMER, MAPS, SHARE }

/**
 * Q16 tiers: AUTO runs with no tap (summary, stored drafts); CONFIRM opens a prefilled screen in the target app;
 * CONFIRM_SILENT executes silently after one tap (alarm/timer).
 */
enum class ActionTier { AUTO, CONFIRM, CONFIRM_SILENT }

enum class ActionState { PENDING, DONE, DISMISSED, FAILED }

/** One LLM-suggested phone action. [arguments] mirror the run_intent parameter JSON. */
data class SuggestedAction(
    val id: String,
    val type: ActionType,
    val arguments: Map<String, String>,
    val tier: ActionTier,
    val state: ActionState,
    /** The transcript sentence that triggered it, for display. */
    val evidence: String?,
)

/** One live-recording snapshot. [partialText] is the preview transcript; the final pipeline replaces it. */
data class RecordingState(
    val active: Boolean,
    val paused: Boolean,
    val elapsedMs: Long,
    val noteUid: String?,
    val partialText: String,
    val level: Float,
)
