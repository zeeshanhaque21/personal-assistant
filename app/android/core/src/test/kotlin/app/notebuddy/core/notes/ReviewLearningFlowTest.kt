package app.notebuddy.core.notes

import app.notebuddy.core.llm.CorrectionMemory
import app.notebuddy.core.store.NoteStore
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
import app.notebuddy.domain.Word
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * One representative end-to-end pass through the real repository and the real on-disk codec: a corrected
 * transcript is proposed, individually approved, learned, and then offered as a hint on the next note that
 * contains the same words. This is the guarantee the plan calls "individually accepted and manual corrections
 * inform later notes without unreviewed or bulk-accepted changes entering the learning store".
 */
class ReviewLearningFlowTest {

    @Test fun unnamedAcceptedCorrectionLearnsSharedContextAcrossRestart() = runBlocking {
        notesDir = tmp.newFolder("shared-notes")
        val memoryDir = tmp.newFolder("shared-memory")
        val original = reviewedNote().let { n -> n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(Speaker(0, "Speaker 1", identity = SpeakerIdentity.UNKNOWN)),
        )) }
        NoteStore(notesDir).save(original)
        val repository = repo(CorrectionMemory(memoryDir))
        repository.load()
        assertTrue(repository.reviewCorrection("u1", "c1", true).isSuccess)
        assertTrue(CorrectionMemory(memoryDir).entries().isEmpty())
        assertTrue(repository.finishTranscriptReview("u1").isSuccess)
        val reloaded = CorrectionMemory(memoryDir)
        assertEquals(listOf("the"), reloaded.entries().map { it.replacement })
        assertNull(reloaded.entries().single().personId)
        assertTrue(reloaded.hints("Please send teh report", emptySet()).contains("the"))
        assertFalse("only approved vocabulary, not another note's excerpt, may enter the prompt",
            reloaded.hints("Please send teh report", emptySet()).contains("We need teh report."))
        assertEquals("[]", reloaded.hints("Put teh wrench in the toolbox", emptySet()))
        assertTrue(repository.delete("u1", alsoOnDevice = false).isSuccess)
        assertEquals(listOf("the"), CorrectionMemory(memoryDir).entries().map { it.replacement })
        assertFalse(File(memoryDir, "correction-memory.json").readText().contains("We need teh report."))
    }

    @Test fun labelOnlyManualEditLearnsButUnnamedBulkAcceptanceDoesNot() = runBlocking {
        notesDir = tmp.newFolder("label-notes")
        val memory = CorrectionMemory(tmp.newFolder("label-memory"))
        val base = reviewedNote().let { n -> n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(Speaker(0, "Sam", "not-confirmed", SpeakerIdentity.LABELED)),
        )) }
        NoteStore(notesDir).save(base)
        val repository = repo(memory)
        repository.load()
        assertTrue(repository.acceptAllCorrections("u1").isSuccess)
        assertTrue(repository.finishTranscriptReview("u1").isSuccess)
        assertTrue(memory.entries().isEmpty())
        assertTrue(repository.editTranscriptTurn("u1", 0, "We need their report.").isSuccess)
        assertTrue(repository.finishTranscriptReview("u1").isSuccess)
        assertTrue(memory.entries().isNotEmpty())
        assertTrue(memory.entries().all { it.personId == null })
    }

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var notesDir: File

    private fun repo(memory: CorrectionMemory? = null) = NotesRepositoryImpl(
        store = NoteStore(notesDir),
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
        correctionMemory = memory,
    )

    private fun reviewedNote(uid: String = "u1") = Note(
        uid = uid, origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
        title = null, tags = emptyList(), status = NoteStatus.READY, audioPath = null, error = null,
        transcript = Transcript(
            text = "We need the report.", rawText = "We need teh report.",
            words = listOf(Word("teh", 100, 200, 0)),
            segments = listOf(SpeakerSegment(0, 0, 1000, "We need the report.", "We need teh report.")),
            speakers = listOf(Speaker(0, "Sam", "p1", SpeakerIdentity.CONFIRMED)),
            asrModel = "t", diarizationModel = "t", processingMs = 1,
            review = TranscriptReview(
                approved = false,
                corrections = listOf(
                    TranscriptCorrection("c1", 0, 8, 11, "teh", "the", CorrectionDecision.PENDING),
                ),
            ),
        ),
    )

    private fun seed(uid: String = "u1"): Note = runBlocking {
        val note = reviewedNote(uid)
        NoteStore(notesDir).save(note)
        note
    }

    @Test fun reviewThenApprovalLearnsAndHintsTheNextNote() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val memory = CorrectionMemory(tmp.newFolder("memory"))
        seed()
        val repository = repo(memory)
        repository.load()

        // Explicitly approve the single correction, then finish review.
        assertTrue(repository.reviewCorrection("u1", "c1", accept = true).isSuccess)
        val decided = repository.find("u1")!!
        assertEquals(CorrectionDecision.ACCEPTED, decided.transcript!!.review!!.corrections.single().decision)
        assertFalse("deciding one correction is not review completion", decided.transcript!!.review!!.approved)
        assertTrue(repository.finishTranscriptReview("u1").isSuccess)

        val approved = repository.find("u1")!!
        assertTrue(approved.transcript!!.review!!.approved)
        assertEquals("We need the report.", approved.text())
        assertEquals(listOf("the"), memory.entries().map { it.replacement })
        assertTrue(memory.hints("We need the report.", setOf("p1")).contains("the"))
    }

    @Test fun bulkAcceptanceIsExcludedFromLearning() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val memory = CorrectionMemory(tmp.newFolder("memory"))
        seed()
        val repository = repo(memory)
        repository.load()

        repository.acceptAllCorrections("u1")
        repository.finishTranscriptReview("u1")
        assertTrue("bulk-accepted changes must not train the memory", memory.entries().isEmpty())
    }

    @Test fun manualEditIsLearnedAndMarksMetadataStale() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val memory = CorrectionMemory(tmp.newFolder("memory"))
        seed().let { runBlocking { NoteStore(notesDir).save(it.copy(summary = "Old summary")) } }
        val repository = repo(memory)
        repository.load()

        repository.editTranscriptTurn("u1", 0, "We need the report now.")
        val edited = repository.find("u1")!!
        assertTrue("an edited transcript invalidates old metadata", edited.summaryStale)
        assertTrue(edited.actionsStale)
        assertTrue(edited.titleProvisional)
        assertTrue(edited.transcript!!.review!!.corrections.any { it.decision == CorrectionDecision.MANUAL })

        repository.finishTranscriptReview("u1")
        assertTrue(memory.entries().isNotEmpty())
        assertTrue(memory.entries().all { it.replacement.isNotEmpty() })
    }

    @Test fun editingAfterApprovalRevokesItAndDoesNotRelearn() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val memory = CorrectionMemory(tmp.newFolder("memory"))
        seed()
        val repository = repo(memory)
        repository.load()
        repository.reviewCorrection("u1", "c1", accept = true)
        repository.finishTranscriptReview("u1")
        val learnedBefore = memory.entries().size

        repository.editTranscriptTurn("u1", 0, "We need the reports.")
        val after = repository.find("u1")!!
        assertFalse("a later edit must revoke approval", after.transcript!!.review!!.approved)
        // The revoked note is not learned again until the user approves it once more.
        memory.learn(after, repository.sourceKey(after))
        assertEquals(learnedBefore, memory.entries().size)
    }

    @Test fun deletingANoteKeepsLearnedVocabulary() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val memory = CorrectionMemory(tmp.newFolder("memory"))
        seed()
        val repository = repo(memory)
        repository.load()
        repository.reviewCorrection("u1", "c1", accept = true)
        repository.finishTranscriptReview("u1")
        assertEquals(listOf("the"), memory.entries().map { it.replacement })

        repository.delete("u1", alsoOnDevice = false)
        assertTrue(repository.find("u1") == null)
        // The learned vocabulary survives the note; its excerpt does not, but the entry stays usable.
        assertEquals(listOf("the"), memory.entries().map { it.replacement })
    }

    @Test fun longTranscriptKeepsRawTimingsAndBoundedCorrections() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val longRaw = (1..4000).joinToString(" ") { "teh word$it" }
        val longCorrected = longRaw.replace("teh", "the")
        val note = Note(
            uid = "long", origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
            title = null, tags = emptyList(), status = NoteStatus.READY, audioPath = null, error = null,
            transcript = Transcript(
                text = longCorrected, rawText = longRaw,
                words = List(4000) { Word("teh", it * 100L, it * 100L + 90, 0) },
                segments = listOf(SpeakerSegment(0, 0, 400_000, longCorrected, longRaw)),
                speakers = listOf(Speaker(0, "Sam", "p1", SpeakerIdentity.CONFIRMED)),
                asrModel = "t", diarizationModel = "t", processingMs = 1,
                review = TranscriptReview(corrections = app.notebuddy.core.llm.TranscriptReviewEditor.differences(
                    0, longRaw, longCorrected,
                ).map { it.copy(decision = CorrectionDecision.ACCEPTED) }),
            ),
        )
        runBlocking { NoteStore(notesDir).save(note) }
        val repository = repo(CorrectionMemory(tmp.newFolder("memory")))
        repository.load()

        val loaded = repository.find("long")!!
        assertEquals(longRaw, loaded.transcript!!.rawText)
        assertEquals(note.transcript!!.words, loaded.transcript!!.words)
        assertEquals(note.transcript!!.segments[0].rawText, loaded.transcript!!.segments[0].rawText)
        assertEquals(note.transcript!!.speakers, loaded.transcript!!.speakers)
    }

    @Test fun reviewEditDuringEnrichmentIsNotClobbered() = runBlocking {
        notesDir = tmp.newFolder("notes")
        seed()
        val repository = repo(CorrectionMemory(tmp.newFolder("memory")))
        repository.load()

        repository.beginEnrichment("u1")
        repository.editTranscriptTurn("u1", 0, "We need the report now.")
        val during = repository.find("u1")!!
        assertTrue("an edit during enrichment must be marked dirty for a later refresh", during.reviewDirty)

        // The queue finishing its run must not overwrite the newer edit.
        repository.endEnrichment("u1")
        val after = repository.find("u1")!!
        assertTrue(after.transcript!!.segments[0].text.contains("report now"))
    }

    @Test fun malformedCorrectionDoesNotPoisonFinishReviewOrLeakVocabulary() = runBlocking {
        notesDir = tmp.newFolder("notes")
        val memoryDir = tmp.newFolder("memory")
        val memory = CorrectionMemory(memoryDir)
        // One approved-range correction (valid) plus an out-of-range one an older build could have written.
        val raw = "We need teh report."
        val seeded = Note(
            uid = "u1", origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
            title = null, tags = emptyList(), status = NoteStatus.READY, audioPath = null, error = null,
            transcript = Transcript(
                text = "We need the report.", rawText = raw,
                words = listOf(Word("teh", 100, 200, 0)),
                segments = listOf(SpeakerSegment(0, 0, 1000, "We need the report.", raw)),
                speakers = listOf(Speaker(0, "Sam", "p1", SpeakerIdentity.CONFIRMED)),
                asrModel = "t", diarizationModel = "t", processingMs = 1,
                review = TranscriptReview(
                    approved = false,
                    corrections = listOf(
                        TranscriptCorrection("good", 0, 8, 11, "teh", "the", CorrectionDecision.ACCEPTED),
                        TranscriptCorrection("bad", 0, 440, 3, "teh", "the", CorrectionDecision.ACCEPTED),
                    ),
                ),
            ),
        )
        NoteStore(notesDir).save(seeded)
        val repository = repo(memory)
        repository.load()

        val result = repository.finishTranscriptReview("u1")
        assertTrue("a malformed correction must not fail an otherwise valid review", result.isSuccess)
        val after = repository.find("u1")!!
        assertTrue("the review is still approved", after.transcript!!.review!!.approved)
        assertEquals("approved wording is preserved", "We need the report.", after.transcript!!.text)
        assertEquals("raw wording is preserved", raw, after.transcript!!.rawText)
        assertEquals("row isolation: only the valid correction is learned", listOf("the"), memory.entries().map { it.replacement })
        assertEquals("a cold reload sees only the valid entry", listOf("the"), CorrectionMemory(memoryDir).entries().map { it.replacement })
    }

    private fun Note.text(): String = requireNotNull(transcript).text
}
