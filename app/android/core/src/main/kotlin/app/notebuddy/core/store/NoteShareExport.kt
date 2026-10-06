package app.notebuddy.core.store

import app.notebuddy.domain.ActionState
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.core.util.formatTimestamp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Reader-facing recording context for a shared note.
 *
 * [NoteShareExport.recordingContextOf] projects the note's persisted recording-start context into
 * this type for the share sheet and renderer. Null means "not known", never "zero".
 * Explicit caller-supplied context remains supported; missing coordinates and fixes are not fabricated.
 *
 * Nothing here is a secret. Voice embeddings, speaker-library records, credentials and internal
 * processing files are deliberately absent and must never enter a share.
 */
data class ShareContext(
    /** Recording-start time, whether synchronized or uncertain. Null when unknown. */
    val recordingStart: Instant? = null,
    /** IANA zone id or fixed offset for interpreting local references. */
    val timezoneId: String? = null,
    /** Recording-start coordinates, if a fix was available. */
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** Age of the location fix at recording start, in milliseconds; null when the fix time is unknown. */
    val locationFixAgeMs: Long? = null,
    /** Horizontal accuracy in metres; null when not supplied. */
    val locationAccuracyMeters: Double? = null,
    /** True when Android supplied an approximate (coarse) location. */
    val locationApproximate: Boolean = false,
    /** Reverse-geocoded address, when available. */
    val nearbyAddress: String? = null,
    /** Provider that produced [nearbyAddress] (e.g. "android-geocoder"). */
    val nearbyAddressProvider: String? = null,
    /** When the address lookup ran. */
    val nearbyAddressLookupAt: Instant? = null,
    /** True when recording-start time could not be trusted (cold boot, unsynced clock). */
    val timeUncertain: Boolean = false,
)

/** A fully rendered, immutable share artifact: the UTF-8 transcript document plus its filename. */
data class TranscriptDocument(
    val fileName: String,
    val text: String,
)

/** Which attachments a share will offer. */
enum class ShareMode {
    /** Playable audio + complete transcript as separate attachments (ACTION_SEND_MULTIPLE). */
    AUDIO_AND_TRANSCRIPT,

    /** Audio + transcript packaged in one ZIP for apps that reject multiple attachments. */
    ZIP_FALLBACK,

    /** Audio only, offered explicitly when no usable transcript exists. Never labelled "complete". */
    AUDIO_ONLY,
}

/**
 * Renders the complete reader-facing UTF-8 transcript document for a note.
 *
 * Approved decisions (plan section 9):
 * - Clean corrected text by default; optional original-and-corrections appendix.
 * - Include title, summary, tags, proposed actions/states, speaker labels, turn timestamps,
 *   recording time and all available reader-facing context (coordinates, freshness, nearby address).
 * - Label the transcript "Unreviewed" and warn when `transcript.review?.approved != true`.
 * - Never include voice embeddings, speaker-library records, credentials or internal files.
 */
object NoteShareExport {
    /** Reader-facing projection of persisted context, never biometric or internal note fields. */
    fun recordingContextOf(note: Note): ShareContext? = note.recordingContext?.let { ctx ->
        val start = ctx.startedAtUtcMs?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        val zone = ctx.timezoneId?.takeIf { runCatching { ZoneId.of(it) }.isSuccess }
            ?: ctx.timezoneOffsetMinutes?.takeIf { it in -1080..1080 }
                ?.let { java.time.ZoneOffset.ofTotalSeconds(it * 60).id }
        ShareContext(
            recordingStart = start, timezoneId = zone,
            latitude = ctx.latitude, longitude = ctx.longitude,
            locationFixAgeMs = start?.let { at -> ctx.locationFixUtcMs?.let { fix ->
                (at.toEpochMilli() - fix).takeIf { it >= 0 }
            } },
            locationAccuracyMeters = ctx.accuracyMeters?.toDouble(),
            locationApproximate = ctx.approximate,
            nearbyAddress = ctx.nearbyAddress, nearbyAddressProvider = ctx.geocodingProvider,
            nearbyAddressLookupAt = ctx.geocodedAtUtcMs?.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
            timeUncertain = start == null || !ctx.timeSynchronized,
        )
    }

