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
import app.notebuddy.core.util.Journal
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
 * Privacy and durability contracts for the correction memory, exercised on the SAME live instance (the
 * foreground review-then-delete path) rather than only across a restart.
 *
 * - F1/A8: deleting a note removes its transcript excerpts from BOTH the journal and the snapshot, and a
 *   later process start cannot resurrect them; the approved vocabulary entry survives.
 * - F2: evidence learned by the serving instance is immediately visible to its contextual gating, so
 *   unrelated hints stay empty on the same instance and after a reload.
 * - F6: the serialized hint carries only approved/confused vocabulary, never raw excerpts from other notes,
 *   while local contextual gating and person consent scope are preserved.
 * - Unicode: journal compaction is byte-accurate, so multi-byte records never leave a torn leading line.
 */
class CorrectionMemoryPrivacyDurabilityTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun memoryDir() = tmp.newFolder("memory")

    private fun note(
        decisions: List<CorrectionDecision>,
        identity: SpeakerIdentity = SpeakerIdentity.CONFIRMED,
        personId: String? = "p1",
        raw: String = "We need tehm report.",
        original: String = "tehm",
        replacement: String = "them",
    ): Note {
        val corrected = raw.replace(original, replacement)
        val start = raw.indexOf(original)
        val corrections = decisions.mapIndexed { i, d ->
            TranscriptCorrection("c$i", 0, start, start + original.length, original, replacement, d)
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

    @Test fun sameInstanceContextualGatingIsLiveAndUnrelatedHintsStayEmpty() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "Put teh wrench in the toolbox.", original = "teh", replacement = "the"), "phone:u2")

        assertTrue("a contextually matching hint is served", m.hints("Please send teh report", emptySet()).contains("the"))
        assertEquals("unrelated hints are empty immediately, not only after a restart",
            "[]", m.hints("The quarterly budget is ready", emptySet()))
        assertEquals("unrelated hints stay empty after a reload",
            "[]", CorrectionMemory(dir).hints("The quarterly budget is ready", emptySet()))
    }

    @Test fun deleteRemovesExcerptFromJournalAndSnapshotAndCannotResurrect() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        m.removeSource("phone:u1")

        assertFalse("excerpt is gone from the journal after an in-process delete",
            File(dir, "correction-memory.log").readText().contains("We need teh report."))
        assertFalse("excerpt is gone from the snapshot",
            File(dir, "correction-memory.json").readText().contains("We need teh report."))
        val restarted = CorrectionMemory(dir)
        assertFalse("deleted excerpt cannot resurrect after a restart",
            restarted.hints("Please send teh report", emptySet()).contains("We need teh report."))
        assertEquals("approved vocabulary survives the source deletion",
            listOf("the"), restarted.entries().map { it.replacement })
    }

    @Test fun personScopedDeleteAlsoRemovesItsJournalEvidence() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        m.removeSource("phone:u1")
        assertFalse("a confirmed-person excerpt is removed from the journal too",
            File(dir, "correction-memory.log").readText().contains("We need tehm report."))
        assertEquals("person-scoped vocabulary survives", listOf("them"),
            CorrectionMemory(dir).entries().map { it.replacement })
    }

    @Test fun serializedHintOmitsExcerptsButKeepsConsentScope() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        val hint = m.hints("Please send teh report", emptySet())
        assertTrue("hint carries the approved wording", hint.contains("\"approved\""))
        assertTrue("hint carries the heard wording", hint.contains("\"heard\""))
        assertFalse("hint does not ship a contexts field", hint.contains("contexts"))
        assertFalse("hint does not ship the raw other-note excerpt", hint.contains("We need teh report."))

        val personed = CorrectionMemory(tmp.newFolder("memory-personed"))
        personed.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u1")
        assertEquals("person-scoped hints stay closed to unidentified callers",
            "[]", personed.hints("We need them report.", emptySet()))
    }

    @Test fun journalCompactionIsByteAccurateForMultiByteRecords() {
        val dir = tmp.newFolder("unicode")
        val log = File(dir, "journal.log")
        val j = Journal(log)
        j.append("""{"n":"café"}""")
        val firstBytes = log.length()
        j.append("""{"n":"日本語のメモ"}""")
        j.append("""{"n":"naïve"}""")

        j.truncateLeading(firstBytes)
        val remaining = j.read()
        assertEquals("only the first record is dropped", 2, remaining.size)
        assertTrue("no torn leading fragment remains", remaining.all { it.startsWith("{") })
        assertTrue("the multi-byte neighbour is intact", remaining.any { it.contains("日本語のメモ") })
        assertTrue("the trailing record is intact", remaining.any { it.contains("naïve") })
    }

    @Test fun repeatedMultiByteSavesKeepTheStoreReadable() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "Café naïve résumé 日本語 teh1 report.", original = "teh1", replacement = "the1"), "phone:u1")
        for (i in 2..6) {
            m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
                raw = "Résumé naïve café 日本語 teh$i report.", original = "teh$i", replacement = "the$i"), "phone:u$i")
        }
        assertEquals("all multi-byte evidence survives repeated saves", 6, m.entries().size)
        assertTrue("a hint is still served", m.hints("Please send teh1 report", emptySet()).contains("the1"))
        assertEquals("a fresh instance replays to the same state", 6, CorrectionMemory(dir).entries().size)
    }
}
