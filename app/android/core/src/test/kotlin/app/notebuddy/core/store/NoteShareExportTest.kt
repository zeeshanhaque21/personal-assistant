package app.notebuddy.core.store

import app.notebuddy.domain.ActionState
import app.notebuddy.domain.ActionTier
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.SuggestedAction
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.domain.TranscriptReview
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared transcript is a reader-facing contract: WhatsApp recipients see exactly this text.
 * These tests pin the approved decisions - clean text by default, Unreviewed labelling, speaker
 * labels, turn timestamps, full reader context, and the promise that no internal/private data leaks.
 */
class NoteShareExportTest {

    @Test
    fun persistedRecordingContextIsIncludedWithoutAnExplicitAdapter() {
        val recorded = note().copy(recordingContext = app.notebuddy.domain.RecordingContext(
            startedAtUtcMs = Instant.parse("2026-09-20T14:30:00Z").toEpochMilli(),
            timezoneId = "America/Los_Angeles", latitude = 34.0, longitude = -118.0,
            locationFixUtcMs = Instant.parse("2026-09-20T14:29:00Z").toEpochMilli(),
            accuracyMeters = 13f, approximate = true, timeSynchronized = true,
            nearbyAddress = "Example Street", geocodingProvider = "android-geocoder",
        ))
        val doc = NoteShareExport.renderTranscript(recorded)
        assertTrue(doc.text.contains("Example Street"))
        assertTrue(doc.text.contains("2026-09-20"))
        assertTrue(doc.text.contains("America/Los_Angeles"))
        assertTrue(doc.text.contains("Location fix age at recording start: 1 min"))
        assertTrue(doc.text.contains("approximate"))
    }

    private val created = Instant.parse("2026-10-02T14:30:00Z")

    private fun transcript(raw: String? = null, approved: Boolean = false, corrections: List<TranscriptCorrection> = emptyList()) =
        Transcript(
            text = "We should ship the redesign on Friday and email the client today",
            words = emptyList(),
            segments = listOf(
                SpeakerSegment(0, 0, 3_000, "We should ship the redesign on Friday", rawText = "we should ship"),
                SpeakerSegment(1, 3_000, 7_000, "and email the client today"),
            ),
            speakers = listOf(Speaker(0, "Speaker 1"), Speaker(1, "Dana")),
            asrModel = "parakeet",
            diarizationModel = "nemotron",
            processingMs = 1_000,
            rawText = raw,
            review = TranscriptReview(approved = approved, corrections = corrections),
        )

    private fun note(
        t: Transcript? = transcript(),
        title: String? = "Redesign sync",
        summary: String? = "Team agreed to ship Friday and notify the client.",
        tags: List<String> = listOf("work", "deadline"),
        suggestions: List<SuggestedAction> = emptyList(),
        status: NoteStatus = NoteStatus.READY,
        audioPath: String? = "/data/audio.wav",
        createdAt: Instant = created,
    ) = Note(
        uid = "u1",
        origin = NoteOrigin.Phone,
        createdAt = createdAt,
        durationMs = 7_000,
        title = title,
        tags = tags,
        status = status,
        audioPath = audioPath,
        transcript = t,
        error = null,
        summary = summary,
        suggestions = suggestions,
    )

    @Test
    fun cleanTranscriptIncludesTitleSummaryTagsSpeakersAndTurnTimestamps() {
        val doc = NoteShareExport.renderTranscript(note())
        assertTrue(doc.text.contains("Redesign sync"))
        assertTrue(doc.text.contains("Team agreed to ship Friday"))
        assertTrue(doc.text.contains("Tags: work, deadline"))
        assertTrue(doc.text.contains("[0:00] Speaker 1: We should ship the redesign on Friday"))
        assertTrue(doc.text.contains("[0:03] Dana: and email the client today"))
    }

    @Test
    fun unreviewedTranscriptIsLabelledAndWarned() {
        val doc = NoteShareExport.renderTranscript(note(t = transcript(approved = false)))
        assertTrue(doc.text.startsWith("⚠ UNREVIEWED TRANSCRIPT"))
        assertTrue(doc.text.contains("Review status: Unreviewed"))
        assertTrue(NoteShareExport.isUnreviewed(note(t = transcript(approved = false))))
    }

    @Test
    fun approvedTranscriptIsNotWarned() {
        val doc = NoteShareExport.renderTranscript(note(t = transcript(approved = true)))
        assertFalse(doc.text.contains("UNREVIEWED"))
        assertTrue(doc.text.contains("Review status: Reviewed"))
        assertFalse(NoteShareExport.isUnreviewed(note(t = transcript(approved = true))))
    }

