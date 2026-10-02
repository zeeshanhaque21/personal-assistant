package app.notebuddy.ui

import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.domain.TranscriptReview
import app.notebuddy.ui.components.DisplayStatus
import app.notebuddy.ui.components.displayStatus
import app.notebuddy.ui.components.needsReview
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The review badge is the durable signal the user acts on, so its two rules are pinned directly: corrections
 * generate a review state, and only explicit approval clears it. Opening the note is not part of this logic.
 */
class ReviewDisplayTest {

    private fun note(
        status: NoteStatus = NoteStatus.READY,
        review: TranscriptReview? = null,
    ) = Note(
        uid = "u1", origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
        title = null, tags = emptyList(), status = status, audioPath = null, error = null,
        transcript = Transcript(
            text = "t", words = emptyList(), segments = emptyList(), speakers = emptyList(),
            asrModel = "t", diarizationModel = "t", processingMs = 1, review = review,
        ),
    )

    private fun review(approved: Boolean, decisions: List<CorrectionDecision>) = TranscriptReview(
        approved = approved,
        corrections = decisions.mapIndexed { i, d ->
            TranscriptCorrection("c$i", 0, 0, 1, "a", "b", d)
        },
    )

    @Test fun unapprovedCorrectionsShowReviewStatus() {
        val n = note(review = review(approved = false, listOf(CorrectionDecision.PENDING)))
        assertTrue(n.needsReview())
        assertEquals(DisplayStatus.NEEDS_REVIEW, n.displayStatus())
    }

    @Test fun approvalClearsTheReviewBadge() {
        val n = note(review = review(approved = true, listOf(CorrectionDecision.ACCEPTED)))
        assertFalse(n.needsReview())
        assertEquals(DisplayStatus.READY, n.displayStatus())
    }

    @Test fun aReviewWithNoCorrectionsIsNotReviewable() {
        val n = note(review = review(approved = false, emptyList()))
        assertFalse("A review with no proposed changes needs no attention", n.needsReview())
        assertEquals(DisplayStatus.READY, n.displayStatus())
    }

    @Test fun noReviewAtAllIsNeverReviewable() {
        val n = note(review = null)
        assertFalse(n.needsReview())
        assertEquals(DisplayStatus.READY, n.displayStatus())
    }

    @Test fun reviewNeverHidesAFailureOrAnInProgressStage() {
        assertEquals(DisplayStatus.FAILED, note(NoteStatus.FAILED, review(false, listOf(CorrectionDecision.PENDING))).displayStatus())
        assertEquals(DisplayStatus.TRANSCRIBING, note(NoteStatus.TRANSCRIBING, review(false, listOf(CorrectionDecision.PENDING))).displayStatus())
    }
}
