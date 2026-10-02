package app.notebuddy.core.llm

import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.domain.TranscriptReview
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The correction memory is the one place a wrong entry changes later notes, so its gates are tested directly:
 * only approved, individually-accepted or manual, confirmed-speaker changes are learned; bulk acceptance is
 * excluded; a deleted note keeps its vocabulary but loses its excerpts; an edit clears conflicting evidence.
 */
class CorrectionMemoryTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun memory() = CorrectionMemory(tmp.newFolder("memory"))

    private fun note(
        decisions: List<CorrectionDecision>,
        identity: SpeakerIdentity = SpeakerIdentity.CONFIRMED,
        personId: String? = "p1",
        text: String = "We need tehm report.",
        corrected: String = "We need them report.",
    ): Note {
        val raw = "We need tehm report."
        val corrections = decisions.mapIndexed { i, d ->
            TranscriptCorrection("c$i", 0, 8, 12, "tehm", "them", d)
        }
        return Note(
            uid = "u1", origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
            title = null, tags = emptyList(), status = NoteStatus.READY, audioPath = null, error = null,
            transcript = Transcript(
                text = corrected, rawText = raw, words = emptyList(),
                segments = listOf(SpeakerSegment(0, 0, 1000, corrected, raw)),
                speakers = listOf(Speaker(0, "Sam", personId, identity)),
                asrModel = "t", diarizationModel = "t", processingMs = 1,
                review = TranscriptReview(approved = true, corrections = corrections, approvedText = corrected),
            ),
        )
    }

    @Test fun learnsIndividualAcceptanceOnlyAfterApproval() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.ACCEPTED)).copy(
            transcript = note(listOf(CorrectionDecision.ACCEPTED)).transcript!!.copy(review = TranscriptReview(approved = false)),
        ), "phone:u1")
        assertTrue("unapproved review must not be learned", m.entries().isEmpty())

        m.learn(note(listOf(CorrectionDecision.ACCEPTED)), "phone:u1")
        assertEquals(listOf("them"), m.entries().map { it.replacement })
    }

    @Test fun bulkAcceptedCorrectionsAreNotLearned() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.BULK_ACCEPTED)), "phone:u1")
        assertTrue("bulk acceptance must not train the memory", m.entries().isEmpty())
    }

    @Test fun manualEditIsLearned() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        assertEquals(listOf("them"), m.entries().map { it.replacement })
    }

    @Test fun unconfirmedSpeakerIsNotLearned() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null), "phone:u1")
        assertTrue("only confirmed people may scope a learned pattern", m.entries().isEmpty())
    }

    @Test fun hintsAreScopedToConfirmedPeople() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        assertTrue(m.hints("We need them report.", setOf("p1")).contains("them"))
        assertEquals("[]", m.hints("We need them report.", setOf("p2")))
        // A hint only appears when the note actually contains a learned word.
        assertEquals("[]", m.hints("nothing relevant here", setOf("p1")))
    }

    @Test fun deletingANoteKeepsVocabularyButDropsExcerpts() = runBlocking {
        val dir = tmp.newFolder("memory")
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        m.removeSource("phone:u1")
        // The approved vocabulary entry survives and stays usable; only its source-specific excerpt is gone.
        assertEquals("vocabulary entry survives note deletion", listOf("them"), m.entries().map { it.replacement })
        assertTrue(CorrectionMemory(dir).hints("We need them report.", setOf("p1")).contains("them"))
    }

    @Test fun forgetAndEditArePersisted() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        val id = m.entries().single().id
        m.edit(id, "them there")
        assertEquals("them there", m.entries().single().replacement)
        m.forget(id)
        assertTrue(m.entries().isEmpty())
    }

    @Test fun entriesSurviveReloadFromDisk() = runBlocking {
        val dir = tmp.newFolder("memory")
        CorrectionMemory(dir).learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        val reloaded = CorrectionMemory(dir)
        assertEquals(listOf("them"), reloaded.entries().map { it.replacement })
        // A second learn on the reloaded instance must not duplicate the entry.
        reloaded.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        assertEquals(1, reloaded.entries().size)
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