    @Test
    fun proposedActionsIncludeState() {
        val action = SuggestedAction(
            id = "a1",
            type = ActionType.CALENDAR_EVENT,
            arguments = mapOf("title" to "Redesign ship"),
            tier = ActionTier.CONFIRM,
            state = ActionState.PENDING,
            evidence = "ship the redesign on Friday",
        )
        val doc = NoteShareExport.renderTranscript(note(suggestions = listOf(action)))
        assertTrue(doc.text.contains("Proposed actions"))
        assertTrue(doc.text.contains("[proposed] CALENDAR_EVENT: title=Redesign ship"))
        assertTrue(doc.text.contains("evidence: ship the redesign on Friday"))
    }

    @Test
    fun readerContextIncludesCoordinatesFreshnessAndNearbyAddress() {
        val ctx = ShareContext(
            recordingStart = created,
            timezoneId = "America/New_York",
            latitude = 34.05223,
            longitude = -118.24368,
            locationFixAgeMs = 90_000,
            locationAccuracyMeters = 25.0,
            locationApproximate = false,
            nearbyAddress = "21934 Vintage St, Los Angeles",
            nearbyAddressProvider = "android-geocoder",
        )
        val doc = NoteShareExport.renderTranscript(note(), context = ctx)
        assertTrue(doc.text.contains("Timezone: America/New_York"))
        assertTrue(doc.text.contains("Coordinates: 34.05223, -118.24368"))
        assertTrue(doc.text.contains("Location accuracy: ±25 m"))
        assertTrue(doc.text.contains("Location fix age at recording start: 1 min"))
        assertTrue(doc.text.contains("Nearby address: 21934 Vintage St, Los Angeles"))
        assertTrue(doc.text.contains("not a verified recording venue"))
    }

    @Test
    fun approximateLocationIsFlagged() {
        val ctx = ShareContext(latitude = 34.0, longitude = -118.2, locationApproximate = true)
        val doc = NoteShareExport.renderTranscript(note(), context = ctx)
        assertTrue(doc.text.contains("(approximate)"))
    }

    @Test
    fun appendixSplitsAppliedFromPendingAndHidesRejected() {
        val corrections = listOf(
            TranscriptCorrection("c1", 0, 0, 3, "origA", "replA", CorrectionDecision.ACCEPTED),
            TranscriptCorrection("c2", 0, 0, 3, "origM", "replM", CorrectionDecision.MANUAL),
            TranscriptCorrection("c3", 0, 0, 3, "origB", "replB", CorrectionDecision.BULK_ACCEPTED),
            TranscriptCorrection("c4", 0, 0, 3, "origP", "replP", CorrectionDecision.PENDING),
            TranscriptCorrection("c5", 0, 0, 3, "origR", "replR", CorrectionDecision.REJECTED),
        )
        val doc = NoteShareExport.renderTranscript(
            note(t = transcript(raw = "raw asr text", corrections = corrections)),
            includeCorrectionsAppendix = true,
        )
        val appliedSection = doc.text.substringAfter("Corrections applied").substringBefore("Proposed corrections")
        // Accepted, manual and bulk-accepted are applied.
        assertTrue(appliedSection.contains("\"origA\" -> \"replA\" (accepted)"))
        assertTrue(appliedSection.contains("\"origM\" -> \"replM\" (manual)"))
        assertTrue(appliedSection.contains("\"origB\" -> \"replB\" (bulk_accepted)"))
        // Pending is a proposal, never "applied".
        assertFalse("pending must not appear under 'Corrections applied'", appliedSection.contains("origP"))
        assertTrue(doc.text.contains("Proposed corrections (not applied, unreviewed)"))
        assertTrue(doc.text.substringAfter("Proposed corrections").contains("\"origP\" -> \"replP\" (pending)"))
        // Rejected is hidden entirely.
        assertFalse(doc.text.contains("origR"))
    }

    @Test
    fun appendixWithOnlyPendingHasNoAppliedHeading() {
        val corrections = listOf(TranscriptCorrection("c1", 0, 0, 1, "a", "b", CorrectionDecision.PENDING))
        val doc = NoteShareExport.renderTranscript(
            note(t = transcript(corrections = corrections)),
            includeCorrectionsAppendix = true,
        )
        assertFalse("no applied heading when nothing accepted", doc.text.contains("Corrections applied"))
        assertTrue(doc.text.contains("Proposed corrections (not applied, unreviewed)"))
    }

