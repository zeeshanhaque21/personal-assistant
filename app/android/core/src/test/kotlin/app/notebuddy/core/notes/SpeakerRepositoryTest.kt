package app.notebuddy.core.notes

import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.speaker.SpeakerLibrary
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests against the *actual repository wiring*, not library helpers alone. These reproduce the
 * runtime failures the critic proved against the previous candidate:
 *  - F1: a plain rename (Remember OFF) must never enroll a voice or promote a provisional match.
 *  - F3: the same WAV audio imported under two different note uids must not count as two independent sources.
 *  - F4: no valid embedding must not stamp CONFIRMED / create a person.
 *  - F6: forgetting a person's voices must revoke the remembered-voice claim on notes.
 * Plus delete/clear/retry behaviour and "no re-enrollment without new consent".
 */
class SpeakerRepositoryTest {

    private val model = ModelCatalog.SPEAKER_VOICE.id
    private val root: File = Files.createTempDirectory("speakerrepo").toFile()

    private val vector = listOf(0.6f, 0.8f, 0f, 0f)

    private fun note(uid: String, audio: File?, speaker: Speaker) = Note(
        uid = uid,
        origin = NoteOrigin.Phone,
        createdAt = Instant.ofEpochMilli(1_700_000_000_000),
        durationMs = 4_000,
        title = "Talk $uid",
        tags = emptyList(),
        status = NoteStatus.READY,
        audioPath = audio?.absolutePath,
        transcript = Transcript(
            text = "hello",
            words = listOf(Word("hello", 0, 4_000, speaker.id)),
            segments = listOf(SpeakerSegment(speaker.id, 0, 4_000, "hello")),
            speakers = listOf(speaker),
            asrModel = "asr",
            diarizationModel = "diar",
            processingMs = 1,
        ),
        error = null,
    )

    private fun speaker(identity: SpeakerIdentity = SpeakerIdentity.UNKNOWN) = Speaker(
        id = 0,
        label = "Speaker 1",
        voiceEmbedding = if (identity == SpeakerIdentity.UNAVAILABLE) emptyList() else vector,
        embeddingModel = if (identity == SpeakerIdentity.UNAVAILABLE) null else model,
        identity = identity,
    )