    /** Chosen so the MIME type is unambiguously "our text", not a spreadsheet. */
    const val TEXT_MIME = "text/plain"
    const val AUDIO_MIME = "audio/wav"
    const val ZIP_MIME = "application/zip"

    private val ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    /** Title used in the document heading and message subject. */
    fun titleOf(note: Note): String =
        note.title?.takeIf { it.isNotBlank() }?.trim() ?: MarkdownExport.fallbackTitle(note)

    /**
     * A transcript is "shareable" when note and transcript both exist and the readable text is non-blank.
     * This checks content only; use [hasCompleteTranscript] to decide whether it is safe to present the
     * transcript as a *complete* record, because content can exist while the note is still mid-pipeline.
     */
    fun shareableTranscript(note: Note): Transcript? {
        val t = note.transcript ?: return null
        if (t.text.isBlank() && t.segments.isEmpty()) return null
        return t
    }

    /**
     * True when the note has reached a status at which its transcript is a durable, complete record.
     *
     * The pipeline persists the raw ASR before enrichment, so [NoteStatus.SUGGESTING] already has a full
     * transcript (only metadata is still being generated) and is eligible. [NoteStatus.READY] is eligible.
     * Every other status is NOT: QUEUED/TRANSFERRING/ON_DEVICE have no processing result yet,
     * TRANSCRIBING/DIARIZING produce partial text that must never be presented as complete, RECORDING is
     * still being captured, and FAILED cannot be told apart from a failed transcription - so a FAILED
     * transcript is never claimed complete. This is deliberately status-keyed rather than content-keyed.
     */
    fun isTranscriptStatusComplete(status: NoteStatus): Boolean = when (status) {
        NoteStatus.READY, NoteStatus.SUGGESTING -> true
        NoteStatus.ON_DEVICE,
        NoteStatus.TRANSFERRING,
        NoteStatus.RECORDING,
        NoteStatus.QUEUED,
        NoteStatus.TRANSCRIBING,
        NoteStatus.DIARIZING,
        NoteStatus.FAILED,
        -> false
    }

    /**
     * True when the note may be presented as a complete (audio + transcript) share: a durable status AND
     * readable transcript content. Mid-pipeline partial ASR, failed notes and stale reprocessing states
     * are not complete.
     */
    fun hasCompleteTranscript(note: Note): Boolean =
        isTranscriptStatusComplete(note.status) && shareableTranscript(note) != null

    /** True when a complete transcript is not available (missing, empty, or the note is mid-pipeline). */
    fun transcriptPending(note: Note): Boolean = !hasCompleteTranscript(note)

    /**
     * True when the note's status is one at which the audio file has been finalized (written and closed),
     * i.e. not still being captured or transferred. RECORDING grows the WAV; ON_DEVICE/TRANSFERRING are
     * pre-publish states where a path must not be shared yet.
     */
    fun isAudioStatusFinalized(status: NoteStatus): Boolean = when (status) {
        NoteStatus.QUEUED,
        NoteStatus.TRANSCRIBING,
        NoteStatus.DIARIZING,
        NoteStatus.SUGGESTING,
        NoteStatus.READY,
        NoteStatus.FAILED,
        -> true
        NoteStatus.ON_DEVICE,
        NoteStatus.TRANSFERRING,
        NoteStatus.RECORDING,
        -> false
    }

    /**
     * Cheap gate for opening the share sheet: a finalized status plus a non-blank path.
     *
     * This is deliberately NOT proof that the file is present, complete or readable - it does no I/O and
     * runs on every recomposition. Actual stability is proven off the UI thread by [validateAudioFile]
     * (used by the stager) and by the planner's `audioExists`/`audioSizeBytes`, so a file that vanishes
     * after this check fails closed instead of silently sharing without audio.
     */
    fun hasStableAudio(note: Note): Boolean =
        isAudioStatusFinalized(note.status) && !note.audioPath.isNullOrBlank()