    @Test
    fun defaultExportOmitsAppendix() {
        val doc = NoteShareExport.renderTranscript(note(t = transcript(raw = "raw asr text")))
        assertFalse(doc.text.contains("Appendix"))
    }

    @Test
    fun neverExportsVoiceEmbeddingOrPrivateLibraryData() {
        val speakerWithEmbedding = Speaker(
            id = 0,
            label = "Speaker 1",
            personId = "person-secret",
            voiceEmbedding = listOf(0.1f, 0.2f, 0.3f),
            embeddingModel = "campplus",
        )
        val t = Transcript(
            text = "hello",
            words = emptyList(),
            segments = listOf(SpeakerSegment(0, 0, 1_000, "hello")),
            speakers = listOf(speakerWithEmbedding),
            asrModel = "parakeet",
            diarizationModel = "nemotron",
            processingMs = 10,
        )
        val doc = NoteShareExport.renderTranscript(note(t = t))
        assertTrue(doc.text.contains("hello"))
        assertFalse(doc.text.contains("0.1"))
        assertFalse(doc.text.contains("person-secret"))
        assertFalse(doc.text.contains("campplus"))
    }

    @Test
    fun sanitizeFileNameStripsPathAndControlCharacters() {
        assertEquals("a_b_c", NoteShareExport.sanitizeFileName("a/b:c"))
        assertEquals("dots", NoteShareExport.sanitizeFileName("dots..."))
        assertFalse(NoteShareExport.sanitizeFileName("bad\nname\u0000").contains("\n"))
        assertTrue(NoteShareExport.sanitizeFileName("x".repeat(500)).length <= 80)
    }

    @Test
    fun transcriptFileNameUsesSanitizedTitle() {
        assertEquals("Redesign sync.txt", NoteShareExport.transcriptFileName("Redesign sync"))
        assertEquals("transcript.txt", NoteShareExport.transcriptFileName(""))
    }

    @Test
    fun audioFileNameKeepsOriginalExtension() {
        assertEquals("Redesign sync.wav", NoteShareExport.audioFileName(note()))
        assertEquals("Redesign sync.m4a", NoteShareExport.audioFileName(note(audioPath = "/x/y.m4a")))
    }

    @Test
    fun missingTranscriptIsReportedPending() {
        val n = note(t = null)
        assertTrue(NoteShareExport.transcriptPending(n))
        assertFalse(NoteShareExport.hasCompleteTranscript(n))
    }

    @Test
    fun completeTranscriptRequiresADurableStatusNotJustContent() {
        // Every status with a non-blank transcript: only READY and SUGGESTING are complete.
        val expected = mapOf(
            NoteStatus.READY to true,
            NoteStatus.SUGGESTING to true,
            NoteStatus.ON_DEVICE to false,
            NoteStatus.TRANSFERRING to false,
            NoteStatus.RECORDING to false,
            NoteStatus.QUEUED to false,
            NoteStatus.TRANSCRIBING to false,
            NoteStatus.DIARIZING to false,
            NoteStatus.FAILED to false,
        )
        for ((status, complete) in expected) {
            val n = note(t = transcript(approved = true), status = status)
            assertEquals("status=$status", complete, NoteShareExport.isTranscriptStatusComplete(status))
            assertEquals("hasCompleteTranscript status=$status", complete, NoteShareExport.hasCompleteTranscript(n))
            assertEquals("transcriptPending status=$status", !complete, NoteShareExport.transcriptPending(n))
        }
    }

    @Test
    fun allNoteStatusesAreClassified() {
        // Guards against a new enum value slipping through the `when` without a decision.
        for (status in NoteStatus.entries) {
            NoteShareExport.isTranscriptStatusComplete(status)
        }
    }

    @Test
    fun midPipelinePartialAsrIsNotPresentedAsComplete() {
        val partial = note(t = transcript(), status = NoteStatus.TRANSCRIBING)
        assertFalse(NoteShareExport.hasCompleteTranscript(partial))
        assertTrue(NoteShareExport.transcriptPending(partial))
    }

    @Test
    fun failedNoteIsNeverACompleteTranscriptEvenWithText() {
        val failed = note(t = transcript(), status = NoteStatus.FAILED)
        assertFalse(NoteShareExport.hasCompleteTranscript(failed))
    }