    /** A tiny but real WAV whose bytes differ when [seed] differs, so content hashing is exercised for real. */
    private fun wav(seed: Byte): File {
        val frames = 4_000
        val data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((((i % 50) * 400) + seed).toShort())
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray(Charsets.US_ASCII)); head.putInt(36 + data.capacity())
        head.put("WAVE".toByteArray(Charsets.US_ASCII)); head.put("fmt ".toByteArray(Charsets.US_ASCII))
        head.putInt(16); head.putShort(1); head.putShort(1); head.putInt(16_000); head.putInt(32_000)
        head.putShort(2); head.putShort(16); head.put("data".toByteArray(Charsets.US_ASCII))
        head.putInt(data.capacity())
        val f = File(root, "src$seed.wav").apply { writeBytes(head.array() + data.array()) }
        return f
    }

    /** A note directory with its own audio.wav, so the repository hashes the real per-note file. */
    private fun seededNote(store: NoteStore, uid: String, audio: File): Pair<Note, File> {
        val dir = store.dir(NoteOrigin.Phone, uid).apply { mkdirs() }
        val dest = File(dir, "audio.wav").apply { writeBytes(audio.readBytes()) }
        return note(uid, dest, speaker()) to dest
    }

    private fun repo(store: NoteStore, lib: SpeakerLibrary) = NotesRepositoryImpl(
        store = store,
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
        speakerLibrary = lib,
    )

    private fun unit(vararg x: Float): List<Float> {
        val n = kotlin.math.sqrt(x.sumOf { it.toDouble() * it })
        return x.map { (it / n).toFloat() }
    }

    private fun speakerAt(id: Int, v: List<Float>, identity: SpeakerIdentity = SpeakerIdentity.UNKNOWN) = Speaker(
        id = id, label = "Speaker ${id + 1}", voiceEmbedding = v, embeddingModel = model, identity = identity,
    )

    @Test
    fun f1_renameWithRememberOffNeverEnrollsOrPromotesAMatch() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        // Seed person "Ada" with two distinct-content examples so she can be matched.
        val a1 = lib.enroll(speakerAt(0, vector), "seed-a1", "hash-a1", model, null, "Ada")
        lib.enroll(speakerAt(0, vector), "seed-a2", "hash-a2", model, a1.speaker.personId, "Ada")
        val repo = repo(store, lib)

        val (n, _) = seededNote(store, "f1", wav(1))
        // The speaker carries a provisional MATCHED suggestion.
        val matched = n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(speakerAt(0, vector, SpeakerIdentity.MATCHED).copy(label = "Ada", personId = a1.speaker.personId)),
        ))
        repo.upsert(matched)
        val before = lib.people().single()

        // User declines the match: plain rename, Remember OFF (the UI's identifySpeaker path).
        repo.renameSpeaker("f1", 0, "Ada").getOrThrow()

        val after = lib.people().single()
        assertEquals("rename must not add an example", before.exampleCount, after.exampleCount)
        assertEquals("rename must not add an independent source", before.sourceCount, after.sourceCount)
        val stored = repo.current().single().transcript!!.speakers.single()
        assertNotEquals("declined match must not become a remembered voice", SpeakerIdentity.CONFIRMED, stored.identity)
    }

    @Test
    fun f3_sameAudioUnderDifferentUidIsNotTwoIndependentSources() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)

        val (n1, _) = seededNote(store, "dup1", wav(7))
        val (n2, _) = seededNote(store, "dup2", wav(7)) // byte-identical audio, different uid
        repo.upsert(n1); repo.upsert(n2)

        repo.rememberSpeakerVoice("dup1", 0, null, "Eve").getOrThrow()
        val first = lib.people().single()
        repo.rememberSpeakerVoice("dup2", 0, first.id, "Eve").getOrThrow()

        val person = lib.people().single()
        assertEquals("identical content must not double-count", 1, person.exampleCount)
        assertEquals("identical content is one independent source", 1, person.sourceCount)
        assertEquals("must not auto-match from one independent source",
            SpeakerIdentity.UNKNOWN, lib.match(speakerAt(0, vector)).identity)
    }

    @Test
    fun f3b_genuinelyDistinctAudioBecomesTwoIndependentSources() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)

        val (n1, _) = seededNote(store, "rec1", wav(11))
        val (n2, _) = seededNote(store, "rec2", wav(22)) // different content
        repo.upsert(n1); repo.upsert(n2)

        repo.rememberSpeakerVoice("rec1", 0, null, "Eve").getOrThrow()
        val p = lib.people().single()
        repo.rememberSpeakerVoice("rec2", 0, p.id, "Eve").getOrThrow()

        assertEquals(2, lib.people().single().sourceCount)
        assertEquals(SpeakerIdentity.MATCHED, lib.match(speakerAt(0, vector)).identity)
    }

    @Test
    fun f4_noValidEmbeddingDoesNotConfirmOrCreateAPerson() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)

        val (n, _) = seededNote(store, "f4", wav(3))
        // Replace the speaker with one that has no embedding / no model (voice unavailable).
        repo.upsert(n.copy(transcript = n.transcript!!.copy(speakers = listOf(speaker(SpeakerIdentity.UNAVAILABLE)))))

        repo.rememberSpeakerVoice("f4", 0, null, "Ada").getOrThrow()

        assertTrue("no person may be created without a stored example", lib.people().isEmpty())
        val stored = repo.current().single().transcript!!.speakers.single()
        assertEquals(SpeakerIdentity.LABELED, stored.identity)
        assertNull(stored.personId)
        assertEquals("Ada", stored.label)
    }

    @Test
    fun f2b_consentWithNoModelHonestlyDoesNotPretendRemembered() = runBlocking {
        // Post-reload consent when the on-device model is absent must NOT claim a remembered voice: the default
        // production recompute seam runs the real extractor, which reports unavailable rather than guessing.
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib) // default ctor: real SpeakerVoices, no injected fixture, no model file
        val (n, _) = seededNote(store, "f2b", wav(5))
        // Simulate the reloaded state: the note has no embedding (persisted notes never carry one).
        repo.upsert(n.copy(transcript = n.transcript!!.copy(speakers = listOf(speaker().copy(voiceEmbedding = emptyList())))))

        repo.rememberSpeakerVoice("f2b", 0, null, "Ada").getOrThrow()

        assertTrue("no person/enrollment may be invented when the extractor is unavailable", lib.people().isEmpty())
        val stored = repo.current().single().transcript!!.speakers.single()
        assertEquals(SpeakerIdentity.LABELED, stored.identity)
        assertEquals("Ada", stored.label)
    }

    @Test
    fun f6_forgetVoicesRevokesTheRememberedClaimButKeepsTheName() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)

        val (n1, _) = seededNote(store, "fa", wav(31))
        val (n2, _) = seededNote(store, "fb", wav(32))
        repo.upsert(n1); repo.upsert(n2)
        repo.rememberSpeakerVoice("fa", 0, null, "Ada").getOrThrow()
        val person = lib.people().single()
        repo.rememberSpeakerVoice("fb", 0, person.id, "Ada").getOrThrow()
        assertTrue(repo.current().all { it.transcript!!.speakers.single().identity == SpeakerIdentity.CONFIRMED })

        repo.forgetPersonVoices(person.id).getOrThrow()

        assertEquals(1, lib.people().size)
        assertEquals(0, lib.people().single().exampleCount)
        for (note in repo.current()) {
            val s = note.transcript!!.speakers.single()
            assertEquals("name kept", "Ada", s.label)
            assertEquals("remembered claim revoked", SpeakerIdentity.LABELED, s.identity)
        }
    }

    @Test
    fun f6b_forgetPersonRemovesNameAndExamplesAndUnlinks() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)
        val (n, _) = seededNote(store, "fp", wav(41))
        repo.upsert(n)
        repo.rememberSpeakerVoice("fp", 0, null, "Ada").getOrThrow()
        val id = lib.people().single().id

        repo.forgetPerson(id).getOrThrow()

        assertTrue(lib.people().isEmpty())
        val s = repo.current().single().transcript!!.speakers.single()
        assertNull(s.personId)
        assertEquals(SpeakerIdentity.UNKNOWN, s.identity)
    }

    @Test
    fun f6c_clearLibraryUnlinksEveryPerson() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)
        val (n, _) = seededNote(store, "cl", wav(51))
        repo.upsert(n)
        repo.rememberSpeakerVoice("cl", 0, null, "Ada").getOrThrow()

        repo.clearSpeakerLibrary().getOrThrow()

        assertTrue(lib.people().isEmpty())
        assertEquals(SpeakerIdentity.UNKNOWN, repo.current().single().transcript!!.speakers.single().identity)
    }

    @Test
    fun deleteRemovesThatNoteExamplesButKeepsThePerson() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)
        val (n1, _) = seededNote(store, "d1", wav(61))
        val (n2, _) = seededNote(store, "d2", wav(62))
        repo.upsert(n1); repo.upsert(n2)
        repo.rememberSpeakerVoice("d1", 0, null, "Ada").getOrThrow()
        val person = lib.people().single()
        repo.rememberSpeakerVoice("d2", 0, person.id, "Ada").getOrThrow()
        assertEquals(2, lib.people().single().sourceCount)

        repo.delete("d1", alsoOnDevice = false).getOrThrow()

        assertEquals(1, lib.people().size)
        assertEquals(1, lib.people().single().sourceCount)
    }

    @Test
    fun retryWithoutNewConsentDoesNotReenroll() = runBlocking {
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib)
        val (n, _) = seededNote(store, "rt", wav(71))
        repo.upsert(n)
        repo.rememberSpeakerVoice("rt", 0, null, "Ada").getOrThrow()
        val before = lib.people().single()

        // A resuggest/retry path re-runs identify but must not write examples.
        repo.identifySpeaker("rt", 0, before.id, "Ada").getOrThrow()

        assertEquals(before.exampleCount, lib.people().single().exampleCount)
        assertEquals(before.sourceCount, lib.people().single().sourceCount)
    }
}
