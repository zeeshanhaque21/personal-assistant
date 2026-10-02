package app.notebuddy.core.store

import app.notebuddy.core.speaker.SpeakerLibrary
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Privacy of the voice identity store. The sharing/export path is an explicit allowlist of transcript text and
 * human labels, so a raw voice embedding or an enrolled library record must never reach an exported document.
 * The library itself is a plain file, exercised here so the allowlist stays honest.
 */
class SpeakerPrivacyTest {

    private fun note(speaker: Speaker, text: String = "hello") = app.notebuddy.domain.Note(
        uid = "u1",
        origin = app.notebuddy.domain.NoteOrigin.Phone,
        createdAt = java.time.Instant.ofEpochMilli(1_700_000_000_000),
        durationMs = 4_000,
        title = "Talk",
        tags = emptyList(),
        status = app.notebuddy.domain.NoteStatus.READY,
        audioPath = null,
        transcript = Transcript(
            text = text,
            words = listOf(Word(text, 0, 4_000, 0)),
            segments = listOf(SpeakerSegment(0, 0, 4_000, text)),
            speakers = listOf(speaker),
            asrModel = "asr",
            diarizationModel = "diar",
            processingMs = 1,
        ),
        error = null,
    )

    private val secret = listOf(0.123f, -0.456f, 0.789f, 0.321f)

    @Test
    fun markdownExportNeverContainsTheVoiceEmbeddingOrModelId() {
        val speaker = Speaker(
            id = 0,
            label = "Ada",
            personId = "person-1",
            identity = SpeakerIdentity.CONFIRMED,
            voiceEmbedding = secret,
            embeddingModel = app.notebuddy.core.model.ModelCatalog.SPEAKER_VOICE.id,
            excerptStartMs = 0,
            excerptEndMs = 3_000,
        )
        val md = MarkdownExport.render(note(speaker))
        assertTrue(md.contains("Ada"))
        assertFalse(md.contains("0.123"))
        assertFalse(md.contains("voiceEmbedding"))
        assertFalse(md.contains("embeddingModel"))
        assertFalse(md.contains("campplus"))
        assertFalse(md.contains("person-1"))
    }

    @Test
    fun libraryFileIsLocalAndOnlyHoldsConfirmedExamples() = runBlocking {
        val dir: File = Files.createTempDirectory("speakerprivacy").toFile()
        val file = File(dir, "speaker-library.json")
        val lib = SpeakerLibrary(file)
        val v = listOf(1f, 0f, 0f, 0f)
        val speaker = Speaker(0, "Speaker 0", voiceEmbedding = v,
            embeddingModel = app.notebuddy.core.model.ModelCatalog.SPEAKER_VOICE.id)
        val confirmed = lib.confirm(speaker, "note-a", null, "Ada")
        assertEquals(SpeakerIdentity.CONFIRMED, confirmed.identity)
        assertTrue(file.isFile)

        // No named person is enrolled by a provisional match alone.
        val other = Speaker(1, "Speaker 1", voiceEmbedding = listOf(0f, 1f, 0f, 0f),
            embeddingModel = app.notebuddy.core.model.ModelCatalog.SPEAKER_VOICE.id)
        assertNull(lib.person("person-does-not-exist"))
        lib.match(other)
        assertEquals(1, lib.people().size)
    }
}
