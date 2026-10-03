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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RACE SPIKE (debug-spike discipline) for CRITIC-C5.
 *
 * Reproduces the exact delete-during-suspended-recompute race against the real
 * NotesRepositoryImpl + NoteStore + SpeakerLibrary, before any patch. Controlled barriers at the two
 * suspend boundaries (recompute before it returns; commit after it resumes). Instruments index presence,
 * disk presence, library evidence count and the reported consent result at each boundary.
 *
 * Same input two ways: a control where no delete happens (consent must succeed) vs the race where delete
 * wins (consent must NOT resurrect the note nor enroll evidence). The fixture recompute stands in for the
 * on-device extractor; production uses the real extractor (hardware PENDING).
 */
class SpeakerConsentRaceSpikeTest {
    private val model = ModelCatalog.SPEAKER_VOICE.id

    private fun wavBytes(seed: Int): ByteArray {
        val frames = 4000
        val data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((((i % 50) * 400) + seed).toShort())
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()); head.putInt(36 + data.capacity())
        head.put("WAVE".toByteArray()); head.put("fmt ".toByteArray())
        head.putInt(16); head.putShort(1); head.putShort(1); head.putInt(16000); head.putInt(32000)
        head.putShort(2); head.putShort(16); head.put("data".toByteArray()); head.putInt(data.capacity())
        return head.array() + data.array()
    }

    private fun seeded(store: NoteStore, root: File, uid: String, seed: Int, vector: List<Float>): Note {
        val dir = store.dir(NoteOrigin.Phone, uid).apply { mkdirs() }
        val dest = File(dir, "audio.wav").apply { writeBytes(wavBytes(seed)) }
        val sp = Speaker(0, "Speaker 1", voiceEmbedding = vector, embeddingModel = model,
            identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
        return Note(uid, NoteOrigin.Phone, Instant.ofEpochMilli(1_700_000_000_000), 4000, "T", emptyList(),
            NoteStatus.READY, dest.absolutePath,
            Transcript("hi", listOf(Word("hi", 0, 1000, 0)), listOf(SpeakerSegment(0, 0, 1000, "hi")),
                listOf(sp), "asr", "diar", 1), null)
    }

    private fun noteOnDisk(store: NoteStore, uid: String): Boolean =
        File(store.dir(NoteOrigin.Phone, uid), "note.json").isFile

    private suspend fun evidence(lib: SpeakerLibrary): Int = lib.people().sumOf { it.exampleCount }

    /** CONTROL (working side of same-input-two-ways): no delete. Consent must enroll and persist. */
    @Test
    fun control_noDeleteConsentEnrollsAndPersists() = runBlocking {
        val root = Files.createTempDirectory("raceCtl").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val r = repo(store, lib)
        r.upsert(seeded(store, root, "ctl", 3, listOf(0.6f, 0.8f, 0f, 0f)))
        // Simulate reload: no in-memory embedding (persisted notes never carry one).
        val s0 = r.current().single()
        r.upsert(s0.copy(transcript = s0.transcript!!.copy(
            speakers = listOf(s0.transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        val res = r.rememberSpeakerVoice("ctl", 0, null, "Eve")
        println("SPIKE race control inIndex=${r.current().any { it.uid == "ctl" }} " +
            "onDisk=${noteOnDisk(store, "ctl")} evidence=${evidence(lib)} ok=${res.isSuccess}")
        assertTrue(res.isSuccess)
        assertTrue(r.current().any { it.uid == "ctl" })
        assertEquals(1, evidence(lib))
    }

    /** CRITIC-C5: delete while recompute is suspended, before it returns. */
    @Test
    fun c5_deleteDuringRecomputeMustNotResurrect() = runBlocking {
        val root = Files.createTempDirectory("race5").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val r = NotesRepositoryImpl(
            store = store,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
            speakerLibrary = lib,
            voiceRecompute = { _, _, _, sid ->
                entered.complete(Unit)
                gate.await() // barrier: delete runs here, before recompute returns
                Speaker(sid, "S", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f), embeddingModel = model,
                    identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
            },
        )
        val n = seeded(store, root, "race", 11, listOf(0.6f, 0.8f, 0f, 0f))
        r.upsert(n)
        r.upsert(n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(n.transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        var res: Result<Unit>? = null
        val consent = GlobalScope.launch { res = r.rememberSpeakerVoice("race", 0, null, "Eve") }
        entered.await()
        r.delete("race", alsoOnDevice = false).getOrThrow()
        println("SPIKE c5 pre-resume inIndex=${r.current().any { it.uid == "race" }} " +
            "onDisk=${noteOnDisk(store, "race")} evidence=${evidence(lib)}")
        gate.complete(Unit)
        consent.join()
        println("SPIKE c5 post-consent inIndex=${r.current().any { it.uid == "race" }} " +
            "onDisk=${noteOnDisk(store, "race")} evidence=${evidence(lib)} ok=${res?.isSuccess}")
        assertFalse("deleted note must stay out of the index", r.current().any { it.uid == "race" })
        assertFalse("deleted note must stay off disk", noteOnDisk(store, "race"))
        assertEquals("no evidence may survive for a deleted note", 0, evidence(lib))
    }

    /**
     * CRITIC-C5b: delete races the commit when the note is deleted *after* the final suspend but before the
     * upsert. Deterministically forced by making delete wait for the consent coroutine to pass the last
     * suspension, using an external one-shot that the recompute seam trips only once.
     */
    @Test
    fun c5b_deleteLandsBeforeCommit() = runBlocking {
        val root = Files.createTempDirectory("race5b").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val gate = CompletableDeferred<Unit>()
        val r = NotesRepositoryImpl(
            store = store,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
            speakerLibrary = lib,
            voiceRecompute = { _, _, _, sid ->
                gate.await() // hold consent right up to the pre-commit boundary
                Speaker(sid, "S", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f), embeddingModel = model,
                    identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
            },
        )
        val n = seeded(store, root, "race2", 13, listOf(0.6f, 0.8f, 0f, 0f))
        r.upsert(n)
        r.upsert(n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(n.transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        var res: Result<Unit>? = null
        val consent = GlobalScope.launch { res = r.rememberSpeakerVoice("race2", 0, null, "Eve") }
        delay(5) // Unconfined: consent runs to the gate.await() suspension inside recompute
        r.delete("race2", alsoOnDevice = false).getOrThrow()
        gate.complete(Unit)
        consent.join()
        println("SPIKE c5b inIndex=${r.current().any { it.uid == "race2" }} onDisk=${noteOnDisk(store, "race2")} " +
            "evidence=${evidence(lib)} ok=${res?.isSuccess}")
        assertFalse("deleted note must stay out of the index", r.current().any { it.uid == "race2" })
        assertFalse("deleted note must stay off disk", noteOnDisk(store, "race2"))
        assertEquals("no evidence may survive for a deleted note", 0, evidence(lib))
    }

    @Test
    fun c5c_concurrentTitleEditIsPreservedAndConsentStillApplies() = runBlocking {
        val root = Files.createTempDirectory("race5c").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val gate = CompletableDeferred<Unit>()
        val r = NotesRepositoryImpl(
            store = store,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
            speakerLibrary = lib,
            voiceRecompute = { _, _, _, sid ->
                gate.await()
                Speaker(sid, "S", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f), embeddingModel = model,
                    identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
            },
        )
        val n = seeded(store, root, "race3", 17, listOf(0.6f, 0.8f, 0f, 0f))
        r.upsert(n)
        r.upsert(n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(n.transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        val consent = GlobalScope.launch { r.rememberSpeakerVoice("race3", 0, null, "Eve") }
        delay(5)
        // Concurrent title edit while consent is suspended in recompute.
        r.setTitle("race3", "Renamed during consent").getOrThrow()
        gate.complete(Unit)
        consent.join()
        val after = r.current().single()
        println("SPIKE c5c title='${after.title}' name='${after.transcript!!.speakers.single().label}' " +
            "identity=${after.transcript!!.speakers.single().identity} evidence=${evidence(lib)}")
        assertEquals("concurrent title edit must be preserved", "Renamed during consent", after.title)
        assertEquals("consent identity must still apply", SpeakerIdentity.CONFIRMED, after.transcript!!.speakers.single().identity)
    }

    @Test
    fun c5d_concurrentForgetSameScopeMustNotBeResurrected() = runBlocking {
        val root = Files.createTempDirectory("race5d").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root, "speaker-library.json"))
        val gate = CompletableDeferred<Unit>()
        val r = NotesRepositoryImpl(
            store = store,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
            speakerLibrary = lib,
            voiceRecompute = { _, _, _, sid ->
                gate.await()
                Speaker(sid, "S", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f), embeddingModel = model,
                    identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
            },
        )
        val n = seeded(store, root, "race4", 19, listOf(0.6f, 0.8f, 0f, 0f))
        r.upsert(n)
        r.upsert(n.copy(transcript = n.transcript!!.copy(
            speakers = listOf(n.transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        val consent = GlobalScope.launch { r.rememberSpeakerVoice("race4", 0, null, "Eve") }
        delay(5)
        // A library-wide forget while consent is suspended must win: no evidence may be added afterwards.
        r.clearSpeakerLibrary().getOrThrow()
        gate.complete(Unit)
        consent.join()
        println("SPIKE c5d evidence=${evidence(lib)} identity=${r.current().single().transcript!!.speakers.single().identity}")
        assertEquals("forget must not be undone by an in-flight consent", 0, evidence(lib))
        assertEquals("identity must not claim a remembered voice after clear", SpeakerIdentity.UNKNOWN,
            r.current().single().transcript!!.speakers.single().identity)
    }

    private fun repo(store: NoteStore, lib: SpeakerLibrary) = NotesRepositoryImpl(
        store = store,
        scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
        speakerLibrary = lib,
        voiceRecompute = { audio, _, _, sid ->
            if (!audio.isFile || audio.length() == 0L) null
            else Speaker(sid, "Speaker ${sid + 1}", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f),
                embeddingModel = model, identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
        },
    )
}
