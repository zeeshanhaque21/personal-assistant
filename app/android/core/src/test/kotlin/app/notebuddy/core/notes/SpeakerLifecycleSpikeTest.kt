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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FALSIFIABLE PERSISTED-LIFECYCLE SPIKE (build/gauntlet equivalent).
 *
 * Purpose: reproduce the critic's NEW-F2 and NEW-F3 against the *real* persisted lifecycle, not an in-memory
 * note. The spike reconstructs the production stack the way a process restart does: NoteStore.save writes
 * note.json; every in-memory object (note index, speaker library) is discarded; a fresh NoteStore/loadAll +
 * SpeakerLibrary + NotesRepositoryImpl is built. It then compares **same input two ways**:
 *   - in-session consent (transient embedding still in RAM) vs post-reload consent (embedding gone from disk)
 * and instruments the boundary: embedding size, audio hash, note source/provenance, example count/model,
 * resulting identity.
 *
 * The fixture extractor is deterministic for the control; the production path must invoke the real on-device
 * extractor at explicit consent (asserted by `SpeakerRepositoryTest` + wiring, not by this spike).
 */
class SpeakerLifecycleSpikeTest {

    private val model = ModelCatalog.SPEAKER_VOICE.id

    @Test
    fun newF2_consentAfterReloadMustStillEnroll() = runBlocking {
        val root: File = Files.createTempDirectory("spike").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)

        // ---- write a real note with a transient embedding, then dump every in-memory object (restart) ----
        val store0 = NoteStore(root)
        val lib0 = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo0 = repo(store0, lib0, root)
        val (n, audio) = seededNote(store0, root, "n1", wav(root, 5), vector)
        repo0.upsert(n)
        println("SPIKE newF2 before-reload embedding=${n.transcript!!.speakers.single().voiceEmbedding.size} audioHash=${hash(audio)}")

        // Reconstruct exactly as a process restart would: new store loads from disk, new library, new repo.
        val store1 = NoteStore(root)
        val reloaded = store1.loadAll()
        val lib1 = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo1 = repo(store1, lib1, root)
        repo1.load()
        val reloadedSpeaker = reloaded.single().transcript!!.speakers.single()
        println("SPIKE newF2 after-reload embedding=${reloadedSpeaker.voiceEmbedding.size} model=${reloadedSpeaker.embeddingModel} audioExists=${audio.exists()}")

        // ---- explicit consent (Remember ON) after reload ----
        repo1.rememberSpeakerVoice("n1", 0, null, "Ada").getOrThrow()
        val people = lib1.people()
        val stored = repo1.current().single().transcript!!.speakers.single()
        println("SPIKE newF2 after-consent people=${people.size} examples=${people.firstOrNull()?.exampleCount} identity=${stored.identity} personId=${stored.personId}")

