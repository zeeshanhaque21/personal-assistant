package app.notebuddy.core.store

import app.notebuddy.domain.Note

/** One planned attachment: a source file plus the sanitized name and MIME it should be shared as. */
data class ShareAttachment(
    val sourcePath: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
)

/**
 * The pure plan for a share, computed before any Android intent or filesystem work runs.
 *
 * Kept free of Android types so it can be unit-tested on the JVM: the app layer turns this into a
 * FileProvider grant and an ACTION_SEND_MULTIPLE / ACTION_SEND intent.
 */
data class NoteSharePlan(
    val mode: ShareMode,
    val note: Note,
    /** Attachments to expose (audio[, transcript]) for AUDIO_AND_TRANSCRIPT, or just the ZIP. */
    val attachments: List<ShareAttachment>,
    /** Complete UTF-8 transcript document for AUDIO_AND_TRANSCRIPT; null for zip/audio-only. */
    val transcript: TranscriptDocument?,
    /** Subject line for the receiving app. */
    val subject: String,
    /** Short human-readable summary shown in the share message body. */
    val message: String,
    /** True when the note's transcript is unreviewed and the caller must confirm first. */
    val requiresUnreviewedConfirmation: Boolean,
    /** True when there is no complete transcript and the caller must offer audio-only explicitly. */
    val audioOnly: Boolean,
    /** Null when the plan is valid; otherwise the reason the share cannot proceed as requested. */
    val blockedReason: String? = null,
) {
    val totalBytes: Long get() = attachments.sumOf { it.sizeBytes }
}

/** Why a share request could not be produced as a complete audio + transcript share. */
sealed interface ShareRejection {
    /** The note has no readable transcript yet; audio-only may still be offered explicitly. */
    data object NoCompleteTranscript : ShareRejection

    /** No audio file is present or it is empty/unreadable. */
    data class AudioUnavailable(val reason: String) : ShareRejection

    /** Not enough free space to stage the export. */
    data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : ShareRejection
}

/**
 * Builds a [NoteSharePlan] from a note and the caller's intent.
 *
 * This decides *what* to share; it performs no I/O. The app layer supplies [audioExists]/[audioSize] and
 * [availableBytes] so the plan stays deterministic and testable.
 *
 * Approved decisions enforced here:
 * - A note without a complete transcript is never presented as audio-plus-transcript; [ShareMode.AUDIO_ONLY]
 *   is only produced when the caller explicitly allows it.
 * - Never silently drop one of the two attachments: if the audio is missing the share is blocked until the
 *   caller chooses audio-only or transcript-only explicitly.
 * - The ZIP fallback is an explicit user choice ([ShareMode.ZIP_FALLBACK]), never an automatic downgrade.
 */
object NoteSharePlanner {

