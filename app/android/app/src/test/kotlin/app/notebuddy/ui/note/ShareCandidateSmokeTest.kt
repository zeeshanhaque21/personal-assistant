package app.notebuddy.ui.note

import app.notebuddy.core.store.NoteShareExport
import app.notebuddy.core.store.NoteSharePlanner
import app.notebuddy.core.store.ShareFileStager
import app.notebuddy.core.store.ShareMode
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptReview
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Independent-style generated smoke over the REAL candidate classes (renderer, planner, stager, state
 * machine), not the builder's unit fixtures: build one WAV + Unicode transcript, drive every note status
 * through the planner and the share-entry gate, and read the staged artifacts back off disk.
 *
 * Reproduces the critic's BLOCKER-1 (status ignored) and BLOCKER-3 (mode lost / sticky confirmation) as
 * regression coverage.
 */
class ShareCandidateSmokeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val unicode = "Café — 日本語のテスト — 👩‍💻🚀 — Zoë"

    private fun wav(file: File): File {
        val samples = 8_000
        val data = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (kotlin.math.sin(i * 0.07) * 11_000).toInt().toShort()
            data[i * 2] = (v.toInt() and 0xFF).toByte()
            data[i * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        val out = java.io.ByteArrayOutputStream()
        fun a(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun l32(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        fun l16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        a("RIFF"); l32(36 + data.size); a("WAVE"); a("fmt "); l32(16); l16(1); l16(1)
        l32(16_000); l32(32_000); l16(2); l16(16); a("data"); l32(data.size); out.write(data)
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private fun transcript(approved: Boolean) = Transcript(
        text = unicode,
        words = emptyList(),
        segments = listOf(SpeakerSegment(0, 0, 500, unicode)),
        speakers = listOf(Speaker(0, "Zoë", personId = "person-secret", voiceEmbedding = listOf(0.5f, 0.5f), embeddingModel = "campplus-secret")),
        asrModel = "parakeet", diarizationModel = "nemotron", processingMs = 1,
        review = TranscriptReview(approved = approved),
    )

    private fun note(status: NoteStatus, audioPath: String?, hasTranscript: Boolean = true, approved: Boolean = false) = Note(
        uid = "smoke", origin = NoteOrigin.Phone, createdAt = Instant.parse("2026-10-02T09:15:00Z"),
        durationMs = 500, title = "Réunion — 日本語", tags = listOf("travail", "café"), status = status,
        audioPath = audioPath, transcript = if (hasTranscript) transcript(approved) else null, error = null,
        summary = "Résumé — 概要",
    )

    /** Status policy: only READY and SUGGESTING may be a complete share. */
    @Test
    fun everyStatusIsClassifiedAndOnlyDurableOnesShareComplete() {
        val w = wav(File(tmp.root, "s.wav"))
        val durable = setOf(NoteStatus.READY, NoteStatus.SUGGESTING)
        for (status in NoteStatus.entries) {
            val n = note(status, w.absolutePath)
            val expected = status in durable
            assertEquals("complete status=$status", expected, NoteShareExport.hasCompleteTranscript(n))
            // The share ENTRY is reachable whenever audio is stable, regardless of transcript.
            val finalized = status !in setOf(NoteStatus.RECORDING, NoteStatus.ON_DEVICE, NoteStatus.TRANSFERRING)
            assertEquals("stableAudio status=$status", finalized, NoteShareExport.hasStableAudio(n))

            val plan = NoteSharePlanner.plan(n, audioExists = true, audioSizeBytes = w.length(), availableBytes = Long.MAX_VALUE)
            if (expected) {
                assertNull("status=$status should plan", plan.blockedReason)
                assertEquals(ShareMode.AUDIO_AND_TRANSCRIPT, plan.mode)
            } else {
                assertNotNull("status=$status must not be a complete share", plan.blockedReason)
                assertFalse(plan.audioOnly)
            }
        }
    }

    /** Audio-only is reachable for a pending note with stable audio and cannot be presented as complete. */
    @Test
    fun pendingNoteWithStableAudioOffersAudioOnlyNotComplete() {
        val w = wav(File(tmp.root, "p.wav"))
        val n = note(NoteStatus.TRANSCRIBING, w.absolutePath)
        assertTrue(NoteShareExport.hasStableAudio(n))
        assertFalse(NoteShareExport.hasCompleteTranscript(n))

        val stable = NoteShareExport.hasStableAudio(n)
        val complete = NoteShareExport.hasCompleteTranscript(n)
        // Requesting the combined share is refused; audio-only launches.
        assertNull(ShareSheetState.request(ShareMode.AUDIO_AND_TRANSCRIPT, true, hasTranscript = complete, hasStableAudio = stable))
        assertTrue(ShareSheetState.request(ShareMode.AUDIO_ONLY, true, hasTranscript = complete, hasStableAudio = stable) is ShareSheetState.Result.Launch)
        // The combined plan is blocked, and the audio-only plan is allowed and labelled.
        assertNotNull(NoteSharePlanner.plan(n, audioExists = true, audioSizeBytes = w.length(), availableBytes = Long.MAX_VALUE).blockedReason)
        val audioOnly = NoteSharePlanner.plan(
            n, mode = ShareMode.AUDIO_ONLY, audioExists = true, audioSizeBytes = w.length(),
            availableBytes = Long.MAX_VALUE, allowAudioOnly = true,
        )
        assertEquals(ShareMode.AUDIO_ONLY, audioOnly.mode)
        assertTrue(audioOnly.message.contains("audio only"))
    }

    /** Full generated combined export read back: audio byte-identical, Unicode transcript, no secrets. */
    @Test
    fun combinedExportReadsBackByteExactAndUnicodeWithNoSecrets() {
        val w = wav(File(tmp.root, "c.wav"))
        val n = note(NoteStatus.READY, w.absolutePath, approved = true)
        val plan = NoteSharePlanner.plan(n, audioExists = true, audioSizeBytes = w.length(), availableBytes = Long.MAX_VALUE)
        val staged = ShareFileStager.stage(plan, File(tmp.root, "out"))
        val audio = staged.first { it.mimeType == NoteShareExport.AUDIO_MIME }.file
        val txt = staged.first { it.mimeType == NoteShareExport.TEXT_MIME }.file
        assertArrayEquals(w.readBytes(), audio.readBytes())
        assertEquals(sha(w), sha(audio))
        val text = txt.readText(Charsets.UTF_8)
        assertTrue(text.contains(unicode))
        for (needle in listOf("person-secret", "campplus-secret", "0.5")) assertFalse("leak $needle", text.contains(needle))
    }
}
