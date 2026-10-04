package app.notebuddy.core.llm

import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The review editor decides what the readable transcript becomes and what may be learned from it. These tests
 * pin the four user-visible guarantees: individual accept/reject, bulk acceptance excluded from learning,
 * manual edits learned, and approval revoked by a later edit.
 */
class TranscriptReviewEditorTest {

    private fun transcript(text: String = "We need teh report by 15:00.") = Transcript(
        text = text,
        words = listOf(Word("teh", 100, 200, 0)),
        segments = listOf(SpeakerSegment(0, 0, 1000, text, if (text != "We need the report by 15:00.") text else null)),
        speakers = listOf(Speaker(0, "Speaker 1")),
        asrModel = "test", diarizationModel = "test", processingMs = 1,
    )

    @Test fun proposeFindsTheCorrectionWithoutChangingText() {
        val original = transcript("We need teh report by 15:00.")
        val proposed = TranscriptReviewEditor.propose(original.copy(segments = original.segments.map {
            it.copy(text = "We need the report by 15:00.")
        }))
        val review = requireNotNull(proposed.review)
        assertEquals(1, review.corrections.size)
        assertTrue(review.corrections.none { it.decision != CorrectionDecision.PENDING })
    }

    @Test fun individualRejectionKeepsOriginalWording() {
        val base = transcript("We need tehm report.")
        val corrected = base.copy(segments = base.segments.map { it.copy(text = "We need them report.") })
        val proposed = TranscriptReviewEditor.propose(corrected)
        val id = requireNotNull(proposed.review).corrections.single().id
        val rebuilt = TranscriptReviewEditor.decide(proposed, id, accept = false)
        assertEquals("We need tehm report.", rebuilt.text)
        assertEquals(CorrectionDecision.REJECTED, rebuilt.review!!.corrections.single().decision)
    }

    @Test fun individualAcceptanceReplacesWording() {
        val base = transcript("We need tehm report.")
        val corrected = base.copy(segments = base.segments.map { it.copy(text = "We need them report.") })
        val proposed = TranscriptReviewEditor.propose(corrected)
        val id = requireNotNull(proposed.review).corrections.single().id
        val rebuilt = TranscriptReviewEditor.decide(proposed, id, accept = true)
        assertEquals("We need them report.", rebuilt.text)
        assertEquals(CorrectionDecision.ACCEPTED, rebuilt.review!!.corrections.single().decision)
    }

    @Test fun acceptAllMarksPendingAsBulkAccepted() {
        val base = transcript("We need tehm report.")
        val proposed = TranscriptReviewEditor.propose(base.copy(segments = base.segments.map { it.copy(text = "We need them report.") }))
        val accepted = TranscriptReviewEditor.acceptAll(proposed)
        assertEquals(CorrectionDecision.BULK_ACCEPTED, accepted.review!!.corrections.single().decision)
        assertFalse(accepted.review!!.approved)
    }

    @Test fun manualEditIsLearnedAsManualNotBulk() {
        val base = transcript("We need tehm report.")
        val edited = TranscriptReviewEditor.edit(base, 0, "We need them report.")
        val change = edited.review!!.corrections.single()
        assertEquals(CorrectionDecision.MANUAL, change.decision)
        assertEquals("We need them report.", edited.text)
    }

    @Test fun approveRequiresEveryCorrectionDecided() {
        val base = transcript("We need tehm report.")
        val proposed = TranscriptReviewEditor.propose(base.copy(segments = base.segments.map { it.copy(text = "We need them report.") }))
        runCatching { TranscriptReviewEditor.approve(proposed) }
            .onSuccess { fail("approve must reject a pending correction") }
    }

    @Test fun approveRecordsApprovedTextAndIsRevokedByALaterEdit() {
        val base = transcript("We need tehm report.")
        val proposed = TranscriptReviewEditor.propose(base.copy(segments = base.segments.map { it.copy(text = "We need them report.") }))
        val accepted = TranscriptReviewEditor.decide(proposed, proposed.review!!.corrections.single().id, accept = true)
        val approved = TranscriptReviewEditor.approve(accepted)
        assertTrue(approved.review!!.approved)
        assertEquals(approved.text, approved.review!!.approvedText)

        val reEdited = TranscriptReviewEditor.edit(approved, 0, "We need them reports.")
        assertFalse("an edit after approval must revoke it", reEdited.review!!.approved)
        assertNull(reEdited.review!!.approvedText)
    }

    @Test fun rawTextAndWordTimingsSurviveEveryTransition() {
        val base = transcript("We need tehm report by 15:00.")
        val proposed = TranscriptReviewEditor.propose(base.copy(segments = base.segments.map { it.copy(text = "We need them report by 15:00.") }))
        val id = proposed.review!!.corrections.single().id
        for (next in listOf(
            TranscriptReviewEditor.decide(proposed, id, true),
            TranscriptReviewEditor.acceptAll(proposed),
            TranscriptReviewEditor.edit(base, 0, "We need them report by 15:00."),
        )) {
            assertEquals("We need tehm report by 15:00.", next.segments[0].rawText)
            assertEquals(base.words, next.words)
            assertEquals(base.words, next.words)
        }
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
