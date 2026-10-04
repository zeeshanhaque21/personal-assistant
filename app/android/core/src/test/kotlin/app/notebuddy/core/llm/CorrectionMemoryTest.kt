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
 * only approved, individually-accepted or manual changes are learned; confirmed speakers scope private hints; bulk acceptance is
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

    /** A note whose single approved correction carries an arbitrary, possibly malformed, anchor range. */
    private fun malformed(
        start: Int,
        end: Int,
        original: String = "tehm",
        raw: String = "We need tehm report.",
        personId: String? = "p1",
    ): Note = Note(
        uid = "u1", origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
        title = null, tags = emptyList(), status = NoteStatus.READY, audioPath = null, error = null,
        transcript = Transcript(
            text = raw.replace("tehm", "them"), rawText = raw, words = emptyList(),
            segments = listOf(SpeakerSegment(0, 0, 1000, raw.replace("tehm", "them"), raw)),
            speakers = listOf(Speaker(0, "Sam", personId, SpeakerIdentity.CONFIRMED)),
            asrModel = "t", diarizationModel = "t", processingMs = 1,
            review = TranscriptReview(
                approved = true,
                corrections = listOf(TranscriptCorrection("c0", 0, start, end, original, "them", CorrectionDecision.ACCEPTED)),
                approvedText = raw.replace("tehm", "them"),
            ),
        ),
    )

    /** Writes a snapshot with hand-shaped rows, to exercise the read paths against a store this code did not write. */
    private fun writeSnapshot(dir: File, rows: String) {
        File(dir, "correction-memory.json").writeText("""{"version":1,"entries":[$rows]}""")
    }

    @Test fun farOffsetIsRejectedWithoutThrowingAndNeverLearns() = runBlocking {
        val dir = tmp.newFolder("memory")
        val m = CorrectionMemory(dir)
        // raw.length = 18; the reviewer's boundary is start > raw.length + 60 = 78.
        m.learn(malformed(start = 440, end = 3), "phone:u1")
        assertTrue("an out-of-range anchor must not learn anything", m.entries().isEmpty())
        // And it must not have been persisted or leaked through a later, unrelated save.
        m.learn(note(listOf(CorrectionDecision.ACCEPTED)), "phone:u2")
        assertEquals("only the valid correction is learned", listOf("them"), m.entries().map { it.replacement })
        assertEquals("cold reload sees only the valid entry", listOf("them"), CorrectionMemory(dir).entries().map { it.replacement })
    }

    @Test fun reversedZeroLengthAndOversizedRangesAreRejected() = runBlocking {
        val m = memory()
        // end < start, end == start with content, and end past the turn end are all malformed anchors.
        m.learn(malformed(start = 12, end = 8), "s1")
        m.learn(malformed(start = 8, end = 8), "s2")
        m.learn(malformed(start = 8, end = 999), "s3")
        assertTrue(m.entries().isEmpty())
    }

    @Test fun anchorThatDoesNotMatchRawIsRejected() = runBlocking {
        val m = memory()
        // In-range, but the raw slice is not the claimed original wording: refuse rather than learn a lie.
        m.learn(malformed(start = 0, end = 4, original = "tehm"), "s1")
        assertTrue(m.entries().isEmpty())
    }

    @Test fun validCorrectionStillLearnsWhenAnotherCorrectionIsMalformed() = runBlocking {
        val m = memory()
        val good = note(listOf(CorrectionDecision.ACCEPTED))
        val mixed = good.copy(transcript = good.transcript!!.copy(review = good.transcript!!.review!!.copy(
            corrections = good.transcript!!.review!!.corrections + TranscriptCorrection("bad", 0, 900, 3, "tehm", "them", CorrectionDecision.ACCEPTED),
        )))
        m.learn(mixed, "phone:u1")
        assertEquals("row isolation: the valid correction is still learned", listOf("them"), m.entries().map { it.replacement })
    }

    @Test fun missingOrBlankKeysAreSkippedNotThrownAcrossEveryReadPath() = runBlocking {
        val dir = tmp.newFolder("memory")
        // Valid rows bracketing damaged ones (missing original, blank replacement, wrong-typed original).
        val rows = """
            {"id":"a","original":"aleph","replacement":"alpha","personId":"","evidence":[]},
            {"id":"b","replacement":"no-original","personId":"","evidence":[]},
            {"id":"c","original":"gamma","replacement":"   ","personId":"","evidence":[]},
            {"id":"d","original":7,"replacement":"DELTA","personId":"","evidence":[]},
            {"id":"e","original":"epsilon","replacement":"EPSILON","personId":"","evidence":[]}
        """.trimIndent()
        writeSnapshot(dir, rows)
        val m = CorrectionMemory(dir)

        // The whole read path must degrade, not throw.
        val entries = m.entries()
        assertEquals("valid rows are preserved, damaged rows skipped", setOf("alpha", "EPSILON"), entries.map { it.replacement }.toSet())
        assertEquals("shared vocabulary without retained context must not become an ungated prompt hint",
            "[]", m.hints("aleph alpha EPSILON", setOf()))
        // edit and forget still reach the valid rows.
        val epsilon = entries.first { it.replacement == "EPSILON" }
        m.edit(epsilon.id, "EPSILON2")
        assertTrue(m.entries().any { it.replacement == "EPSILON2" })
        m.forget(epsilon.id)
        assertFalse(m.entries().any { it.id == epsilon.id })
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

    @Test fun unconfirmedSpeakerLearnsSharedNotPersonScopedVocabulary() = runBlocking {
        val m = memory()
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null), "phone:u1")
        assertEquals(1, m.entries().size)
        assertEquals(null, m.entries().single().personId)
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

    @Test fun mixedEntriesArraySkipsNonObjectAndKeepsValidNeighbour() = runBlocking {
        val dir = tmp.newFolder("memory")
        File(dir, "correction-memory.json").writeText("""{"version":1,"entries":["not-an-object",{"id":"valid","original":"aa","replacement":"bb","personId":"p1","evidence":[]}]}""")
        val m = CorrectionMemory(dir)
        assertEquals("the valid neighbour survives a non-object element", listOf("bb"), m.entries().map { it.replacement })
        assertTrue("hints reach the valid row", m.hints("aa", setOf("p1")).contains("bb"))
    }

    @Test fun unsupportedAndMalformedRootsDegradeWithoutThrowing() = runBlocking {
        // A version type anomaly, a future version, a missing entries key, a non-object root, a null root and
        // truncated bytes must all degrade honestly: no throw, and no fabricated vocabulary.
        val roots = listOf(
            """{"version":"abc","entries":[]}""",
            """{"version":2,"entries":[{"id":"v","original":"aa","replacement":"bb"}]}""",
            """{"version":1}""",
            """[{"id":"v","original":"aa","replacement":"bb"}]""",
            """null""",
            """{"version":1,"entries":[{"id":"v","original":"aa"""",
        )
        for ((i, root) in roots.withIndex()) {
            val dir = tmp.newFolder("memory$i")
            File(dir, "correction-memory.json").writeText(root)
            val m = CorrectionMemory(dir)
            assertTrue("root #$i must not throw", m.entries().isEmpty())
            assertFalse("root #$i must not fabricate a hint", m.hints("aa", setOf("p1")).contains("bb"))
        }
    }

    @Test fun aValidEmptyEntriesRootIsNotCorruption() = runBlocking {
        val dir = tmp.newFolder("memory")
        File(dir, "correction-memory.json").writeText("""{"version":1,"entries":[]}""")
        val m = CorrectionMemory(dir)
        assertTrue(m.entries().isEmpty())
        // A legitimate empty snapshot must not be quarantined as damaged.
        assertFalse(dir.listFiles()!!.any { it.name.startsWith("correction-memory.corrupt-") })
    }

    @Test fun damagedRootVocabularyIsQuarantinedWithoutExcerptsAndSurvivesALaterMutation() = runBlocking {
        val dir = tmp.newFolder("memory")
        val damaged = """{"version":"abc","entries":[{"id":"v","original":"aa","replacement":"bb","personId":"p1","evidence":[{"source":"phone:deleted","context":"private source excerpt"}]}]}"""
        File(dir, "correction-memory.json").writeText(damaged)
        val m = CorrectionMemory(dir)
        assertTrue(m.entries().isEmpty())
        // Recoverable vocabulary is retained, but private source excerpts are never quarantined intact.
        val quarantined = dir.listFiles()!!.filter { it.name.startsWith("correction-memory.corrupt-") }
        assertEquals(1, quarantined.size)
        val retained = quarantined.single().readText()
        val row = org.json.JSONObject(retained).getJSONArray("entries").getJSONObject(0)
        assertEquals("aa", row.getString("original"))
        assertEquals("bb", row.getString("replacement"))
        assertEquals("p1", row.getString("personId"))
        assertFalse(retained.contains("private source excerpt"))
        // A later legitimate mutation must not erase the recoverable vocabulary.
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u2")
        assertEquals("a later mutation keeps the sanitized quarantine", retained, quarantined.single().readText())
        // And no recovery is fabricated from an unparseable root.
        assertEquals(listOf("them"), CorrectionMemory(dir).entries().map { it.replacement })
    }

    @Test fun nonObjectPlaceholderIsNotRepersistedOnSave() = runBlocking {
        val dir = tmp.newFolder("memory")
        File(dir, "correction-memory.json").writeText("""{"version":1,"entries":["not-an-object",{"id":"valid","original":"aa","replacement":"bb","personId":"p1","evidence":[]}]}""")
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u2")
        val root = org.json.JSONObject(File(dir, "correction-memory.json").readText())
        val entries = root.getJSONArray("entries")
        val replacements = (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.optString("replacement") }
        assertEquals("only real rows are written back", setOf("bb", "them"), replacements.toSet())
    }

    @Test fun coercedVersionTypesAreRejectedNotAccepted() = runBlocking {
        // A Double, a stringified number and a boolean must not be coerced to version 1; each is corruption.
        for ((i, v) in listOf("1.0", "1.9", "\"1\"", "true").withIndex()) {
            val dir = tmp.newFolder("ver$i")
            File(dir, "correction-memory.json").writeText("""{"version":$v,"entries":[{"id":"v","original":"aa","replacement":"bb","personId":"p1"}]}""")
            val m = CorrectionMemory(dir)
            assertTrue("version=$v must not be accepted as 1", m.entries().isEmpty())
            assertTrue("version=$v must be quarantined",
                dir.listFiles()!!.any { it.name.startsWith("correction-memory.corrupt-") })
        }
        // An exact integer 1 is still accepted normally.
        val ok = tmp.newFolder("verOk")
        File(ok, "correction-memory.json").writeText("""{"version":1,"entries":[{"id":"v","original":"aa","replacement":"bb","personId":"p1"}]}""")
        assertEquals(listOf("bb"), CorrectionMemory(ok).entries().map { it.replacement })
    }

    @Test fun wrongTypedRowFieldsAreNeverLaunderedIntoRules() = runBlocking {
        val dir = tmp.newFolder("typed")
        File(dir, "correction-memory.json").writeText("""{"version":1,"entries":[{"id":true,"original":7,"replacement":"them","personId":"p1","evidence":[]},{"id":"ok","original":"aa","replacement":"bb","personId":"p1","evidence":[]}]}""")
        val m = CorrectionMemory(dir)
        assertEquals("only the real string row is usable", listOf("bb"), m.entries().map { it.replacement })
        assertFalse("a coerced hint must not be emitted", m.hints("7 them aa bb", setOf("p1")).contains("them"))
    }

    @Test fun journalReplayRejectsWrongTypedFields() = runBlocking {
        val dir = tmp.newFolder("jtyped")
        File(dir, "correction-memory.json").writeText("""{"version":1,"entries":[{"id":"ok","original":"aa","replacement":"bb","personId":"p1","evidence":[]}]}""")
        File(dir, "correction-memory.log").writeText("""{"op":"edit","id":"ok","replacement":7}""" + "\n" + """{"op":"forget","id":true}""" + "\n")
        val entries = CorrectionMemory(dir).entries()
        assertEquals("a numeric replacement in the journal is not applied", listOf("bb"), entries.map { it.replacement })
    }

    @Test fun presentButWrongTypedEntriesRootIsPreservedNotErased() = runBlocking {
        for ((i, v) in listOf("\"oops\"", "{\"x\":1}", "5", "null").withIndex()) {
            val dir = tmp.newFolder("entries$i")
            val raw = """{"version":1,"entries":$v,"secret":"keep-me"}"""
            File(dir, "correction-memory.json").writeText(raw)
            val m = CorrectionMemory(dir)
            assertTrue("wrong-typed entries must yield no rows", m.entries().isEmpty())
            val quarantined = dir.listFiles()!!.filter { it.name.startsWith("correction-memory.corrupt-") }
            assertEquals("wrong-typed entries root must be quarantined", 1, quarantined.size)
            val retained = quarantined.single().readText()
            val recovered = org.json.JSONObject(retained)
            assertEquals("non-excerpt metadata survives sanitization", "keep-me", recovered.getString("secret"))
            assertEquals("wrong-typed entries value remains recoverable",
                org.json.JSONObject(raw).get("entries").toString(), recovered.get("entries").toString())
            // A later mutation must not erase the preserved original.
            m.learn(note(listOf(CorrectionDecision.MANUAL)), "phone:u2")
            assertEquals("sanitized recovery survives a later mutation", retained, quarantined.single().readText())
        }
    }

    @Test fun absentEntriesIsAPermittedValidEmptySnapshot() = runBlocking {
        val dir = tmp.newFolder("absent")
        File(dir, "correction-memory.json").writeText("""{"version":1}""")
        val m = CorrectionMemory(dir)
        assertTrue(m.entries().isEmpty())
        // A valid integer version with no entries key is not corruption and must not be quarantined.
        assertFalse(dir.listFiles()!!.any { it.name.startsWith("correction-memory.corrupt-") })
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)
}
