package app.notebuddy.ui.note

import app.notebuddy.core.store.ShareMode

/**
 * Pure decision logic shared by [ShareNoteSheet]. This is the exact seam the shipped UI calls, so the
 * unit tests cover production behaviour rather than a parallel state machine.
 *
 * The sheet holds two pieces of Compose state and derives everything else per recomposition:
 * - `pendingMode`: the share mode awaiting an unreviewed confirmation (null when none).
 * - `includeAppendix`.
 *
 * The Confirmed == unreviewed decision ([request]) and the stale-confirmation reset ([resolvePending])
 * are plain functions so they can be tested without a Compose runtime.
 */
object ShareSheetState {

    /** The outcome of a share-row tap. [Launch] opens the chooser now; [ConfirmUnreviewed] asks first. */
    sealed interface Result {
        data class Launch(val mode: ShareMode) : Result
        data class ConfirmUnreviewed(val mode: ShareMode) : Result
    }

    /** True when [mode] can be produced for the current note facts. */
    fun isModeAvailable(
        mode: ShareMode,
        hasStableAudio: Boolean,
        hasTranscript: Boolean,
    ): Boolean = when (mode) {
        ShareMode.AUDIO_ONLY -> hasStableAudio
        ShareMode.AUDIO_AND_TRANSCRIPT, ShareMode.ZIP_FALLBACK -> hasStableAudio && hasTranscript
    }

    /**
     * Decide what a tap on a share row does. Returns null when the mode is unavailable for the note (the
     * caller shows a message) - it never silently downgrades to another mode.
     *
     * Audio-only is never gated behind the unreviewed confirmation: there is no transcript to warn about.
     */
    fun request(
        requested: ShareMode,
        isUnreviewed: Boolean,
        hasTranscript: Boolean,
        hasStableAudio: Boolean,
    ): Result? {
        if (!isModeAvailable(requested, hasStableAudio, hasTranscript)) return null
        return if (isUnreviewed && requested != ShareMode.AUDIO_ONLY) {
            Result.ConfirmUnreviewed(requested)
        } else {
            Result.Launch(requested)
        }
    }

    /**
     * Decide whether a pending confirmation may still proceed with the current note facts.
     *
     * A confirmation is only valid while its mode is still available: a note that loses its transcript (or
     * whose audio becomes unavailable) must drop the pending confirmation instead of confirming against a
     * state that no longer exists. Returns the mode to keep, or null to clear the pending confirmation.
     */
    fun resolvePending(
        pendingMode: ShareMode?,
        hasStableAudio: Boolean,
        hasTranscript: Boolean,
    ): ShareMode? {
        if (pendingMode == null) return null
        return if (isModeAvailable(pendingMode, hasStableAudio, hasTranscript)) pendingMode else null
    }
}