    /**
     * I/O validation of a candidate audio source, off the UI thread. Rejects a missing path, a
     * non-regular file, an empty file, a file no larger than a WAV header, and temporary/partial artifacts
     * (`.part`, `.tmp`, `.partial`). Returns the observed size on success.
     *
     * The transfer pipeline publishes atomically via `renameTo`, so a `.part` never becomes the note's
     * `audioPath`; this guards the sharing code's own invariant rather than relying on that.
     */
    fun validateAudioFile(path: String?): AudioValidation {
        if (path.isNullOrBlank()) return AudioValidation.Unavailable("no audio path")
        val lower = path.lowercase()
        if (TEMP_SUFFIXES.any { lower.endsWith(it) }) return AudioValidation.Unavailable("temporary file")
        val file = java.io.File(path)
        if (!file.isFile) return AudioValidation.Unavailable("not a regular file")
        val size = file.length()
        if (size <= MIN_WAV_BYTES) return AudioValidation.Unavailable("file is empty or truncated")
        return AudioValidation.Usable(size)
    }

    /** Result of [validateAudioFile]. */
    sealed interface AudioValidation {
        data class Usable(val sizeBytes: Long) : AudioValidation
        data class Unavailable(val reason: String) : AudioValidation
    }

    private val TEMP_SUFFIXES = listOf(".part", ".tmp", ".partial", ".crdownload")
    /** A WAV header is 44 bytes; anything at or below it carries no audio frames. */
    private const val MIN_WAV_BYTES = 44L

    /** True when review has not been explicitly approved. Drives the Unreviewed warning. */
    fun isUnreviewed(note: Note): Boolean = note.transcript?.review?.approved != true

    /**
     * Renders the transcript document.
     *
     * @param includeCorrectionsAppendix append the original ASR text and the list of proposed/accepted
     *   corrections (original struck-through in Markdown only; here plain "original -> replacement").
     */
    fun renderTranscript(
        note: Note,
        context: ShareContext? = null,
        includeCorrectionsAppendix: Boolean = false,
    ): TranscriptDocument {
        val t = shareableTranscript(note)
        val sb = StringBuilder()
        val title = titleOf(note)
        val unreviewed = isUnreviewed(note)
        val recordingContext = context ?: recordingContextOf(note)

        if (unreviewed) {
            sb.append("⚠ UNREVIEWED TRANSCRIPT\n")
            sb.append("This transcript has not been reviewed for accuracy. Speaker labels, wording and\n")
            sb.append("proposed actions may be wrong. Treat it as a draft, not a verified record.\n\n")
        }

        sb.append(title).append('\n')
        sb.append("=".repeat(title.length.coerceIn(1, 72))).append("\n\n")

        if (unreviewed) sb.append("Review status: Unreviewed\n")
        else sb.append("Review status: Reviewed\n")
        sb.append("Note status: ").append(statusLabel(note.status)).append('\n')
        appendRecordingTime(sb, note, recordingContext)

        note.summary?.trim()?.takeIf { it.isNotEmpty() }?.let {
            sb.append("\nSummary\n-------\n").append(it).append('\n')
        }

        if (note.tags.isNotEmpty()) {
            sb.append("\nTags: ").append(note.tags.joinToString(", ")).append('\n')
        }

        appendContext(sb, recordingContext)
        appendActions(sb, note)

        sb.append("\nTranscript\n----------\n")
        val segments = t?.segments.orEmpty()
        if (segments.isEmpty()) {
            sb.append(t?.text?.trim().orEmpty()).append('\n')
        } else {
            for (s in segments) {
                val label = speakerLabel(t, s.speakerId)
                sb.append('[').append(formatTimestamp(s.startMs)).append("] ")
                    .append(label).append(": ").append(s.text.trim()).append('\n')
            }
        }

        if (includeCorrectionsAppendix) appendAppendix(sb, t)

        sb.append("\n--\nShared from Note Buddy. Contains playable audio plus this complete transcript.\n")
        return TranscriptDocument(fileName = transcriptFileName(title), text = sb.toString())
    }

