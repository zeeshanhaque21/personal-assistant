package app.notebuddy.core.store

import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The planner enforces the "never silently omit an attachment" rule: every mode that claims to be a
 * complete share must have both audio and transcript, and the ZIP fallback is a user choice only.
 */
class NoteSharePlanTest {

    private fun transcript() = Transcript(
        text = "hello world",
        words = emptyList(),
        segments = listOf(SpeakerSegment(0, 0, 1_000, "hello world")),
        speakers = listOf(Speaker(0, "Speaker 1")),
        asrModel = "parakeet",
        diarizationModel = "nemotron",
        processingMs = 10,
    )

    private fun note(
        t: Transcript? = transcript(),
        audioPath: String? = "/data/audio.wav",
        status: NoteStatus = NoteStatus.READY,
    ) = Note(
        uid = "u1",
        origin = NoteOrigin.Phone,
        createdAt = Instant.parse("2026-10-02T14:30:00Z"),
        durationMs = 1_000,
        title = "Note one",
        tags = listOf("t"),
        status = status,
        audioPath = audioPath,
        transcript = t,
        error = null,
        summary = "A short summary.",
    )

    private val hugeSpace = 10L * 1024 * 1024 * 1024
    private val noSpace = 0L

    @Test
    fun combinedShareHasAudioAndTranscriptAttachments() {
        val plan = NoteSharePlanner.plan(
            note(), audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertEquals(ShareMode.AUDIO_AND_TRANSCRIPT, plan.mode)
        assertEquals(2, plan.attachments.size)
        assertEquals(NoteShareExport.AUDIO_MIME, plan.attachments[0].mimeType)
        assertEquals(NoteShareExport.TEXT_MIME, plan.attachments[1].mimeType)
        assertNotNull(plan.transcript)
        assertFalse(plan.audioOnly)
        assertEquals(null, plan.blockedReason)
    }

    @Test
    fun missingAudioBlocksCombinedShare() {
        val plan = NoteSharePlanner.plan(
            note(audioPath = null), audioExists = false, audioSizeBytes = 0, availableBytes = hugeSpace,
        )
        assertNotNull(plan.blockedReason)
        assertTrue(plan.attachments.isEmpty())
    }

    @Test
    fun emptyAudioBlocksCombinedShare() {
        val plan = NoteSharePlanner.plan(
            note(), audioExists = true, audioSizeBytes = 0, availableBytes = hugeSpace,
        )
        assertNotNull(plan.blockedReason)
    }

    @Test
    fun missingTranscriptDoesNotSilentlyBecomeCompleteShare() {
        val plan = NoteSharePlanner.plan(
            note(t = null), audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertNotNull(plan.blockedReason)
        assertFalse(plan.audioOnly)
        assertEquals(ShareMode.AUDIO_AND_TRANSCRIPT, plan.mode)
    }

    @Test
    fun midPipelinePartialAsrBlocksCombinedShare() {
        val plan = NoteSharePlanner.plan(
            note(status = NoteStatus.TRANSCRIBING),
            audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertNotNull(plan.blockedReason)
        assertFalse(plan.audioOnly)
    }

    @Test
    fun midPipelinePartialAsrWithOptInBecomesAudioOnlyNotCombined() {
        val plan = NoteSharePlanner.plan(
            note(status = NoteStatus.DIARIZING),
            audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
            allowAudioOnly = true,
        )
        assertEquals(ShareMode.AUDIO_ONLY, plan.mode)
        assertTrue(plan.audioOnly)
        assertEquals(1, plan.attachments.size)
    }

    @Test
    fun failedNoteBlocksCombinedShare() {
        val plan = NoteSharePlanner.plan(
            note(status = NoteStatus.FAILED),
            audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertNotNull(plan.blockedReason)
    }

    @Test
    fun suggestingNoteStillSharesCompleteTranscript() {
        val plan = NoteSharePlanner.plan(
            note(status = NoteStatus.SUGGESTING),
            audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertEquals(ShareMode.AUDIO_AND_TRANSCRIPT, plan.mode)
        assertEquals(2, plan.attachments.size)
    }

    @Test
    fun audioOnlyRequiresExplicitOptInAndIsLabelled() {
        val plan = NoteSharePlanner.plan(
            note(t = null), audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
            allowAudioOnly = true,
        )
        assertEquals(ShareMode.AUDIO_ONLY, plan.mode)
        assertTrue(plan.audioOnly)
        assertEquals(1, plan.attachments.size)
        assertTrue(plan.message.contains("audio only"))
        assertTrue(plan.message.contains("No complete transcript"))
    }

    @Test
    fun zipFallbackProducesSingleZipAttachment() {
        val plan = NoteSharePlanner.plan(
            note(), mode = ShareMode.ZIP_FALLBACK,
            audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertEquals(ShareMode.ZIP_FALLBACK, plan.mode)
        // Audio is carried as a staging source; exactly one ZIP attachment is what the app exposes.
        val zips = plan.attachments.filter { it.mimeType == NoteShareExport.ZIP_MIME }
        assertEquals(1, zips.size)
        assertTrue(zips.single().fileName.endsWith(".zip"))
        assertTrue(plan.attachments.any { it.mimeType == NoteShareExport.AUDIO_MIME })
        assertNotNull(plan.transcript)
    }

    @Test
    fun insufficientSpaceBlocksShare() {
        val plan = NoteSharePlanner.plan(
            note(), audioExists = true, audioSizeBytes = 5_000_000, availableBytes = noSpace,
        )
        assertNotNull(plan.blockedReason)
        assertTrue(plan.blockedReason!!.contains("free space"))
    }

    @Test
    fun unreviewedNoteRequiresConfirmation() {
        val plan = NoteSharePlanner.plan(
            note(), audioExists = true, audioSizeBytes = 1_000, availableBytes = hugeSpace,
        )
        assertTrue(plan.requiresUnreviewedConfirmation)
    }

    @Test
    fun audioOnlyFailsClosedWhenFileVanishesBetweenSheetAndPlanner() {
        // hasStableAudio was true when the sheet opened; the file is gone by planning time.
        val plan = NoteSharePlanner.plan(
            note(t = null), mode = ShareMode.AUDIO_ONLY,
            audioExists = false, audioSizeBytes = 0, availableBytes = hugeSpace,
            allowAudioOnly = true,
        )
        assertEquals(ShareMode.AUDIO_ONLY, plan.mode)
        assertTrue("must not carry an empty unblocked plan", plan.attachments.isEmpty())
        assertNotNull("must fail closed with a specific reason", plan.blockedReason)
        assertFalse(plan.audioOnly)
    }

    @Test
    fun audioOnlyStillWorksWithRealAudio() {
        val plan = NoteSharePlanner.plan(
            note(t = null), mode = ShareMode.AUDIO_ONLY,
            audioExists = true, audioSizeBytes = 2_000, availableBytes = hugeSpace,
            allowAudioOnly = true,
        )
        assertEquals(1, plan.attachments.size)
        assertNull(plan.blockedReason)
        assertTrue(plan.audioOnly)
    }

    @Test
    fun stagingRequirementAddsMargin() {
        assertEquals(1_000 + 8L * 1024 * 1024, NoteSharePlanner.requiredStagingBytes(1_000))
    }
}
