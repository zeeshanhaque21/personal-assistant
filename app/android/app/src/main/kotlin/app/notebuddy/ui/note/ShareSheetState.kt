package app.notebuddy.ui.note

import app.notebuddy.core.store.NoteShareExport
import app.notebuddy.core.store.ShareMode
import app.notebuddy.domain.Note

/**
 * Pure state machine for [ShareNoteSheet], kept free of Compose so the confirmation flow is unit-testable.
 *
 * Fixes the critic's BLOCKER-3: the sheet must remember *which* action the user requested, keep the ZIP
 * choice through the unreviewed confirmation, and never let a stale confirmation skip the warning or
 * launch the wrong mode.
 *
 * Flow:
 * - [requestShare] validates the requested mode against the note, then either returns the mode to launch
 *   immediately or records it as [pendingMode] and asks for confirmation.
 * - [confirm] returns the exact [pendingMode] to launch (ZIP stays ZIP), then clears it.
 * - [cancel] clears the pending request.
 * - [syncState] re-derives availability from the current note; if the note stops having a complete
 *   transcript, any pending complete-share confirmation is discarded (no pretending it is complete).
 */
class ShareSheetState {

    /** The mode awaiting unreviewed confirmation, or null when no confirmation is pending. */
    var pendingMode: ShareMode? = null
        private set

    var includeAppendix: Boolean = false

    /** True when the sheet should render the confirmation controls. */
    val awaitingConfirmation: Boolean get() = pendingMode != null

    fun toggleAppendix() {
        includeAppendix = !includeAppendix
    }

    /**
     * Re-derive from the current note. A pending confirmation for a mode the note can no longer produce
     * is dropped, so a review/status change cannot leave a stale confirmation behind.
     */
    fun syncState(note: Note) {
        val pending = pendingMode ?: return
        if (pending == ShareMode.AUDIO_ONLY) {
            if (!NoteShareExport.hasStableAudio(note)) pendingMode = null
            return
        }
        if (!NoteShareExport.hasCompleteTranscript(note)) pendingMode = null
    }

    /**
     * The outcome of the user tapping a share row.
     * [Launch] means open the chooser now; [ConfirmUnreviewed] means show the confirmation for [mode].
     */
    sealed interface Result {
        data class Launch(val mode: ShareMode) : Result
        data class ConfirmUnreviewed(val mode: ShareMode) : Result
    }

    /**
     * A user tapped a share row with [requested] mode.
     *
     * Availability is enforced here as a second gate: a complete mode on a note without a complete
     * transcript, or audio-only with no stable audio, is refused rather than silently downgraded.
     */
    fun requestShare(note: Note, requested: ShareMode, isUnreviewed: Boolean): Result? {
        if (!isModeAvailable(note, requested)) return null
        return if (isUnreviewed && requested != ShareMode.AUDIO_ONLY) {
            pendingMode = requested
            Result.ConfirmUnreviewed(requested)
        } else {
            Result.Launch(requested)
        }
    }

    /** The user confirmed sharing an unreviewed transcript. Returns the exact mode they requested. */
    fun confirm(): ShareMode? {
        val mode = pendingMode ?: return null
        pendingMode = null
        return mode
    }

    /** User dismissed/cancelled the confirmation. */
    fun cancel() {
        pendingMode = null
    }

    companion object {
        fun isModeAvailable(note: Note, mode: ShareMode): Boolean = when (mode) {
            ShareMode.AUDIO_ONLY -> NoteShareExport.hasStableAudio(note)
            ShareMode.AUDIO_AND_TRANSCRIPT, ShareMode.ZIP_FALLBACK ->
                NoteShareExport.hasStableAudio(note) && NoteShareExport.hasCompleteTranscript(note)
        }

        /**
         * Stateless decision used directly by the Composable: given the current note facts, decide whether to
         * launch [requested] immediately, ask for unreviewed confirmation, or refuse (null).
         */
        fun request(
            requested: ShareMode,
            isUnreviewed: Boolean,
            hasTranscript: Boolean,
            hasStableAudio: Boolean,
        ): Result? {
            val available = when (requested) {
                ShareMode.AUDIO_ONLY -> hasStableAudio
                ShareMode.AUDIO_AND_TRANSCRIPT, ShareMode.ZIP_FALLBACK -> hasStableAudio && hasTranscript
            }
            if (!available) return null
            return if (isUnreviewed && requested != ShareMode.AUDIO_ONLY) {
                Result.ConfirmUnreviewed(requested)
            } else {
                Result.Launch(requested)
            }
        }
    }
}
