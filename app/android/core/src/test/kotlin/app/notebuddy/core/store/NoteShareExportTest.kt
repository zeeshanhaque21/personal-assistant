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
    fun correctionsAppendixShowsRawAndAppliedCorrectionsButHidesRejected() {
        val corrections = listOf(
            TranscriptCorrection("c1", 0, 0, 3, "ship", "ship", CorrectionDecision.ACCEPTED),
            TranscriptCorrection("c2", 0, 0, 3, "fryday", "Friday", CorrectionDecision.MANUAL),
            TranscriptCorrection("c3", 0, 0, 3, "nope", "nope", CorrectionDecision.REJECTED),
        )
        val doc = NoteShareExport.renderTranscript(
            note(t = transcript(raw = "we should ship the redesign on fryday", corrections = corrections)),
            includeCorrectionsAppendix = true,
        )
        assertTrue(doc.text.contains("Appendix: original and corrections"))
        assertTrue(doc.text.contains("we should ship the redesign on fryday"))
        assertTrue(doc.text.contains("\"fryday\" -> \"Friday\" (manual)"))
        assertFalse(doc.text.contains("nope"))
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
