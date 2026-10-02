package app.notebuddy.ui.note

import app.notebuddy.core.store.ShareMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the exact seam the shipped [ShareNoteSheet] calls: [ShareSheetState.request] for a tap and
 * [ShareSheetState.resolvePending] for the recomposition guard that resets a stale confirmation.
 *
 * Covers the critic's BLOCKER-3 regressions - ZIP keeps its mode, cancel clears, a note/review change
 * drops the pending confirmation - against the real functions, not a parallel state machine.
 */
class ShareSheetStateTest {

    @Test
    fun zipChoiceSurvivesUnreviewedConfirmation() {
        val result = ShareSheetState.request(
            ShareMode.ZIP_FALLBACK, isUnreviewed = true, hasTranscript = true, hasStableAudio = true,
        )
        assertTrue(result is ShareSheetState.Result.ConfirmUnreviewed)
        assertEquals(ShareMode.ZIP_FALLBACK, (result as ShareSheetState.Result.ConfirmUnreviewed).mode)
    }

    @Test
    fun combinedChoiceConfirmsThenResolvesToItself() {
        val result = ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, true, true, true)
        assertEquals(ShareMode.AUDIO_AND_TRANSCRIPT, (result as ShareSheetState.Result.ConfirmUnreviewed).mode)
        // The pending confirmation survives a recomposition while the transcript is still available.
        assertEquals(
            ShareMode.AUDIO_AND_TRANSCRIPT,
            ShareSheetState.resolvePending(ShareMode.AUDIO_AND_TRANSCRIPT, hasStableAudio = true, hasTranscript = true),
        )
    }

    @Test
    fun approvedNoteLaunchesImmediatelyWithoutConfirmation() {
        val result = ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, false, true, true)
        assertTrue(result is ShareSheetState.Result.Launch)
        assertEquals(ShareMode.AUDIO_AND_TRANSCRIPT, (result as ShareSheetState.Result.Launch).mode)
    }

    @Test
    fun audioOnlyNeverRequiresUnreviewedConfirmation() {
        val result = ShareSheetState.request(ShareMode.AUDIO_ONLY, isUnreviewed = true, hasTranscript = false, hasStableAudio = true)
        assertTrue(result is ShareSheetState.Result.Launch)
    }

    @Test
    fun cancelResetsConfirmationToNull() {
        assertNull(ShareSheetState.resolvePending(null, hasStableAudio = true, hasTranscript = true))
    }

    @Test
    fun zipPendingDroppedWhenTranscriptDisappears() {
        assertNull(
            "a pending ZIP confirmation must not survive losing the transcript",
            ShareSheetState.resolvePending(ShareMode.ZIP_FALLBACK, hasStableAudio = true, hasTranscript = false),
        )
    }

    @Test
    fun zipPendingDroppedWhenStatusMovesToFailedAudioUnavailable() {
        assertNull(ShareSheetState.resolvePending(ShareMode.ZIP_FALLBACK, hasStableAudio = false, hasTranscript = true))
    }

    @Test
    fun audioOnlyPendingDroppedWhenAudioBecomesUnavailable() {
        assertNull(ShareSheetState.resolvePending(ShareMode.AUDIO_ONLY, hasStableAudio = false, hasTranscript = false))
    }

    @Test
    fun noteChangeToPendingTranscriptReopensSheetAsAudioOnly() {
        // Review/status revision: the same note is now TRANSCRIBING (hasStableAudio true, complete false).
        assertNull("combined confirmation must not survive", ShareSheetState.resolvePending(ShareMode.AUDIO_AND_TRANSCRIPT, true, false))
        // The sheet now offers audio-only, which launches without confirmation.
        assertTrue(ShareSheetState.request(ShareMode.AUDIO_ONLY, true, hasTranscript = false, hasStableAudio = true) is ShareSheetState.Result.Launch)
        // And the combined row is unavailable.
        assertNull(ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, true, hasTranscript = false, hasStableAudio = true))
    }

    @Test
    fun completeModesRefusedWithoutCompleteTranscript() {
        assertNull(ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, false, hasTranscript = false, hasStableAudio = true))
        assertNull(ShareSheetState.request(ShareMode.ZIP_FALLBACK, false, hasTranscript = false, hasStableAudio = true))
    }

    @Test
    fun audioOnlyRefusedWithoutStableAudio() {
        assertNull(ShareSheetState.request(ShareMode.AUDIO_ONLY, false, hasTranscript = false, hasStableAudio = false))
    }

    @Test
    fun modeAvailabilityMatrix() {
        assertTrue(ShareSheetState.isModeAvailable(ShareMode.AUDIO_ONLY, hasStableAudio = true, hasTranscript = false))
        assertFalse(ShareSheetState.isModeAvailable(ShareMode.AUDIO_ONLY, hasStableAudio = false, hasTranscript = true))
        assertTrue(ShareSheetState.isModeAvailable(ShareMode.ZIP_FALLBACK, hasStableAudio = true, hasTranscript = true))
        assertFalse(ShareSheetState.isModeAvailable(ShareMode.ZIP_FALLBACK, hasStableAudio = true, hasTranscript = false))
    }
}