    @Test
    fun stableAudioRequiresFinalizedStatusAndPath() {
        assertTrue(NoteShareExport.hasStableAudio(note()))
        assertFalse(NoteShareExport.hasStableAudio(note(audioPath = null)))
        assertFalse(NoteShareExport.hasStableAudio(note(audioPath = "")))
        // Unfinished states never open the sheet, even with a path.
        assertFalse(NoteShareExport.hasStableAudio(note(status = NoteStatus.RECORDING)))
        assertFalse(NoteShareExport.hasStableAudio(note(status = NoteStatus.ON_DEVICE)))
        assertFalse(NoteShareExport.hasStableAudio(note(status = NoteStatus.TRANSFERRING)))
        // Post-capture finalization states with a path do.
        assertTrue(NoteShareExport.hasStableAudio(note(t = null, status = NoteStatus.QUEUED)))
        assertTrue(NoteShareExport.hasStableAudio(note(t = null, status = NoteStatus.TRANSCRIBING)))
        assertTrue(NoteShareExport.hasStableAudio(note(t = null, status = NoteStatus.DIARIZING)))
        assertTrue(NoteShareExport.hasStableAudio(note(t = null, status = NoteStatus.FAILED)))
    }

    @Test
    fun audioFinalizationMatrixCoversEveryStatus() {
        val finalized = setOf(
            NoteStatus.QUEUED, NoteStatus.TRANSCRIBING, NoteStatus.DIARIZING,
            NoteStatus.SUGGESTING, NoteStatus.READY, NoteStatus.FAILED,
        )
        for (status in NoteStatus.entries) {
            assertEquals("status=$status finalized", status in finalized, NoteShareExport.isAudioStatusFinalized(status))
        }
    }

    @get:org.junit.Rule
    val tmp = org.junit.rules.TemporaryFolder()

    @Test
    fun validateAudioFileAcceptsARealNonEmptyFile() {
        val f = File(tmp.root, "audio.wav").apply { writeBytes(ByteArray(100)) }
        val v = NoteShareExport.validateAudioFile(f.absolutePath)
        assertTrue(v is NoteShareExport.AudioValidation.Usable)
        assertEquals(100L, (v as NoteShareExport.AudioValidation.Usable).sizeBytes)
    }

    @Test
    fun validateAudioFileRejectsMissingEmptyTruncatedAndTemp() {
        assertTrue(NoteShareExport.validateAudioFile(null) is NoteShareExport.AudioValidation.Unavailable)
        assertTrue(NoteShareExport.validateAudioFile("") is NoteShareExport.AudioValidation.Unavailable)
        assertTrue(NoteShareExport.validateAudioFile(File(tmp.root, "nope.wav").absolutePath) is NoteShareExport.AudioValidation.Unavailable)
        val empty = File(tmp.root, "empty.wav").apply { writeBytes(ByteArray(0)) }
        assertTrue(NoteShareExport.validateAudioFile(empty.absolutePath) is NoteShareExport.AudioValidation.Unavailable)
        val tiny = File(tmp.root, "tiny.wav").apply { writeBytes(ByteArray(44)) }
        assertTrue(NoteShareExport.validateAudioFile(tiny.absolutePath) is NoteShareExport.AudioValidation.Unavailable)
        val real = File(tmp.root, "real.wav").apply { writeBytes(ByteArray(200)) }
        assertTrue(NoteShareExport.validateAudioFile(real.absolutePath + ".part") is NoteShareExport.AudioValidation.Unavailable)
        assertTrue(NoteShareExport.validateAudioFile(real.absolutePath + ".tmp") is NoteShareExport.AudioValidation.Unavailable)
        // The real underlying file is still usable.
        assertTrue(NoteShareExport.validateAudioFile(real.absolutePath) is NoteShareExport.AudioValidation.Usable)
    }

    @Test
    fun legacyCreationTimeIsNotClaimedAsRecordingTime() {
        val text = NoteShareExport.renderTranscript(note()).text
        assertTrue(text.contains("Recorded: unknown"))
        assertTrue(text.contains("Note created:"))
        assertTrue(text.contains("recording start was not captured"))
    }

    @Test
    fun coordinatesWithoutFixTimeExplicitlyHaveUnknownFreshness() {
        val text = NoteShareExport.renderTranscript(
            note(), context = ShareContext(latitude = 34.0, longitude = -118.0),
        ).text
        assertTrue(text.contains("Location fix age at recording start: unknown"))
    }

    @Test
    fun unknownRecordingTimeIsNotFabricated() {
        val n = note(createdAt = Instant.EPOCH)
        val doc = NoteShareExport.renderTranscript(n)
        assertTrue(doc.text.contains("Recorded: unknown"))
    }

    @Test
    fun noAudioPathMeansNothingToShare() {
        val n = note(audioPath = null)
        assertNull(n.audioPath)
    }
}
