package app.notebuddy.ui.note

import app.notebuddy.core.store.ShareMode
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptReview
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the critic's BLOCKER-3: the unreviewed confirmation must remember the exact
 * requested mode (ZIP stays ZIP), prove mode availability, and never leave a stale sticky confirmation.
 * Pure state machine, so no Compose runtime is needed.
 */
class ShareSheetStateTest {

    private fun transcript(approved: Boolean) = Transcript(
        text = "hello",
        words = emptyList(),
        segments = listOf(SpeakerSegment(0, 0, 1_000, "hello")),
        speakers = listOf(Speaker(0, "Speaker 1")),
        asrModel = "parakeet",
        diarizationModel = "nemotron",
        processingMs = 1,
        review = TranscriptReview(approved = approved),
    )

    private fun note(
        approved: Boolean? = false,
        audioPath: String? = "/data/audio.wav",
        status: NoteStatus = NoteStatus.READY,
    ) = Note(
        uid = "u1",
        origin = NoteOrigin.Phone,
        createdAt = Instant.parse("2026-10-02T14:30:00Z"),
        durationMs = 1_000,
        title = "Note",
        tags = emptyList(),
        status = status,
        audioPath = audioPath,
        transcript = approved?.let { transcript(it) },
        error = null,
    )

    @Test
    fun zipChoiceSurvivesUnreviewedConfirmation() {
        val state = ShareSheetState()
        val n = note(approved = false)
        val result = state.requestShare(n, ShareMode.ZIP_FALLBACK, isUnreviewed = true)
        assertTrue(result is ShareSheetState.Result.ConfirmUnreviewed)
        assertEquals(ShareMode.ZIP_FALLBACK, (result as ShareSheetState.Result.ConfirmUnreviewed).mode)
        assertEquals(ShareMode.ZIP_FALLBACK, state.pendingMode)
        assertEquals(ShareMode.ZIP_FALLBACK, state.confirm())
        assertNull(state.pendingMode)
    }

    @Test
    fun approvedNoteLaunchesImmediatelyWithoutConfirmation() {
        val state = ShareSheetState()
        val result = state.requestShare(note(approved = true), ShareMode.AUDIO_AND_TRANSCRIPT, isUnreviewed = false)
        assertTrue(result is ShareSheetState.Result.Launch)
        assertNull(state.pendingMode)
    }

    @Test
    fun cancelClearsPendingAndDoesNotLaunch() {
        val state = ShareSheetState()
        state.requestShare(note(approved = false), ShareMode.AUDIO_AND_TRANSCRIPT, isUnreviewed = true)
        assertTrue(state.awaitingConfirmation)
        state.cancel()
        assertFalse(state.awaitingConfirmation)
        assertNull(state.confirm())
    }

    @Test
    fun staleConfirmationDroppedWhenTranscriptDisappears() {
        val state = ShareSheetState()
        state.requestShare(note(approved = false), ShareMode.AUDIO_AND_TRANSCRIPT, isUnreviewed = true)
        // Note changes to no transcript while the confirmation is open.
        state.syncState(note(approved = null))
        assertNull("pending complete-share confirmation must not survive losing the transcript", state.pendingMode)
    }

    @Test
    fun staleConfirmationDroppedWhenStatusMovesToFailed() {
        val state = ShareSheetState()
        state.requestShare(note(approved = false), ShareMode.AUDIO_AND_TRANSCRIPT, isUnreviewed = true)
        state.syncState(note(approved = false, status = NoteStatus.FAILED))
        assertNull(state.pendingMode)
    }

    @Test
    fun audioOnlyNeverRequiresUnreviewedConfirmation() {
        val state = ShareSheetState()
        val result = state.requestShare(note(approved = null), ShareMode.AUDIO_ONLY, isUnreviewed = true)
        assertTrue(result is ShareSheetState.Result.Launch)
        assertNull(state.pendingMode)
    }

    @Test
    fun completeModeRefusedWithoutCompleteTranscript() {
        val state = ShareSheetState()
        assertNull(state.requestShare(note(approved = null, status = NoteStatus.TRANSCRIBING), ShareMode.AUDIO_AND_TRANSCRIPT, isUnreviewed = true))
        assertNull(state.requestShare(note(approved = null), ShareMode.ZIP_FALLBACK, isUnreviewed = true))
    }

    @Test
    fun audioOnlyRefusedWhenAudioStillRecording() {
        val state = ShareSheetState()
        assertNull(state.requestShare(note(audioPath = "/x.wav", status = NoteStatus.RECORDING), ShareMode.AUDIO_ONLY, isUnreviewed = true))
        assertNull(state.requestShare(note(audioPath = null), ShareMode.AUDIO_ONLY, isUnreviewed = true))
    }

    @Test
    fun statelessRequestMatchesInstanceFlow() {
        assertTrue(ShareSheetState.request(ShareMode.ZIP_FALLBACK, true, true, true) is ShareSheetState.Result.ConfirmUnreviewed)
        assertEquals(
            ShareMode.AUDIO_AND_TRANSCRIPT,
            (ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, false, true, true) as ShareSheetState.Result.Launch).mode,
        )
        assertNull(ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, false, hasTranscript = false, hasStableAudio = true))
        assertNull(ShareSheetState.request(ShareMode.AUDIO_ONLY, false, hasTranscript = false, hasStableAudio = false))
        // Audio-only on a note with stable audio but no transcript is allowed and does not confirm.
        assertTrue(ShareSheetState.request(ShareMode.AUDIO_ONLY, true, hasTranscript = false, hasStableAudio = true) is ShareSheetState.Result.Launch)
    }
}