    fun plan(
        note: Note,
        context: ShareContext? = null,
        mode: ShareMode = ShareMode.AUDIO_AND_TRANSCRIPT,
        includeCorrectionsAppendix: Boolean = false,
        audioExists: Boolean,
        audioSizeBytes: Long,
        availableBytes: Long,
        /** Caller opt-in: allow audio-only when no transcript exists. */
        allowAudioOnly: Boolean = false,
    ): NoteSharePlan {
        val title = NoteShareExport.titleOf(note)
        val unreviewed = NoteShareExport.isUnreviewed(note)
        val transcriptDoc = NoteShareExport.renderTranscript(note, context, includeCorrectionsAppendix)
        val hasTranscript = NoteShareExport.hasCompleteTranscript(note)

        val audioAttachment = if (audioExists && audioSizeBytes > 0L) {
            ShareAttachment(
                sourcePath = requireNotNull(note.audioPath) { "audioPath missing for existing audio" },
                fileName = NoteShareExport.audioFileName(note),
                mimeType = NoteShareExport.AUDIO_MIME,
                sizeBytes = audioSizeBytes,
            )
        } else {
            null
        }

        // Audio-only is the only path that may lack an audio attachment; every other mode needs audio.
        if (audioAttachment == null && mode != ShareMode.AUDIO_ONLY) {
            return NoteSharePlan(
                mode = mode,
                note = note,
                attachments = emptyList(),
                transcript = null,
                subject = title,
                message = "",
                requiresUnreviewedConfirmation = unreviewed,
                audioOnly = false,
                blockedReason = "Audio for this note is missing or empty, so it cannot be shared with the transcript.",
            )
        }

        if (mode == ShareMode.AUDIO_ONLY || (!hasTranscript && allowAudioOnly)) {
            // Fail closed: audio-only still requires a real audio attachment. A file that vanished between the
            // sheet and here must produce a specific reason, never an empty-but-unblocked plan.
            if (audioAttachment == null) {
                return NoteSharePlan(
                    mode = mode,
                    note = note,
                    attachments = emptyList(),
                    transcript = null,
                    subject = title,
                    message = "",
                    requiresUnreviewedConfirmation = false,
                    audioOnly = false,
                    blockedReason = "The audio for this note is unavailable, so it cannot be shared right now.",
                )
            }
            val message = "\"$title\" - audio only. No complete transcript is available yet."
            insufficientSpace(audioAttachment.sizeBytes, availableBytes)
                ?.let { return blocked(note, mode, title, unreviewed, it) }
            return NoteSharePlan(
                mode = ShareMode.AUDIO_ONLY,
                note = note,
                attachments = listOfNotNull(audioAttachment),
                transcript = null,
                subject = title,
                message = message,
                requiresUnreviewedConfirmation = false,
                audioOnly = true,
            )
        }

        if (!hasTranscript) {
            // Caller did not opt into audio-only: do not silently disclose an incomplete share.
            return NoteSharePlan(
                mode = mode,
                note = note,
                attachments = listOfNotNull(audioAttachment),
                transcript = null,
                subject = title,
                message = "",
                requiresUnreviewedConfirmation = unreviewed,
                audioOnly = false,
                blockedReason = "This note has no complete transcript yet. Share the audio alone, or wait for processing to finish.",
            )
        }

        val transcriptAttachment = ShareAttachment(
            sourcePath = "", // filled by the app layer once the document is written to disk
            fileName = transcriptDoc.fileName,
            mimeType = NoteShareExport.TEXT_MIME,
            sizeBytes = transcriptDoc.text.toByteArray(Charsets.UTF_8).size.toLong(),
        )

        return when (mode) {
            ShareMode.ZIP_FALLBACK -> {
                val zipName = NoteShareExport.zipFileName(note)
                val zipBytes = estimateZipBytes(audioAttachment!!.sizeBytes, transcriptAttachment.sizeBytes)
                insufficientSpace(zipBytes, availableBytes)?.let { return blocked(note, mode, title, unreviewed, it) }
                NoteSharePlan(
                    mode = mode,
                    note = note,
                    // Audio is carried as a staging source only; the app exposes the single ZIP attachment.
                    attachments = listOf(audioAttachment, ShareAttachment("", zipName, NoteShareExport.ZIP_MIME, zipBytes)),
                    transcript = transcriptDoc,
                    subject = title,
                    message = shareMessage(title, note, unreviewed),
                    requiresUnreviewedConfirmation = unreviewed,
                    audioOnly = false,
                )
            }
            else -> {
                val needed = audioAttachment!!.sizeBytes + transcriptAttachment.sizeBytes
                insufficientSpace(needed, availableBytes)?.let { return blocked(note, mode, title, unreviewed, it) }
                NoteSharePlan(
                    mode = ShareMode.AUDIO_AND_TRANSCRIPT,
                    note = note,
                    attachments = listOf(audioAttachment, transcriptAttachment),
                    transcript = transcriptDoc,
                    subject = title,
                    message = shareMessage(title, note, unreviewed),
                    requiresUnreviewedConfirmation = unreviewed,
                    audioOnly = false,
                )
            }
        }
    }

    /** A short readable body for apps that show a message alongside the attachments. */
    fun shareMessage(title: String, note: Note, unreviewed: Boolean): String {
        val sb = StringBuilder("\"$title\"")
        note.summary?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append("\n\n").append(it.trim()) }
        if (note.tags.isNotEmpty()) sb.append("\n\nTags: ").append(note.tags.joinToString(", "))
        sb.append("\n\nFull transcript attached as a .txt file.")
        if (unreviewed) sb.append("\n(Unreviewed: this transcript has not been checked for accuracy.)")
        return sb.toString()
    }

    /**
     * Reserve headroom above the raw payload: zip can expand and receivers copy the staged files again.
     * The app should stage into the cache dir, so the raw size plus a fixed margin is the real need.
     */
    fun requiredStagingBytes(payloadBytes: Long, marginBytes: Long = 8L * 1024 * 1024): Long =
        payloadBytes + marginBytes

    /** Zip stores already-compressed media; DEFLATE on a WAV rarely beats STORED, so estimate near raw. */
    private fun estimateZipBytes(audioBytes: Long, textBytes: Long): Long =
        audioBytes + textBytes + 512L + (textBytes / 4L)

    private fun insufficientSpace(requiredPayload: Long, availableBytes: Long): ShareRejection.InsufficientSpace? {
        val needed = requiredStagingBytes(requiredPayload)
        return if (availableBytes < needed) ShareRejection.InsufficientSpace(needed, availableBytes) else null
    }

    private fun blocked(
        note: Note,
        mode: ShareMode,
        title: String,
        unreviewed: Boolean,
        rejection: ShareRejection.InsufficientSpace,
    ): NoteSharePlan = NoteSharePlan(
        mode = mode,
        note = note,
        attachments = emptyList(),
        transcript = null,
        subject = title,
        message = "",
        requiresUnreviewedConfirmation = unreviewed,
        audioOnly = false,
        blockedReason = "Not enough free space to prepare this share " +
            "(need about ${rejection.requiredBytes / (1024 * 1024)} MB, have ${rejection.availableBytes / (1024 * 1024)} MB).",
    )
}