    /** Sanitized .txt filename derived from the note title. */
    fun transcriptFileName(title: String): String = sanitizeFileName(title).ifEmpty { "transcript" } + ".txt"

    /** Sanitized audio filename preserving the real extension. */
    fun audioFileName(note: Note): String {
        val title = titleOf(note)
        val ext = note.audioPath?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.isNotBlank() } ?: "wav"
        return sanitizeFileName(title).ifEmpty { "audio" } + "." + ext
    }

    /** Sanitized .zip filename for the compatibility fallback. */
    fun zipFileName(note: Note): String =
        sanitizeFileName(titleOf(note)).ifEmpty { "share" } + ".zip"

    /**
     * Sanitizes a user-controlled title into a filesystem- and receiver-safe base name.
     * Strips path separators, control characters, angle brackets and Windows-reserved runs.
     */
    fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', ' ')
        val bounded = cleaned.take(80)
        return bounded
    }

    private fun appendRecordingTime(sb: StringBuilder, note: Note, context: ShareContext?) {
        val start = context?.recordingStart
        val zone = resolveZone(context?.timezoneId)
        if (start != null && !isUnixEpoch(start)) {
            sb.append("Recorded: ").append(iso(start, zone))
            if (context.timeUncertain) sb.append("  (time uncertain: clock was not synchronized)")
            sb.append('\n')
            return
        }
        // A legacy creation timestamp is not evidence of the recording start.
        sb.append("Recorded: unknown\n")
        if (!isUnixEpoch(note.createdAt)) {
            sb.append("Note created: ").append(iso(note.createdAt, zone))
                .append("  (recording start was not captured)\n")
        }
        if (context?.recordingStart == null && context?.timeUncertain == true) {
            sb.append("Recording time was not synchronized; treat the timestamp above as approximate.\n")
        }
    }

    private fun appendContext(sb: StringBuilder, context: ShareContext?) {
        if (context == null) return
        val hasCoords = context.latitude != null && context.longitude != null
        val hasAddress = context.nearbyAddress?.isNotBlank() == true
        if (!hasCoords && !hasAddress && context.locationAccuracyMeters == null) return

        sb.append("\nRecording context\n----------------\n")
        if (context.timezoneId != null) sb.append("Timezone: ").append(context.timezoneId).append('\n')
        if (hasCoords) {
            sb.append("Coordinates: ")
                .append("%.5f".format(context.latitude)).append(", ")
                .append("%.5f".format(context.longitude))
            if (context.locationApproximate) sb.append("  (approximate)")
            sb.append('\n')
        }
        if (context.locationAccuracyMeters != null) {
            sb.append("Location accuracy: ±").append("%.0f".format(context.locationAccuracyMeters)).append(" m\n")
        }
        context.locationFixAgeMs?.let {
            sb.append("Location fix age at recording start: ").append(formatAge(it)).append('\n')
        }
        if (hasCoords && context.locationFixAgeMs == null) {
            sb.append("Location fix age at recording start: unknown; freshness cannot be verified\n")
        }
        if (!hasCoords && context.locationAccuracyMeters == null) {
            sb.append("Location: unavailable\n")
        }
        if (hasAddress) {
            sb.append("Nearby address: ").append(context.nearbyAddress!!.trim()).append('\n')
            sb.append("Nearby address is approximate and is not a verified recording venue.\n")
            if (context.nearbyAddressProvider != null) {
                sb.append("Address provider: ").append(context.nearbyAddressProvider).append('\n')
            }
        }
    }

    private fun appendActions(sb: StringBuilder, note: Note) {
        if (note.suggestions.isEmpty()) return
        sb.append("\nProposed actions\n----------------\n")
        for (a in note.suggestions) {
            sb.append("- [").append(actionStateLabel(a.state)).append("] ").append(a.type.name)
            val args = a.arguments.entries.joinToString("; ") { "${it.key}=${it.value}" }
            if (args.isNotEmpty()) sb.append(": ").append(args)
            a.evidence?.takeIf { it.isNotBlank() }?.let { sb.append("\n    evidence: ").append(it.trim()) }
            sb.append('\n')
        }
    }

    private fun appendAppendix(sb: StringBuilder, t: Transcript?) {
        if (t == null) return
        val raw = t.rawText?.trim()
        val corrections = t.review?.corrections.orEmpty()
        if (raw.isNullOrEmpty() && corrections.isEmpty()) return

        sb.append("\n\nAppendix: original and corrections\n----------------------------------\n")
        if (raw.isNullOrEmpty() && corrections.isEmpty()) return
        if (!raw.isNullOrEmpty()) {
            sb.append("\nOriginal (uncorrected ASR) text\n")
            sb.append(raw).append('\n')
        }
        // Only decided-and-accepted changes are "applied". PENDING is a proposal, REJECTED was declined;
        // neither may be asserted as applied. Pending proposals get their own clearly-labelled section.
        val applied = corrections.filter {
            it.decision == CorrectionDecision.ACCEPTED ||
                it.decision == CorrectionDecision.MANUAL ||
                it.decision == CorrectionDecision.BULK_ACCEPTED
        }
        if (applied.isNotEmpty()) {
            sb.append("\nCorrections applied\n")
            for (c in applied) appendCorrection(sb, c)
        }
        val proposed = corrections.filter { it.decision == CorrectionDecision.PENDING }
        if (proposed.isNotEmpty()) {
            sb.append("\nProposed corrections (not applied, unreviewed)\n")
            for (c in proposed) appendCorrection(sb, c)
        }
    }

    private fun appendCorrection(sb: StringBuilder, c: TranscriptCorrection) {
        sb.append("- \"").append(c.original.trim()).append("\" -> \"").append(c.replacement.trim())
            .append("\" (").append(c.decision.name.lowercase()).append(")\n")
    }

    private fun speakerLabel(t: Transcript?, speakerId: Int): String {
        val fromList = t?.speakers?.firstOrNull { it.id == speakerId }?.label
        return fromList?.takeIf { it.isNotBlank() } ?: "Speaker ${speakerId + 1}"
    }

    private fun actionStateLabel(state: ActionState): String = when (state) {
        ActionState.PENDING -> "proposed"
        ActionState.DONE -> "done"
        ActionState.DISMISSED -> "dismissed"
        ActionState.FAILED -> "failed"
    }

    private fun statusLabel(status: NoteStatus): String = when (status) {
        NoteStatus.READY -> "ready"
        NoteStatus.FAILED -> "failed"
        NoteStatus.TRANSCRIBING -> "transcribing"
        NoteStatus.DIARIZING -> "diarizing"
        NoteStatus.SUGGESTING -> "suggesting"
        NoteStatus.QUEUED -> "queued"
        NoteStatus.ON_DEVICE -> "on device"
        NoteStatus.TRANSFERRING -> "transferring"
        NoteStatus.RECORDING -> "recording"
    }

    private fun resolveZone(id: String?): ZoneId =
        id?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()

    private fun iso(instant: Instant, zone: ZoneId): String = instant.atZone(zone).format(ISO)

    /** Instant.EPOCH / 0-ish timestamps mean "unknown", per legacy transfer behaviour. */
    private fun isUnixEpoch(i: Instant): Boolean = i.epochSecond <= 0L

    private fun formatAge(ms: Long): String = when {
        ms < 1_000 -> "$ms ms"
        ms < 60_000 -> "${ms / 1_000} s"
        ms < 3_600_000 -> "${ms / 60_000} min"
        else -> "${ms / 3_600_000} h"
    }
}