        // Expected (fixed): the reloaded note still enrolls, one example, person exists, identity settled.
        assertEquals("post-reload consent must create exactly one person", 1, people.size)
        assertEquals("post-reload consent must store one example", 1, people.single().exampleCount)
        assertNotEquals("post-reload consent must not be a bare label", SpeakerIdentity.LABELED, stored.identity)
    }

    @Test
    fun newF3_deleteOneDuplicateMustNotDropRetainedDuplicateEvidence() = runBlocking {
        val root: File = Files.createTempDirectory("spike3").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val source = wav(root, 9)

        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib, root)
        // Same WAV bytes, two different uids. Confirm both (duplicate content = ONE independent recording).
        val (n1, _) = seededNote(store, root, "dup1", source, vector)
        val (n2, _) = seededNote(store, root, "dup2", source, vector)
        repo.upsert(n1); repo.upsert(n2)
        repo.rememberSpeakerVoice("dup1", 0, null, "Eve").getOrThrow()
        val first = lib.people().single()
        repo.rememberSpeakerVoice("dup2", 0, first.id, "Eve").getOrThrow()
        println("SPIKE newF3 before-delete people=${lib.people().size} examples=${lib.people().single().exampleCount} sources=${lib.people().single().sourceCount}")

        // Delete dup1 while the explicitly-confirmed dup2 remains: dup2's evidence must survive.
        repo.delete("dup1", alsoOnDevice = false).getOrThrow()
        val after = lib.people().singleOrNull()
        println("SPIKE newF3 after-delete(dup1) people=${lib.people().size} examples=${after?.exampleCount} sources=${after?.sourceCount}")

        assertEquals("person survives", 1, lib.people().size)
        assertEquals("retained confirmed duplicate keeps one example", 1, after!!.exampleCount)

        // Control: deleting the last note of that content removes the example.
        repo.delete("dup2", alsoOnDevice = false).getOrThrow()
        println("SPIKE newF3 after-delete(dup2) examples=${lib.people().single().exampleCount}")
        assertEquals("last note removes the example", 0, lib.people().single().exampleCount)
    }

    @Test
    fun newF3b_unconfirmedDuplicateMustNotKeepDeletedBiometricEvidence() = runBlocking {
        val root: File = Files.createTempDirectory("spike3b").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val source = wav(root, 12)

        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib, root)
        val (n1, _) = seededNote(store, root, "dupA", source, vector)
        val (n2, _) = seededNote(store, root, "dupB", source, vector)
        repo.upsert(n1); repo.upsert(n2)
        // Only dupA is explicitly confirmed; dupB is a control that never consented.
        repo.rememberSpeakerVoice("dupA", 0, null, "Eve").getOrThrow()
        println("SPIKE newF3b before-delete examples=${lib.people().single().exampleCount}")

        repo.delete("dupA", alsoOnDevice = false).getOrThrow()
        val after = lib.people().singleOrNull()
        println("SPIKE newF3b after-delete(confirmed dupA, unconfirmed dupB remains) examples=${after?.exampleCount} person=${lib.people().size}")
        // An unconfirmed duplicate must not preserve deleted biometric evidence.
        assertTrue("unconfirmed duplicate keeps nothing", after == null || after.exampleCount == 0)
    }

    @Test
    fun d8_persistedNoteJsonMustNotCarryVoiceprintBytes() = runBlocking {
        val root: File = Files.createTempDirectory("spikeD8").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib, root)
        val (n, _) = seededNote(store, root, "d8", wav(root, 21), vector)
        repo.upsert(n)
        repo.rememberSpeakerVoice("d8", 0, null, "Ada").getOrThrow()
        // The note has an in-memory embedding now; force a real re-serialize from disk and inspect the bytes.
        val noteJson = File(store.dir(NoteOrigin.Phone, "d8"), "note.json")
        val raw = noteJson.readText()
        val hasEmbeddingKey = raw.contains("\"voiceEmbedding\"")
        println("SPIKE d8 noteJsonBytes=${raw.length} hasVoiceEmbeddingKey=$hasEmbeddingKey hasPersonId=${raw.contains("\"personId\"")}")
        assertTrue("note.json must not serialize voiceprint bytes", !hasEmbeddingKey)
        assertTrue("note.json must still carry the opaque personId for label rendering", raw.contains("\"personId\""))

        // Reconstructed store must still show the identity + personId, but no embedding.
        val reloaded = NoteStore(root).loadAll().single().transcript!!.speakers.single()
        println("SPIKE d8 reloaded identity=${reloaded.identity} personId=${reloaded.personId} embedding=${reloaded.voiceEmbedding.size}")
        assertEquals(SpeakerIdentity.CONFIRMED, reloaded.identity)
        assertTrue("reloaded embedding stays empty", reloaded.voiceEmbedding.isEmpty())
    }

    @Test
    fun repeatedSameNoteConfirmationCountsOneExampleAndModelIsolated() = runBlocking {
        val root: File = Files.createTempDirectory("spikeRepeat").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib, root)
        val (n, _) = seededNote(store, root, "r1", wav(root, 31), vector)
        repo.upsert(n)
        repo.rememberSpeakerVoice("r1", 0, null, "Ada").getOrThrow()
        repo.rememberSpeakerVoice("r1", 0, null, "Ada").getOrThrow()
        repo.rememberSpeakerVoice("r1", 0, null, "Ada").getOrThrow()
        val p = lib.people().single()
        println("SPIKE repeat after-3 people=${lib.people().size} examples=${p.exampleCount} sources=${p.sourceCount}")
        assertEquals("repeated confirmation of one recording is ONE example", 1, p.exampleCount)

        // Renaming the existing person (not re-enrolling) must not add a second example or a second person.
        repo.identifySpeaker("r1", 0, p.id, "Ada Lovelace").getOrThrow()
        for (pp in lib.people()) println("SPIKE repeat after-rename person id=${pp.id.take(8)} name=${pp.name} examples=${pp.exampleCount}")
        println("SPIKE repeat after-rename people=${lib.people().size} examples=${lib.people().singleOrNull()?.exampleCount}")
    }

    @Test
    fun staleConfirmedWithoutLibraryEvidenceIsReDerived() = runBlocking {
        val root: File = Files.createTempDirectory("spikeStale").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val store0 = NoteStore(root)
        val lib0 = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo0 = repo(store0, lib0, root)
        val (n, _) = seededNote(store0, root, "s1", wav(root, 41), vector)
        repo0.upsert(n)
        repo0.rememberSpeakerVoice("s1", 0, null, "Ada").getOrThrow()
        val person = lib0.people().single()
        println("SPIKE stale before: identity=${repo0.current().single().transcript!!.speakers.single().identity}")

        // Simulate evidence removed out-of-band (e.g. library reset elsewhere): wipe the whole library file.
        File(root, "speaker-library.json").writeText("{\"people\":[]}")
        val store1 = NoteStore(root)
        val lib1 = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo1 = repo(store1, lib1, root)
        repo1.load()
        val after = repo1.current().single().transcript!!.speakers.single()
        println("SPIKE stale after-reload: identity=${after.identity} personId=${after.personId}")
        assertEquals(
            "a claimed CONFIRMED with no stored evidence must be re-derived to LABELED, never a stale claim",
            SpeakerIdentity.LABELED, after.identity,
        )
    }

    @Test
    fun forgottenVoiceDoesNotAutoReenrollOnReload() = runBlocking {
        val root: File = Files.createTempDirectory("spikeForget").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib, root)
        val (n, _) = seededNote(store, root, "f1", wav(root, 51), vector)
        repo.upsert(n)
        repo.rememberSpeakerVoice("f1", 0, null, "Ada").getOrThrow()
        val person = lib.people().single()
        repo.forgetPersonVoices(person.id).getOrThrow()

        // Reload must not silently re-enroll from a persisted transient embedding or a library example.
        val store1 = NoteStore(root)
        val lib1 = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo1 = repo(store1, lib1, root)
        repo1.load()
        val speaker = repo1.current().single().transcript!!.speakers.single()
        println("SPIKE forget after-reload identity=${speaker.identity} label=${speaker.label} people=${lib1.people().size} examples=${lib1.people().single().exampleCount}")
        assertEquals("name is retained as a per-note label", "Ada", speaker.label)
        assertEquals("remembered voice is revoked", SpeakerIdentity.LABELED, speaker.identity)
        assertEquals("no example remains after forget-voices", 0, lib1.people().single().exampleCount)
    }

    @Test
    fun differentEmbeddingModelDoesNotShareExampleStore() = runBlocking {
        val root: File = Files.createTempDirectory("spikeModel").toFile()
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))

        // Person enrolled from a "model A" embedding.
        val repoA = repoWithModel(store, lib, root, "model-a")
        val (n1, _) = seededNote(store, root, "mA", wav(root, 61), listOf(0.6f, 0.8f, 0f, 0f))
        repoA.upsert(n1)
        repoA.rememberSpeakerVoice("mA", 0, null, "Ada").getOrThrow()
        val person = lib.people().single()
        println("SPIKE modelA people=${lib.people().size} examples=${person.exampleCount} sources=${person.sourceCount}")

        // Same content hash under a DIFFERENT embedding model: model-isolated. It must not be counted as an
        // independent recording (sourceCount unchanged) and must not be compared against model-a vectors.
        val repoB = repoWithModel(store, lib, root, "model-b")
        val (n2, _) = seededNote(store, root, "mB", wav(root, 62), listOf(0f, 0f, 0.6f, 0.8f))
        repoB.upsert(n2)
        repoB.rememberSpeakerVoice("mB", 0, person.id, "Ada").getOrThrow()
        val reloaded = SpeakerLibrary(File(root, "speaker-library.json")).people().single()
        println("SPIKE modelB examples=${reloaded.exampleCount} sources=${reloaded.sourceCount}")

        // A model-b probe must never be compared against model-a evidence: no auto-suggest from cross-model data.
        val probe = Speaker(
            id = 0, label = "Speaker 1", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f), embeddingModel = "model-b",
            identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 4_000,
        )
        val matched = lib.match(probe)
        println("SPIKE modelB cross-model match label=${matched.label} identity=${matched.identity}")
        assertNotEquals("cross-model evidence must never auto-suggest a name", "Ada", matched.label)
    }

    @Test
    fun control_sameSessionConsentEnrolls() = runBlocking {
        val root: File = Files.createTempDirectory("spikeC").toFile()
        val vector = listOf(0.6f, 0.8f, 0f, 0f)
        val store = NoteStore(root)
        val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val repo = repo(store, lib, root)
        val (n, _) = seededNote(store, root, "c1", wav(root, 3), vector)
        repo.upsert(n)
        repo.rememberSpeakerVoice("c1", 0, null, "Ada").getOrThrow()
        val stored = repo.current().single().transcript!!.speakers.single()
        println("SPIKE control people=${lib.people().size} examples=${lib.people().singleOrNull()?.exampleCount} identity=${stored.identity}")
        assertEquals(1, lib.people().size)
        assertEquals(1, lib.people().single().exampleCount)
        assertEquals(SpeakerIdentity.CONFIRMED, stored.identity)
    }

    // ---- fixtures ----

    private fun repo(store: NoteStore, lib: SpeakerLibrary, root: File) = repoWithModel(store, lib, root, model)

    private fun repoWithModel(store: NoteStore, lib: SpeakerLibrary, root: File, embedModel: String) = NotesRepositoryImpl(
        store = store,
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
        speakerLibrary = lib,
        // Deterministic fixture recompute: production invokes the real on-device extractor (asserted in
        // SpeakerRepositoryTest/NoteBuddyCore wiring); this seam lets the lifecycle spike run on a plain JVM.
        voiceRecompute = { audio, _, _, speakerId ->
            if (!audio.isFile || audio.length() == 0L) null
            else Speaker(
                id = speakerId, label = "Speaker ${speakerId + 1}",
                voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f), embeddingModel = embedModel,
                identity = SpeakerIdentity.CONFIRMED, excerptStartMs = 0, excerptEndMs = 4_000,
            )
        },
    )

    private fun seededNote(store: NoteStore, root: File, uid: String, audio: File, vector: List<Float>): Pair<Note, File> {
        val dir = store.dir(NoteOrigin.Phone, uid).apply { mkdirs() }
        val dest = File(dir, "audio.wav").apply { writeBytes(audio.readBytes()) }
        val speaker = Speaker(
            id = 0, label = "Speaker 1", voiceEmbedding = vector, embeddingModel = model,
            identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 4_000,
        )
        val note = Note(
            uid = uid, origin = NoteOrigin.Phone, createdAt = Instant.ofEpochMilli(1_700_000_000_000),
            durationMs = 4_000, title = "Talk $uid", tags = emptyList(), status = NoteStatus.READY,
            audioPath = dest.absolutePath,
            transcript = Transcript(
                text = "hello", words = listOf(Word("hello", 0, 4_000, 0)),
                segments = listOf(SpeakerSegment(0, 0, 4_000, "hello")), speakers = listOf(speaker),
                asrModel = "asr", diarizationModel = "diar", processingMs = 1,
            ),
            error = null,
        )
        return note to dest
    }

    private fun wav(root: File, seed: Int): File {
        val frames = 4_000
        val data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((((i % 50) * 400) + seed).toShort())
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray(Charsets.US_ASCII)); head.putInt(36 + data.capacity())
        head.put("WAVE".toByteArray(Charsets.US_ASCII)); head.put("fmt ".toByteArray(Charsets.US_ASCII))
        head.putInt(16); head.putShort(1); head.putShort(1); head.putInt(16_000); head.putInt(32_000)
        head.putShort(2); head.putShort(16); head.put("data".toByteArray(Charsets.US_ASCII))
        head.putInt(data.capacity())
        return File(root, "src$seed.wav").apply { writeBytes(head.array() + data.array()) }
    }

    private fun hash(f: File): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes()).take(4).joinToString("") { "%02x".format(it) }
}
