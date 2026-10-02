package app.notebuddy.core.store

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
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * One real generated-export smoke (gates B1/B2/B5): build a fixture WAV plus a transcript document,
 * stage them exactly as the app does, then read the artifacts back and verify
 * (a) byte-identical audio, (b) the complete Unicode transcript, (c) the ZIP contains both entries,
 * and (d) no voiceprint, library or secret data is present in any artifact.
 *
 * This is the JVM-runnable half of the share smoke; the WhatsApp physical receipt stays PENDING for the
 * lead. No device and no Android runtime are needed here.
 */
class ShareExportSmokeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A minimal but structurally valid 16-bit mono PCM WAV, so the copied bytes are a real audio file. */
    private fun writeFixtureWav(file: File, millis: Int = 250, sampleRate: Int = 16_000): File {
        val samples = sampleRate * millis / 1000
        val data = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (kotlin.math.sin(i * 0.05) * 12_000).toInt().toShort()
            data[i * 2] = (v.toInt() and 0xFF).toByte()
            data[i * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        val out = java.io.ByteArrayOutputStream()
        fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun le32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun le16(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }
        ascii("RIFF"); le32(36 + data.size); ascii("WAVE")
        ascii("fmt "); le32(16); le16(1); le16(1); le32(sampleRate)
        le32(sampleRate * 2); le16(2); le16(16)
        ascii("data"); le32(data.size); out.write(data)
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** Transcript exercising accents, CJK, emoji and combining marks, plus a private-looking embedding. */
    private val unicodeText = "Café — 日本語のテスト — naïve résumé — 👩‍💻🚀 — Zoë"

    private fun noteWithUnicode(audioPath: String) = Note(
        uid = "smoke",
        origin = NoteOrigin.Phone,
        createdAt = Instant.parse("2026-10-02T09:15:00Z"),
        durationMs = 250,
        title = "Réunion café — 日本語",
        tags = listOf("travail", "日本語", "café"),
        status = NoteStatus.READY,
        audioPath = audioPath,
        transcript = Transcript(
            text = unicodeText,
            words = emptyList(),
            segments = listOf(SpeakerSegment(0, 0, 250, unicodeText)),
            speakers = listOf(
                Speaker(
                    id = 0,
                    label = "Zoë",
                    personId = "person-7f3a-secret",
                    voiceEmbedding = listOf(0.1234f, -0.5678f, 0.9f),
                    embeddingModel = "campplus-secret",
                ),
            ),
            asrModel = "parakeet",
            diarizationModel = "nemotron",
            processingMs = 1,
            review = TranscriptReview(approved = false),
        ),
        summary = "Un résumé très bref — 概要 — ok",
        suggestions = emptyList(),
        error = null,
    )

    private fun planFor(note: Note, wav: File, mode: ShareMode) = NoteSharePlanner.plan(
        note = note,
        mode = mode,
        audioExists = wav.isFile,
        audioSizeBytes = wav.length(),
        availableBytes = Long.MAX_VALUE,
    )

    @Test
    fun combinedExportCopiesAudioByteForByteAndWritesFullUnicodeTranscript() {
        val wav = writeFixtureWav(File(tmp.root, "fixture.wav"))
        val note = noteWithUnicode(wav.absolutePath)
        val plan = planFor(note, wav, ShareMode.AUDIO_AND_TRANSCRIPT)
        val dir = File(tmp.root, "export1")

        val staged = ShareFileStager.stage(plan, dir)
        assertEquals(2, staged.size)

        val audioOut = staged.first { it.mimeType == NoteShareExport.AUDIO_MIME }.file
        val txtOut = staged.first { it.mimeType == NoteShareExport.TEXT_MIME }.file

        assertEquals("audio bytes must be identical", sha256(wav), sha256(audioOut))
        assertArrayEquals(wav.readBytes(), audioOut.readBytes())

        val decoded = txtOut.readText(Charsets.UTF_8)
        assertTrue("Unicode transcript must round-trip", decoded.contains(unicodeText))
        assertTrue(decoded.contains("Réunion café — 日本語"))
        assertTrue("Unreviewed label present", decoded.contains("Unreviewed"))
    }

    @Test
    fun zipFallbackContainsBothEntriesAndIsByteExact() {
        val wav = writeFixtureWav(File(tmp.root, "fixture2.wav"))
        val note = noteWithUnicode(wav.absolutePath)
        val plan = planFor(note, wav, ShareMode.ZIP_FALLBACK)
        val dir = File(tmp.root, "export2")

        val staged = ShareFileStager.stage(plan, dir)
        assertEquals(1, staged.size)
        val zip = staged.single().file
        assertEquals("application/zip", staged.single().mimeType)

        ZipFile(zip).use { zf ->
            val entries = mutableListOf<java.util.zip.ZipEntry>()
            val en = zf.entries()
            while (en.hasMoreElements()) entries.add(en.nextElement())
            assertEquals("ZIP must contain exactly two entries", 2, entries.size)
            val audioEntry = entries.first { it.name.endsWith(".wav") }
            val txtEntry = entries.first { it.name.endsWith(".txt") }
            val audioBytes = zf.getInputStream(audioEntry).use { it.readBytes() }
            assertArrayEquals("ZIP audio must be byte-identical", wav.readBytes(), audioBytes)
            val txt = zf.getInputStream(txtEntry).use { it.reader(Charsets.UTF_8).readText() }
            assertTrue("ZIP transcript must be full Unicode", txt.contains(unicodeText))
        }
    }

    @Test
    fun noArtifactContainsVoiceprintLibraryOrSecretData() {
        val wav = writeFixtureWav(File(tmp.root, "fixture3.wav"))
        val note = noteWithUnicode(wav.absolutePath)
        val forbidden = listOf("person-7f3a-secret", "campplus-secret", "0.1234", "-0.5678")
        for (mode in listOf(ShareMode.AUDIO_AND_TRANSCRIPT, ShareMode.ZIP_FALLBACK)) {
            val dir = File(tmp.root, "export-$mode")
            val staged = ShareFileStager.stage(planFor(note, wav, mode), dir)
            for (sf in staged) {
                when (sf.mimeType) {
                    NoteShareExport.AUDIO_MIME -> Unit // binary audio, nothing reader-facing
                    NoteShareExport.TEXT_MIME -> {
                        val text = sf.file.readText(Charsets.UTF_8)
                        for (needle in forbidden) assertFalse("leaked $needle", text.contains(needle))
                    }
                    NoteShareExport.ZIP_MIME -> ZipFile(sf.file).use { zf ->
                        val en = zf.entries()
                        while (en.hasMoreElements()) {
                            val e = en.nextElement()
                            if (!e.name.endsWith(".txt")) continue
                            val text = zf.getInputStream(e).use { it.reader(Charsets.UTF_8).readText() }
                            for (needle in forbidden) assertFalse("leaked $needle in zip", text.contains(needle))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun truncatedAudioSourceFailsTheStageInsteadOfSharingPartial() {
        val wav = writeFixtureWav(File(tmp.root, "fixture4.wav"))
        val note = noteWithUnicode(wav.absolutePath)
        // Point the plan at a source that reports size but cannot be fully read by deleting mid-plan is
        // hard; instead assert an empty source is rejected.
        val empty = File(tmp.root, "empty.wav").apply { writeBytes(ByteArray(0)) }
        val badNote = noteWithUnicode(empty.absolutePath)
        val plan = planFor(badNote, wav, ShareMode.AUDIO_AND_TRANSCRIPT).copy(
            attachments = listOf(
                ShareAttachment(empty.absolutePath, "empty.wav", NoteShareExport.AUDIO_MIME, 0L),
                ShareAttachment("", "t.txt", NoteShareExport.TEXT_MIME, 10L),
            ),
            transcript = NoteShareExport.renderTranscript(badNote),
        )
        var failed = false
        try {
            ShareFileStager.stage(plan, File(tmp.root, "export4"))
        } catch (e: ShareStagingException) {
            failed = true
        }
        assertTrue("empty audio must fail the stage", failed)
    }

    /**
     * Finding 1 repro: a temp/partial audio artifact must never be staged. The planner is handed a plan
     * that still claims a valid audio attachment (as it would if the file changed after planning), but the
     * source path is a `.part`, which the stager's re-validation rejects.
     */
    @Test
    fun tempPartAudioIsRejectedAtStagingNotSilentlyShared() {
        val wav = writeFixtureWav(File(tmp.root, "fixture5.wav"))
        val part = File(tmp.root, "growing.wav.part").apply { writeBytes(wav.readBytes()) }
        val note = noteWithUnicode(part.absolutePath)
        val plan = planFor(note, wav, ShareMode.AUDIO_ONLY).copy(
            attachments = listOf(
                ShareAttachment(part.absolutePath, "growing.wav", NoteShareExport.AUDIO_MIME, part.length()),
            ),
        )
        var message: String? = null
        try {
            ShareFileStager.stage(plan, File(tmp.root, "export5"))
        } catch (e: ShareStagingException) {
            message = e.message
        }
        assertTrue("temp audio must fail the stage", message != null)
        assertTrue("reason must name the temp file", message!!.contains("temporary"))
    }

    /**
     * Finding 1 repro: a file that vanished between planning and staging fails closed with a specific
     * reason instead of sharing an empty/absent attachment.
     */
    @Test
    fun vanishedAudioFailsStagingWithSpecificReason() {
        val wav = writeFixtureWav(File(tmp.root, "fixture6.wav"))
        val note = noteWithUnicode(wav.absolutePath)
        val plan = planFor(note, wav, ShareMode.AUDIO_ONLY).copy(
            attachments = listOf(
                ShareAttachment(File(tmp.root, "gone.wav").absolutePath, "gone.wav", NoteShareExport.AUDIO_MIME, 1_000L),
            ),
        )
        var message: String? = null
        try {
            ShareFileStager.stage(plan, File(tmp.root, "export6"))
        } catch (e: ShareStagingException) {
            message = e.message
        }
        assertTrue("vanished audio must fail the stage", message != null)
        assertTrue("reason must be specific", message!!.contains("regular file"))
    }
}
