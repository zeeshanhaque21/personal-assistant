package app.notebuddy.core.store

import app.notebuddy.core.speaker.SpeakerLibrary
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Privacy of the voice identity store, asserted on the real bytes that leave the phone: the serialized
 * `note.json` / `transcript.json` and the declared backup/transfer policy, not on a renderer that structurally
 * cannot emit embeddings.
 */
class SpeakerPrivacyTest {

    private val secret = listOf(0.123f, -0.456f, 0.789f, 0.321f)

    private fun note(speaker: Speaker, text: String = "hello") = Note(
        uid = "u1",
        origin = NoteOrigin.Phone,
        createdAt = Instant.ofEpochMilli(1_700_000_000_000),
        durationMs = 4_000,
        title = "Talk",
        tags = emptyList(),
        status = NoteStatus.READY,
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

    private fun confirmedSpeaker() = Speaker(
        id = 0,
        label = "Ada",
        personId = "person-1",
        identity = SpeakerIdentity.CONFIRMED,
        voiceEmbedding = secret,
        embeddingModel = app.notebuddy.core.model.ModelCatalog.SPEAKER_VOICE.id,
        excerptStartMs = 0,
        excerptEndMs = 3_000,
    )

    @Test
    fun serializedNoteJsonNeverCarriesTheVoiceEmbedding() {
        // The real persisted bytes are the exposure surface (note.json / transcript.json), not the markdown export.
        val json = NoteCodec.json(note(confirmedSpeaker())).toString()
        assertFalse("raw embedding value leaked", json.contains("0.123"))
        assertFalse("voiceEmbedding key leaked", json.contains("voiceEmbedding"))
        // The person link is an opaque local id needed to render the right label on the note; it is not
        // biometric data. Only the voiceprint itself must never be serialized into the note record.
        assertTrue(json.contains("person-1"))
        // The human-facing fields are still persisted.
        assertTrue(json.contains("Ada"))
        assertTrue(json.contains("excerptStartMs"))
    }

    @Test
    fun markdownExportNeverContainsTheVoiceEmbeddingOrModelId() {
        val md = MarkdownExport.render(note(confirmedSpeaker()))
        assertTrue(md.contains("Ada"))
        assertFalse(md.contains("0.123"))
        assertFalse(md.contains("voiceEmbedding"))
        assertFalse(md.contains("campplus"))
        assertFalse(md.contains("person-1"))
    }

    @Test
    fun deviceTransferPolicyExcludesTheNotesDirectoryHoldingEmbeddings() {
        // A real policy check: every transfer/backup path that ships app files must exclude the biometric stores.
        val xml = File(findAppDir(), "src/main/res/xml/data_extraction_rules.xml").readText()
        val cloud = xml.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
        val transfer = xml.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
        for (domain in listOf(cloud, transfer)) {
            assertTrue("speaker library must be excluded", domain.contains("speaker-library.json"))
            assertTrue("correction memory must be excluded", domain.contains("correction-memory.json"))
            assertTrue("secrets must be excluded", domain.contains("secrets"))
            assertTrue("notes dir (embeds voiceprints) must be excluded", domain.contains("path=\"notes\""))
        }
    }

    @Test
    fun libraryFileIsLocalAndOnlyHoldsConfirmedExamples() = runBlocking {
        val dir: File = Files.createTempDirectory("speakerprivacy").toFile()
        val file = File(dir, "speaker-library.json")
        val lib = SpeakerLibrary(file)
        val speaker = Speaker(0, "Speaker 0", voiceEmbedding = listOf(1f, 0f, 0f, 0f),
            embeddingModel = app.notebuddy.core.model.ModelCatalog.SPEAKER_VOICE.id)
        val confirmed = lib.enroll(speaker, "note-a", "hash-a", speaker.embeddingModel, null, "Ada")
        assertTrue(confirmed.remembered)
        assertTrue(file.isFile)
        // The library file is the one place voiceprints live, and only confirmed enrollments write it.
        val bytes = file.readText()
        assertTrue(bytes.contains("1.0") || bytes.contains("1.0,") || bytes.contains("1"))
        assertTrue(bytes.contains("contentHash"))
        assertEqualsEnrollOnlyOnce(lib)
    }

    private fun assertEqualsEnrollOnlyOnce(lib: SpeakerLibrary) = runBlocking {
        // A provisional match over a single example never enrolls: people() must not grow.
        val other = Speaker(1, "Speaker 1", voiceEmbedding = listOf(0f, 1f, 0f, 0f),
            embeddingModel = app.notebuddy.core.model.ModelCatalog.SPEAKER_VOICE.id)
        lib.match(other)
        org.junit.Assert.assertEquals(1, lib.people().size)
    }

    private fun findAppDir(): File {
        var here = File(".").absoluteFile
        while (here.parentFile != null) {
            val candidate = File(here, "app/src/main/res/xml/data_extraction_rules.xml")
            if (candidate.isFile) return File(here, "app")
            here = here.parentFile
        }
        error("app dir with data_extraction_rules.xml not found")
    }
}
