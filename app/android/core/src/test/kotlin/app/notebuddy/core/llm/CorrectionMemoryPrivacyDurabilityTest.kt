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
        uid: String = "u1",
    ): Note {
        val corrected = raw.replace(original, replacement)
        val start = raw.indexOf(original)
        val corrections = decisions.mapIndexed { i, d ->
            TranscriptCorrection("c$i", 0, start, start + original.length, original, replacement, d)
        }
        return Note(
            uid = uid, origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1), durationMs = 1,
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

    /**
     * M1: the journal `evidence` record is self-contained. A crash between the two halves of `save` (snapshot
     * written, journal not yet truncated) leaves a journal-only tail. Replay must still reconstruct the row, so
     * a later delete can strip the orphan excerpt from the journal too.
     */
    @Test fun journalOnlyEvidenceReplaysToARowAndDeleteReachesIt() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        // Simulate the crash residue: no snapshot, the journal is the only evidence.
        File(dir, "correction-memory.json").delete()
        val replay = CorrectionMemory(dir)
        assertTrue("journal-only replay reconstructs the learned row",
            replay.entries().any { it.replacement == "the" })
        replay.removeSource("phone:u1")
        assertFalse("the orphan raw excerpt is gone from the journal after delete",
            File(dir, "correction-memory.log").readText().contains("We need teh report."))
    }

    /**
     * M2: a queued enrichment can finish after the note was deleted. That late `learn` for the same source must
     * not re-add the excerpt, in this process or after a restart, while the approved vocabulary is retained.
     */
    @Test fun lateLearnForADeletedSourceCannotReAddEvidence() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        m.removeSource("phone:u1")
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        assertFalse("no raw evidence is written for a deleted source",
            File(dir, "correction-memory.log").readText().contains("We need teh report."))
        val replayed = CorrectionMemory(dir)
        assertFalse("the deleted excerpt stays absent after a restart",
            replayed.hints("Please send teh report", emptySet()).contains("We need teh report."))
        assertEquals("approved vocabulary survives the late learn", listOf("the"),
            replayed.entries().map { it.replacement })
    }

    /**
     * Privacy: a damaged snapshot is preserved aside for recovery, but the quarantined copy must not retain a
     * deleted source's raw transcript excerpt. The approved vocabulary stays recoverable.
     */
    @Test fun quarantinedSnapshotKeepsNoRawExcerpt() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        m.removeSource("phone:u1")
        // A real damaged snapshot is valid JSON with a bad version; it still carries the excerpt context.
        File(dir, "correction-memory.json").writeText(
            """{"version":99,"entries":[{"id":"r","original":"teh","replacement":"the","personId":"","evidence":[{"source":"phone:u1","context":"We need teh report."}]}]}""")
        CorrectionMemory(dir).entries()
        val quarantined = dir.listFiles().orEmpty().filter { it.name.contains("corrupt") }
        assertTrue("a quarantined copy exists", quarantined.isNotEmpty())
        assertFalse("the quarantined copy has no raw excerpt",
            quarantined.any { it.readText().contains("We need teh report.") })
        val canonical = File(dir, "correction-memory.json")
        assertTrue("the canonical snapshot no longer holds the excerpt",
            !canonical.isFile || !canonical.readText().contains("We need teh report."))
    }

    /** An unparseable snapshot has its context values blanked before it is preserved aside. */
    @Test fun quarantinedUnparseableSnapshotBlanksContexts() = runBlocking {
        val dir = memoryDir()
        File(dir, "correction-memory.json").writeText("""{ not json "context":"We need teh report." """)
        CorrectionMemory(dir).entries()
        val quarantined = dir.listFiles().orEmpty().filter { it.name.contains("corrupt") }
        assertTrue("a quarantined copy exists", quarantined.isNotEmpty())
        assertFalse("no raw excerpt survives in the quarantined copy",
            quarantined.any { it.readText().contains("We need teh report.") })
    }

    /**
     * Shared hints must not become ungated. Once the only source is deleted the shared row has no context to
     * match, so an unrelated query returns no hint rather than an arbitrary global substitute. A person-scoped
     * row is still served to its confirmed person.
     */
    @Test fun sharedHintIsNotPromotedWhenItsOnlySourceIsDeleted() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        m.removeSource("phone:u1")
        assertEquals("no ungated shared hint after the source is removed",
            "[]", m.hints("The quarterly budget is ready", emptySet()))
        assertEquals("still no ungated hint after a restart",
            "[]", CorrectionMemory(dir).hints("The quarterly budget is ready", emptySet()))
    }

    /** A torn journal tail must not merge into the next appended record. */
    @Test fun tornJournalTailDoesNotMergeWithTheNextRecord() {
        val dir = tmp.newFolder("torn")
        val log = File(dir, "journal.log")
        log.writeText("""{"op":"evidence","id":"a"}""") // no trailing newline: a kill mid-write
        val j = Journal(log)
        j.append("""{"op":"forget","id":"a"}""")
        assertEquals("the torn tail and the new record stay separate", 2, j.read().size)
        assertEquals("the first record is readable on its own", """{"op":"evidence","id":"a"}""", j.read().first())
    }

    /** A cut landing inside a multi-byte record must not surface a torn leading fragment. */
    @Test fun midRecordByteTruncationLeavesNoTornFragment() {
        val dir = tmp.newFolder("midcut")
        val log = File(dir, "journal.log")
        val j = Journal(log)
        j.append("""{"n":"日本語のメモ"}""")
        j.append("""{"n":"naïve"}""")
        j.truncateLeading(6) // inside the first record's multi-byte sequence
        val remaining = j.read()
        assertTrue("no torn leading fragment remains", remaining.all { it.startsWith("{") })
        assertTrue("the surviving record is intact", remaining.any { it.contains("naïve") })
    }

    /**
     * R2: a deletion is durable in the snapshot as well as the journal. A later unrelated write truncates the
     * journal; without the snapshot copy the tombstone would be lost and a late learn for the deleted source
     * would re-add its excerpt. The tombstone must survive an unrelated save and a restart, and a late learn for
     * that source must leave no excerpt in any file while the approved vocabulary stays retained.
     */
    @Test fun deletedSourceTombstoneSurvivesUnrelatedSaveAndRestart() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        m.removeSource("phone:u1")
        // An unrelated learn saves and truncates the journal, which must not lose the tombstone.
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "Budget xyz ready.", original = "xyz", replacement = "budget"), "phone:u9")
        val replayed = CorrectionMemory(dir)
        // A late learn for the deleted source must not write its excerpt back.
        replayed.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        val files = dir.listFiles().orEmpty().joinToString("\n") { it.readText() }
        assertFalse("the deleted excerpt is gone from every file after a restart + late learn",
            files.contains("We need teh report."))
        assertTrue("approved vocabulary stays retained",
            replayed.entries().any { it.replacement == "the" })
    }

    /**
     * R1: a crash between the snapshot write and the journal truncation can leave the snapshot carrying evidence
     * for a source the journal has already tombstoned. On restart the excerpt must be stripped from EVERY row
     * (including a row only reconstructed from a self-contained journal line) and the on-disk snapshot must be
     * rewritten so no raw excerpt survives in any file.
     */
    @Test fun crashResidueLeavesNoRawExcerptInAnyFile() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        val snapBefore = File(dir, "correction-memory.json").readText()
        val logBefore = File(dir, "correction-memory.log").readText()
        m.removeSource("phone:u1")
        val logAfterDelete = File(dir, "correction-memory.log").readText()
        // Reconstruct the window with REAL captured bytes: snapshot written before the delete, journal carrying
        // the evidence line plus the tombstone.
        File(dir, "correction-memory.json").writeText(snapBefore)
        File(dir, "correction-memory.log").writeText(logBefore + logAfterDelete)
        val replayed = CorrectionMemory(dir)
        replayed.entries()
        val files = dir.listFiles().orEmpty().joinToString("\n") { it.readText() }
        assertFalse("no raw excerpt in any file after the crash-residue restart",
            files.contains("We need teh report."))
        assertTrue("approved vocabulary stays retained",
            replayed.entries().any { it.replacement == "the" })
    }

    /**
     * R3: the quarantine scrub must remove excerpts in every JSON shape, not only `entries[].evidence`. An
     * `entries` object, an excerpt nested deeper than `entries`, and an unparseable document whose excerpt lives
     * in a `"context":"..."` string must all come out of the quarantined copy without the raw transcript text.
     */
    @Test fun quarantineScrubRemovesExcerptsInEveryJsonShape() = runBlocking {
        // entries is an OBJECT, not an array: the shape the old scrub returned unchanged.
        val objDir = tmp.newFolder("scrape-obj")
        File(objDir, "correction-memory.json").writeText(
            """{"version":1,"entries":{"u1":{"id":"u1","original":"teh","replacement":"the","evidence":[{"source":"phone:u1","context":"We need teh report."}]}}}""")
        CorrectionMemory(objDir).entries()
        assertFalse("no excerpt in the quarantine for an entries-object shape",
            objDir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })

        // The excerpt buried below entries in an unknown shape.
        val nestedDir = tmp.newFolder("scrape-nested")
        File(nestedDir, "correction-memory.json").writeText(
            """{"version":7,"meta":{"note":{"context":"We need teh report."}}}""")
        CorrectionMemory(nestedDir).entries()
        assertFalse("no excerpt in the quarantine for a nested shape",
            nestedDir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })

        // Unparseable bytes: the excerpt still lives in a `"context":"..."` string.
        val badDir = tmp.newFolder("scrape-unparse")
        File(badDir, "correction-memory.json").writeText("""{"version":1,"entry":{"context":"We need teh report.","id":"u1"}""")
        CorrectionMemory(badDir).entries()
        assertFalse("no excerpt in the quarantine for an unparseable snapshot",
            badDir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
    }

    /**
     * R4: an edit changes the approved wording only. It must not clear the contextual evidence, or a shared row
     * would become an ungated global substitute. After the edit the row stays served only where its stored
     * context overlaps, and text that merely contains the confused token is not served.
     */
    @Test fun editKeepsContextualGatingOnASharedRow() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        val id = m.entries().first { it.original == "teh" }.id
        m.edit(id, "the")
        val reloaded = CorrectionMemory(dir)
        val contextMatch = reloaded.hints("Please send teh report", emptySet())
        assertTrue("the edited shared row is still served where its context appears",
            contextMatch.contains("\"heard\":\"teh\"") && contextMatch.contains("\"approved\":\"the\""))
        assertFalse("the served hint carries no raw excerpt",
            contextMatch.contains("We need teh report."))
        assertEquals("the edited shared row is not served for token-only unrelated text",
            "[]", reloaded.hints("teh", emptySet()))
        assertTrue("the edited wording stays inspectable",
            reloaded.entries().any { it.replacement == "the" })
    }

    /**
     * N1: a crash between the snapshot write and the journal truncation can leave a journal line holding the raw
     * excerpt of a source the snapshot already tombstoned. Opening the store must strip that excerpt from the
     * journal file on disk, not merely skip it in memory, and a second open must be stable.
     */
    @Test fun openingACrashResidueScrubsTheJournalOnDisk() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        val snapBefore = File(dir, "correction-memory.json").readText()
        val logBefore = File(dir, "correction-memory.log").readText()
        m.removeSource("phone:u1")
        val tombstone = File(dir, "correction-memory.log").readText().lines().first { it.contains("tombstone") }
        // save->truncate residue: the snapshot already carries the tombstone; the journal keeps the evidence line.
        val victim = tmp.newFolder("n1")
        File(victim, "correction-memory.json").writeText(File(dir, "correction-memory.json").readText())
        File(victim, "correction-memory.log").writeText(logBefore.trimEnd() + "\n" + tombstone + "\n")
        CorrectionMemory(victim).entries()
        assertFalse("the journal excerpt is gone from disk after merely opening the residue",
            victim.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
        // The append->save residue variant: the snapshot predates the delete.
        val victim2 = tmp.newFolder("n1b")
        File(victim2, "correction-memory.json").writeText(snapBefore)
        File(victim2, "correction-memory.log").writeText(logBefore.trimEnd() + "\n" + tombstone + "\n")
        CorrectionMemory(victim2).entries()
        assertFalse("the snapshot excerpt is gone from disk after opening the append->save residue",
            victim2.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
        // Second open must be stable and still clean.
        CorrectionMemory(victim).entries()
        assertFalse("a second open keeps the journal clean",
            victim.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
    }

    /**
     * N2: the fallback redaction must blank excerpts even when the JSON is torn mid-string, mid-escape or right
     * after the key colon, and when the excerpt sits in an evidence array without a context key.
     */
    @Test fun unparseableRedactionHandlesTornAndEscapedExcerpts() = runBlocking {
        val cases = mapOf(
            "torn mid-excerpt" to """{"version":1,"entries":[{"evidence":[{"context":"We need teh rep""",
            "torn after escape" to """{"version":1,"entries":[{"evidence":[{"context":"We need \"teh\" rep""",
            "torn after colon" to """{"version":1,"entries":[{"evidence":[{"context":"Quarterly numbers""",
            "escape + whitespace" to "{\"version\":1,\"entries\":[{\"evidence\":[{\"context\"\n :\n \"He said \\\"teh\\\" caf\\u00e9 C:\\\\temp end\"}",
            "evidence without context" to """{"version":1,"entries":[{"evidence":["We need teh report."""",
        )
        for ((label, content) in cases) {
            val dir = tmp.newFolder("n2-${label.hashCode().toString().takeLast(6)}")
            File(dir, "correction-memory.json").writeText(content)
            CorrectionMemory(dir).entries() // must not throw
            assertFalse("$label: no raw excerpt survives on disk",
                dir.listFiles().orEmpty().any { it.readText().contains("We need teh rep") || it.readText().contains("Quarterly numbers") || it.readText().contains("He said") })
        }
    }

    /**
     * N3: a long malformed excerpt (400 KB, far above any recursion or nested-group limit) must be redacted
     * without a StackOverflowError. The iterative scanner is linear and depth-bounded.
     */
    @Test fun longMalformedExcerptRedactsWithoutStackOverflow() = runBlocking {
        val big = "x".repeat(400_000)
        for (content in listOf(
            """{"version":1,"entries":[{"evidence":[{"context":"We need teh report $big""",
            """{"version":1,"entries":[{"evidence":[{"context":"We need teh report $big"}]}]""",
        )) {
            val dir = tmp.newFolder("n3-${System.nanoTime()}")
            File(dir, "correction-memory.json").writeText(content)
            CorrectionMemory(dir).entries() // a StackOverflowError would fail the test
            assertFalse("the long malformed excerpt is gone from disk",
                dir.listFiles().orEmpty().any { it.readText().contains("We need teh report") })
        }
    }

    /**
     * T1g: an unsupported-version snapshot still carries valid deleted-source keys. Those keys must be retained
     * independently of the incompatible entries, so a late learn for the deleted source cannot re-add its excerpt.
     */
    @Test fun unsupportedVersionSnapshotRetainsTombstonesForLateLearn() = runBlocking {
        val dir = memoryDir()
        File(dir, "correction-memory.json")
            .writeText("""{"version":2,"entries":[],"deletedSources":["phone:u1"]}""")
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        assertFalse("a late learn for the tombstoned source leaves no excerpt anywhere",
            dir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
    }

    /**
     * T1e: a malformed, non-array `deletedSources` must not silently lose every deletion. A bare string is
     * recovered as one tombstone so a late learn for that source is still refused.
     */
    @Test fun malformedDeletedSourcesStringStillRefusesLateLearn() = runBlocking {
        val dir = memoryDir()
        val m = CorrectionMemory(dir)
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "Send adn memo.", original = "adn", replacement = "and"), "phone:u7")
        // Rewrite the tombstone list as a bare string key (the malformed shape).
        val text = File(dir, "correction-memory.json").readText()
            .replace("\"deletedSources\":[]", "\"deletedSources\":\"phone:u1\"")
        File(dir, "correction-memory.json").writeText(text)
        val reloaded = CorrectionMemory(dir)
        reloaded.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        assertFalse("the bare-string tombstone still refuses the late learn",
            dir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
    }

    /**
     * Round-5 M1/P1-P3: a damaged quote before the private key must not desynchronize redaction. The old
     * scanner treated a value as a key depending on quote parity, so a missing or stray quote earlier in the
     * document moved the `context` key out of alignment and the excerpt passed through. The unparseable file
     * now gets a content-free quarantine instead, so no excerpt can survive regardless of quote parity.
     */
    @Test fun damagedQuoteBeforeThePrivateKeyStillLeavesNoExcerpt() = runBlocking {
        val excerpt = "We need teh report."
        val shapes = listOf(
            "missing closing quote on an earlier value" to "{\"version\":1,\"entries\":[{\"id\":\"x\",\"original\":\"teh,\"replacement\":\"the\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$excerpt\"}]}]}",
            "stray extra quote inside an earlier value" to "{\"version\":1,\"entries\":[{\"id\":\"x\",\"original\":\"te\"h\",\"replacement\":\"the\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$excerpt\"}]}]}",
            "stray quote before the evidence key" to "{\"version\":1,\"entries\":[{\"id\":\"x\",\"original\":\"teh\",\"replacement\":\"the\"\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$excerpt\"}]}]}",
        )
        for ((i, shape) in shapes.withIndex()) {
            val dir = tmp.newFolder("damaged-quote-$i")
            File(dir, "correction-memory.json").writeText(shape.second)
            CorrectionMemory(dir).entries()
            assertFalse("${shape.first}: no raw excerpt survives on disk",
                dir.listFiles().orEmpty().any { it.readText().contains(excerpt) })
        }
    }

    /**
     * Round-5 M2/TB2: tombstones recovered from an unsupported-version snapshot must become durable on load,
     * so a restart with NO intervening mutation still refuses a late learn for the deleted source.
     */
    @Test fun recoveredTombstonesSurviveRestartWithoutAnyMutation() = runBlocking {
        val dir = memoryDir()
        File(dir, "correction-memory.json").writeText(
            "{\"version\":2,\"entries\":[],\"deletedSources\":[\"phone:u1\",\"phone:u2\"]}")
        CorrectionMemory(dir).entries() // first open recovers the tombstones and owes a durable rewrite
        // A brand-new instance, no mutation in between: the recovered tombstones must already be durable.
        val afterRestart = CorrectionMemory(dir)
        afterRestart.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN,
            personId = null, raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        assertFalse("the deleted source's excerpt never returns after a mutation-free restart",
            dir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
    }

    /**
     * Round-5 M3/TB4: a malformed `deletedSources` (a number, object or boolean) carries no trustworthy key,
     * so the store cannot know which sources were deleted. Learning must be refused, not silently accepted,
     * and the refusal must survive a restart through a persisted content-free marker.
     */
    @Test fun malformedDeletedSourcesValueRefusesLearningAndStaysBlocked() = runBlocking {
        for ((i, value) in listOf("5", "{\"phone:u1\":true}", "true").withIndex()) {
            val dir = tmp.newFolder("malformed-ds-$i")
            File(dir, "correction-memory.json").writeText(
                "{\"version\":1,\"entries\":[],\"deletedSources\":$value}")
            val m = CorrectionMemory(dir)
            m.entries()
            m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
                raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
            assertFalse("a malformed tombstone value ($value) refuses the late learn",
                dir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
            // A second instance must still refuse: the block is persisted, not an in-memory flag.
            val reloaded = CorrectionMemory(dir)
            reloaded.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN,
                personId = null, raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
            assertFalse("the refusal survives a restart for a malformed tombstone value ($value)",
                dir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
        }
    }

    /**
     * Round-5 TB6: an unparseable snapshot that may have carried tombstones is a genuinely unrecoverable case;
     * the store is blocked so a late learn cannot re-add a deleted excerpt, and no original bytes survive.
     */
    @Test fun unparseableSnapshotCarryingTombstonesRefusesLearning() = runBlocking {
        val dir = memoryDir()
        File(dir, "correction-memory.json").writeText(
            "{\"version\":1,\"entries\":[{\"id\":\"i1\"},\"deletedSources\":[\"phone:u1\"]")
        val m = CorrectionMemory(dir)
        m.entries()
        m.learn(note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = "We need teh report.", original = "teh", replacement = "the"), "phone:u1")
        assertFalse("an unparseable snapshot blocks a late learn for its deleted source",
            dir.listFiles().orEmpty().any { it.readText().contains("We need teh report.") })
    }

    /**
     * Round-5 policy: an unparseable snapshot is quarantined with a FIXED content-free diagnostic. No original
     * bytes, excerpts or guessed vocabulary are retained. This is the accepted, documented trade-off for bytes
     * that cannot be parsed: a damaged blob cannot be trusted to yield the user's real rules, and keeping it
     * would risk retaining transcript text. A parseable document is still scrubbed in place and keeps its
     * vocabulary (see the other quarantine tests).
     */
    @Test fun unparseableQuarantineIsContentFree() = runBlocking {
        val dir = memoryDir()
        val secret = "We need teh report."
        File(dir, "correction-memory.json").writeText(
            "{\"version\":1,\"entries\":[{\"id\":\"i1\",\"original\":\"teh\",\"replacement\":\"the\"," +
                "\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$secret\"}]},{\"id\":\"i2\",\"original\":\"adn\"")
        CorrectionMemory(dir).entries()
        val all = dir.listFiles().orEmpty().joinToString("\n") { it.readText() }
        assertFalse("the unparseable quarantine keeps no excerpt", all.contains(secret))
        assertFalse("the unparseable quarantine does not fabricate the damaged vocabulary", all.contains("adn"))
    }

    private fun allBytes(dir: File) = dir.walkTopDown().filter { it.isFile }
        .joinToString("\n") { it.readText() + "\n" + it.readText(Charsets.ISO_8859_1) }

    /** A note whose raw text is [secret] with the manual correction `teh` -> `the`. */
    private fun secretNote(secret: String = "We need teh report.", uid: String = "u1") =
        note(listOf(CorrectionDecision.MANUAL), identity = SpeakerIdentity.UNKNOWN, personId = null,
            raw = secret, original = "teh", replacement = "the", uid = uid)

    /**
     * Round-6 N1: a blocked store still owes the operator deletion cleanup. `removeSource` must forget the
     * source and scrub its excerpt from EVERY file, including a quarantined journal, without lifting the block.
     * Adoption and deletion are separate authorities: learning stays refused, deletion still works.
     */
    @Test fun deleteWhileBlockedScrubsEveryFileIncludingQuarantine() = runBlocking {
        val secret = "We need teh report."
        // Malformed deletion metadata beside live rows: still contaminated, so it must be quarantined.
        for (damage in listOf<(String) -> String>(
            { s -> org.json.JSONObject(s).put("deletedSources", 5).toString() },
            { s -> s.dropLast(7) },
        )) {
            val dir = tmp.newFolder("blocked-delete-${System.nanoTime()}")
            val m = CorrectionMemory(dir)
            m.learn(secretNote(secret), "phone:u1")
            assertTrue("precondition: the journal held the raw excerpt", allBytes(dir).contains(secret))
            File(dir, "correction-memory.json").writeText(damage(File(dir, "correction-memory.json").readText()))
            val blocked = CorrectionMemory(dir)
            blocked.entries()
            blocked.removeSource("phone:u1")
            assertFalse("deleting while blocked removes the excerpt from EVERY file", allBytes(dir).contains(secret))
            // The block must not have been lifted by the cleanup.
            val again = CorrectionMemory(dir)
            again.learn(secretNote(secret), "phone:u1")
            assertFalse("the cleanup did not re-enable learning", allBytes(dir).contains(secret))
        }
    }

    /**
     * Round-6 N2: the blocked marker is presence-typed. A damaged marker (`1`, `"yes"`, an object or an array)
     * must block, not be coerced to false by `optBoolean`. Only boolean `false` and JSON `null` leave the store
     * unblocked. The refusal must survive a restart.
     */
    @Test fun damagedBlockedMarkerStillBlocksAcrossRestart() = runBlocking {
        val secret = "We need teh report."
        for (marker in listOf("1", "\"yes\"", "\"TRUE\"", "{}", "[true]", "true")) {
            val dir = tmp.newFolder("marker-${System.nanoTime()}")
            File(dir, "correction-memory.json").writeText(
                "{\"version\":1,\"entries\":[],\"deletedSources\":[],\"recoveryBlocked\":$marker}")
            val m = CorrectionMemory(dir)
            m.entries()
            m.learn(secretNote(secret), "phone:probe")
            assertFalse("a present marker ($marker) refuses learning", allBytes(dir).contains(secret))
            val reloaded = CorrectionMemory(dir)
            reloaded.learn(secretNote(secret), "phone:probe")
            assertFalse("the refusal survives a restart for marker ($marker)", allBytes(dir).contains(secret))
        }
    }

    /**
     * Round-6 N3: a canonical blocked store is a stable terminal state. Re-opening it must not quarantine or
     * rewrite anything, so the file count is constant across many opens (the runaway-growth defect) and the
     * live snapshot bytes are unchanged.
     */
    @Test fun canonicalBlockedStoreReopenIsANoOp() = runBlocking {
        val dir = memoryDir()
        File(dir, "correction-memory.json").writeText(
            "{\"version\":1,\"entries\":[],\"deletedSources\":[],\"recoveryBlocked\":true}")
        CorrectionMemory(dir).entries()
        val after = dir.listFiles().orEmpty().map { it.name }.sorted()
        val bytes = File(dir, "correction-memory.json").readBytes()
        for (i in 1..8) CorrectionMemory(dir).entries()
        assertEquals("re-opening a canonical blocked store creates no new files",
            after, dir.listFiles().orEmpty().map { it.name }.sorted())
        assertTrue("the live snapshot is unchanged across re-opens",
            File(dir, "correction-memory.json").readBytes().contentEquals(bytes))
    }

    /**
     * Round-6 N4: the blocked transition replaces the live snapshot atomically with the durable content-free
     * blocked document. The excerpt never survives on a restart with no mutation, and the store is blocked from
     * the first open.
     */
    @Test fun blockedTransitionIsDurableAndContentFree() = runBlocking {
        val dir = memoryDir()
        val secret = "We need teh report."
        File(dir, "correction-memory.json").writeText(
            "{\"version\":1,\"entries\":[{\"id\":\"i1\",\"original\":\"teh\",\"replacement\":\"the\"," +
                "\"personId\":\"\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$secret\"}]}]," +
                "\"deletedSources\":7}")
        val m = CorrectionMemory(dir)
        m.entries()
        val snap = File(dir, "correction-memory.json").readText()
        assertTrue("the live snapshot carries the content-free blocked marker", snap.contains("\"recoveryBlocked\":true"))
        assertFalse("the live snapshot carries no excerpt", snap.contains(secret))
        assertFalse("no file anywhere carries the excerpt", allBytes(dir).contains(secret))
        // Restart with no mutation: still blocked, still clean.
        val reloaded = CorrectionMemory(dir)
        reloaded.entries()
        reloaded.learn(secretNote(secret), "phone:u1")
        assertFalse("the block and the scrub survive a mutation-free restart", allBytes(dir).contains(secret))
    }

    /**
     * Round-6 end to end: learn a real note, damage the snapshot, open (transition to blocked), delete the note
     * while blocked, restart. The excerpt must be gone from every file at every step, the deletion must be
     * durable, and learning must stay refused.
     */
    @Test fun learnDamageOpenDeleteRestartEndToEnd() = runBlocking {
        val dir = memoryDir()
        val secret = "We need teh report."
        val seeded = CorrectionMemory(dir)
        seeded.learn(secretNote(secret), "phone:u1")
        assertTrue("learn seeded the journal excerpt", allBytes(dir).contains(secret))
        File(dir, "correction-memory.json").writeText(
            org.json.JSONObject(File(dir, "correction-memory.json").readText()).put("deletedSources", 9).toString())
        val blocked = CorrectionMemory(dir)
        blocked.entries()
        assertFalse("the transition scrubbed the excerpt", allBytes(dir).contains(secret))
        blocked.removeSource("phone:u1")
        assertFalse("delete while blocked scrubbed every file", allBytes(dir).contains(secret))
        val restarted = CorrectionMemory(dir)
        restarted.entries()
        restarted.learn(secretNote(secret), "phone:u1")
        assertFalse("a mutation-free restart still refuses the late learn", allBytes(dir).contains(secret))
    }

    /**
     * Round-7 N4: the blocked transition must not unlink the damaged original before a durable replacement
     * exists. A pre-existing NON-EMPTY directory at the atomic-write temp path (`correction-memory.json.tmp`)
     * makes `writeTextAtomic` throw, so the blocked document cannot be written. The original must survive byte
     * for byte, and once the fault is cleared a reopen must re-read it and STILL refuse learning: the excerpt
     * must never be replayed back in. This fails on the round-5 baseline, which unlinked the original inside
     * `quarantineSnapshot` before the blocked write, leaving a fresh unblocked store.
     */
    @Test fun blockedWriteFailureKeepsOriginalAndStaysRefused() = runBlocking {
        val dir = memoryDir()
        val secret = "We need teh report."
        File(dir, "correction-memory.json").writeText(
            "{\"version\":1,\"entries\":[{\"id\":\"i1\",\"original\":\"teh\",\"replacement\":\"the\"," +
                "\"personId\":\"\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$secret\"}]}]," +
                "\"deletedSources\":5}")
        val originalBytes = File(dir, "correction-memory.json").readBytes()
        // Fault: the atomic-write temp path is a non-empty directory, so the rename/copy cannot land.
        val blocker = File(dir, "correction-memory.json.tmp")
        blocker.mkdirs()
        File(blocker, "x").writeText("x")
        val m = CorrectionMemory(dir)
        runCatching { m.entries() }
        assertTrue("the damaged original is not unlinked before the blocked document is durable",
            File(dir, "correction-memory.json").isFile)
        assertTrue("the original is byte-for-byte intact",
            File(dir, "correction-memory.json").readBytes().contentEquals(originalBytes))
        // Clear the fault and reopen: the store must re-read the original, re-block, and refuse learning.
        File(blocker, "x").delete()
        blocker.delete()
        val reopened = CorrectionMemory(dir)
        reopened.entries()
        reopened.learn(secretNote(secret), "phone:u1")
        assertFalse("after the failed blocked write the excerpt is not resurrected", allBytes(dir).contains(secret))
    }

    /**
     * Round-8 U2 (executed by the critic as Falsify7): a non-blocked, shape-incompatible snapshot (an
     * unsupported version) carrying a valid tombstone, with the atomic-write temp path blocked by a NON-EMPTY
     * directory. The replacement write FAILS via the injectable verifier seam while every other write stays
     * healthy. The damaged original must stay byte-equal (never unlinked first), the store must refuse learning,
     * and once the fault clears a reopen must recover the tombstone and a late learn must not resurrect the
     * deleted excerpt.
     */
    @Test fun failedCanonicalReplacementKeepsOriginalAndTombstone() = runBlocking {
        val dir = memoryDir()
        val secret = "We need teh report."
        // A non-blocked unsupported-version snapshot with a valid tombstone for phone:u1.
        File(dir, "correction-memory.json").writeText(
            "{\"version\":2,\"entries\":[{\"id\":\"i1\",\"original\":\"teh\",\"replacement\":\"the\"," +
                "\"personId\":\"\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$secret\"}]}]," +
                "\"deletedSources\":[\"phone:u1\"]}")
        val originalBytes = File(dir, "correction-memory.json").readBytes()
        // Selective failure seam: only the LIVE SNAPSHOT replacement reports failure and does not write; the
        // quarantine copy and every other write stay healthy. This is the "failed live replacement" seam the
        // round-7 critic asked for, not an architecture change.
        var failLiveSnapshot = true
        val m = CorrectionMemory(dir) { target, text ->
            if (failLiveSnapshot && target.name == "correction-memory.json") false
            else {
                app.notebuddy.core.util.writeTextAtomic(target, text)
                target.isFile && target.readText() == text
            }
        }
        m.entries()
        assertTrue("the original is not unlinked before a verified replacement",
            File(dir, "correction-memory.json").isFile)
        assertTrue("the original is byte-for-byte intact",
            File(dir, "correction-memory.json").readBytes().contentEquals(originalBytes))
        m.learn(secretNote(secret), "phone:u2-late")
        assertFalse("learning is refused while the replacement is unverified", allBytes(dir).contains("phone:u2-late"))
        // The original is preserved by design in the fail-closed state, so its excerpt remains on disk there;
        // the store must simply never ADOPT new learning or rewrite it.
        assertTrue("the original is still byte-equal after the refused learn",
            File(dir, "correction-memory.json").readBytes().contentEquals(originalBytes))
        // Clear the fault: a fresh store replaces the original atomically and recovers the tombstone, so a late
        // learn for the deleted source STILL cannot re-add the excerpt.
        failLiveSnapshot = false
        val reopened = CorrectionMemory(dir)
        reopened.entries()
        val tombstoneSurvives = File(dir, "correction-memory.json").readText().contains("phone:u1")
        reopened.learn(secretNote(secret), "phone:u1")
        assertTrue("the recovered tombstone survives the retried replacement", tombstoneSurvives)
        assertFalse("the late learn is still refused after recovery", allBytes(dir).contains(secret))
    }

    /**
     * Round-8 N4b: a failed sanitized-copy verification must NOT let the live overwrite proceed. The injectable
     * verifier fails the live replacement, so the store fails closed: the original is preserved byte-equal, the
     * store is unwritable, and learning is refused. A later healthy reopen retries and succeeds.
     */
    @Test fun unverifiedLiveReplacementNeverOverwritesOriginal() = runBlocking {
        val dir = memoryDir()
        val secret = "We need teh report."
        File(dir, "correction-memory.json").writeText(
            "{\"version\":2,\"entries\":[{\"id\":\"i1\",\"original\":\"teh\",\"replacement\":\"the\"," +
                "\"personId\":\"\",\"evidence\":[{\"source\":\"phone:u1\",\"context\":\"$secret\"}]}]}")
        val originalBytes = File(dir, "correction-memory.json").readBytes()
        val failing = CorrectionMemory(dir) { _, _ -> false }
        failing.entries()
        assertTrue("the original is untouched when the replacement cannot be verified",
            File(dir, "correction-memory.json").readBytes().contentEquals(originalBytes))
        failing.learn(secretNote(secret), "phone:u1-fail")
        assertFalse("an unverified store never adopts new learning", allBytes(dir).contains("phone:u1-fail"))
        // A healthy reopen retries the replacement and succeeds.
        val healthy = CorrectionMemory(dir)
        healthy.entries()
        assertTrue("a later healthy start replaces the snapshot",
            File(dir, "correction-memory.json").readText().contains("\"version\":1"))
    }
}
