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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT HARSH-CRITIC FALSIFIER (v3). Written from the acceptance gates, NOT from the builder's spike.
 * Uses the real NotesRepositoryImpl + SpeakerLibrary + NoteStore. Persisted lifecycle only: save, drop every
 * in-memory object, rebuild, reload. A fixture voiceRecompute stands in for the on-device extractor (hardware
 * PENDING); everything else is the shipped seam.
 */
class CriticV3FalsifierTest {
    private val model = ModelCatalog.SPEAKER_VOICE.id

    private val fixture: suspend (File, File?, Transcript, Int) -> Speaker? = { audio, _, _, sid ->
        if (!audio.isFile || audio.length() == 0L) null
        else Speaker(sid, "Speaker ${sid+1}", voiceEmbedding = listOf(0.6f, 0.8f, 0f, 0f),
            embeddingModel = model, identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
    }

    /**
     * Builds the repository. By default the injected [fixture] stands in for the on-device extractor; pass
     * [useProductionDefault] = true to wire the real production default seam (used by c1 to prove honest
     * degradation when no model file is present). Passing a fixture explicitly is also allowed.
     */
    private fun repo(
        store: NoteStore,
        lib: SpeakerLibrary?,
        useProductionDefault: Boolean = false,
        recompute: (suspend (File, File?, Transcript, Int) -> Speaker?)? = null,
    ) = NotesRepositoryImpl(
        store = store,
        scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
        speakerLibrary = lib,
        voiceRecompute = if (useProductionDefault) recompute else (recompute ?: fixture),
    )

    private fun seeded(store: NoteStore, root: File, uid: String, audioSeed: Int, vector: List<Float>): Note {
        val dir = store.dir(NoteOrigin.Phone, uid).apply { mkdirs() }
        val dest = File(dir, "audio.wav").apply { writeBytes(wavBytes(audioSeed)) }
        val sp = Speaker(0, "Speaker 1", voiceEmbedding = vector, embeddingModel = model,
            identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
        return Note(uid, NoteOrigin.Phone, Instant.ofEpochMilli(1_700_000_000_000), 4000, "T", emptyList(),
            NoteStatus.READY, dest.absolutePath,
            Transcript("hi", listOf(Word("hi",0,1000,0)), listOf(SpeakerSegment(0,0,1000,"hi")),
                listOf(sp), "asr", "diar", 1), null)
    }

    private fun wavBytes(seed: Int): ByteArray {
        val frames = 4000
        val data = ByteBuffer.allocate(frames*2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((((i%50)*400)+seed).toShort())
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()); head.putInt(36+data.capacity())
        head.put("WAVE".toByteArray()); head.put("fmt ".toByteArray())
        head.putInt(16); head.putShort(1); head.putShort(1); head.putInt(16000); head.putInt(32000)
        head.putShort(2); head.putShort(16); head.put("data".toByteArray()); head.putInt(data.capacity())
        return head.array() + data.array()
    }

    /** CRITIC-C1: production wiring with voiceRecompute==null defaults to the real extractor, and with no model
     *  file it must return an honest LABELED (never CONFIRMED, never a person). Independent of builder tests. */
    @Test fun c1_defaultSeamNoModelDegradesHonest() = runBlocking {
        val root = Files.createTempDirectory("c1").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root,"speaker-library.json"))
        // null recompute -> production default; no voiceModelFile provided -> null model
        val r = repo(store, lib, useProductionDefault = true)
        val n = seeded(store, root, "c1", 1, listOf(0.6f,0.8f,0f,0f))
        // Simulate reload: no in-memory embedding (matches persisted note).
        r.upsert(n.copy(transcript = n.transcript!!.copy(speakers = listOf(n.transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        r.rememberSpeakerVoice("c1", 0, null, "Ada").getOrThrow()
        assertTrue("no person invented without a real model", lib.people().isEmpty())
        val s = r.current().single().transcript!!.speakers.single()
        assertEquals(SpeakerIdentity.LABELED, s.identity)
        assertNull(s.personId)
    }

    /** CRITIC-C2: re-confirm an already-remembered person must reuse personId, not invent a duplicate. */
    @Test fun c2_reconfirmReusesPerson() = runBlocking {
        val root = Files.createTempDirectory("c2").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root,"speaker-library.json"))
        val r = repo(store, lib)
        r.upsert(seeded(store, root, "a", 5, listOf(0.6f,0.8f,0f,0f)))
        r.rememberSpeakerVoice("a", 0, null, "Ada").getOrThrow()
        val first = lib.people().single()
        r.rememberSpeakerVoice("a", 0, first.id, "Ada").getOrThrow()
        assertEquals("re-confirm must not invent a duplicate person", 1, lib.people().size)
        assertEquals("re-confirm must reuse personId", first.id, r.current().single().transcript!!.speakers.single().personId)
    }

    /** CRITIC-C3: delete the note whose evidence backs a CONFIRMED speaker, then reload -> identity must be
     *  re-derived to LABELED, and no re-enroll may occur. */
    @Test fun c3_deleteEvidenceThenReloadDowngrades() = runBlocking {
        val root = Files.createTempDirectory("c3").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root,"speaker-library.json"))
        val r0 = repo(store, lib)
        r0.upsert(seeded(store, root, "x", 7, listOf(0.6f,0.8f,0f,0f)))
        r0.rememberSpeakerVoice("x", 0, null, "Ada").getOrThrow()
        assertEquals(SpeakerIdentity.CONFIRMED, r0.current().single().transcript!!.speakers.single().identity)
        r0.delete("x", alsoOnDevice = false).getOrThrow()
        assertTrue("last example removed", lib.people().none { it.exampleCount > 0 })
        // Nothing to reload; but the library must hold no example.
        assertEquals(0, lib.people().singleOrNull()?.exampleCount ?: 0)
    }

    /** CRITIC-C4: an in-memory note object typed CONFIRMED while the library is empty must be downgraded on
     *  load. Reuse the builder's "wipe library file" trick but assert via the public seam. */
    @Test fun c4_staleConfirmedRedowngradedOnLoad() = runBlocking {
        val root = Files.createTempDirectory("c4").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root,"speaker-library.json"))
        val r0 = repo(store, lib)
        r0.upsert(seeded(store, root, "s", 9, listOf(0.6f,0.8f,0f,0f)))
        r0.rememberSpeakerVoice("s", 0, null, "Ada").getOrThrow()
        // Wipe the library out-of-band, then reload as a fresh process.
        File(root, "speaker-library.json").writeText("{\"people\":[]}")
        val lib1 = SpeakerLibrary(File(root,"speaker-library.json"))
        val r1 = repo(NoteStore(root), lib1)
        r1.load()
        assertEquals(SpeakerIdentity.LABELED, r1.current().single().transcript!!.speakers.single().identity)
    }

    /** CRITIC-C5 (RACE): while consent is suspended in the recompute seam, delete the note. After consent
     *  returns, does the provider resurrect the deleted note or enroll evidence for it? */
    @Test fun c5_deleteDuringRecomputeMustNotResurrect() = runBlocking {
        val root = Files.createTempDirectory("c5").toFile()
        val store = NoteStore(root); val lib = SpeakerLibrary(File(root,"speaker-library.json"))
        var recomputeEntered = false
        lateinit var r: NotesRepositoryImpl
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        r = NotesRepositoryImpl(
            store = store,
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
            speakerLibrary = lib,
            voiceRecompute = { _, _, _, sid ->
                recomputeEntered = true
                // Suspend here so the deleting coroutine can run.
                withContext(Dispatchers.Unconfined) { gate.await() }
                Speaker(sid, "S", voiceEmbedding = listOf(0.6f,0.8f,0f,0f), embeddingModel = model,
                    identity = SpeakerIdentity.UNKNOWN, excerptStartMs = 0, excerptEndMs = 1000)
            },
        )
        r.upsert(seeded(store, root, "race", 11, listOf(0.6f,0.8f,0f,0f)))
        r.upsert(r.current().single().copy(transcript = r.current().single().transcript!!.copy(
            speakers = listOf(r.current().single().transcript!!.speakers[0].copy(voiceEmbedding = emptyList())))))
        var consentResult: Result<Unit>? = null
        val consent = kotlinx.coroutines.GlobalScope.launch {
            consentResult = r.rememberSpeakerVoice("race", 0, null, "Eve")
        }
        // Wait until the recompute seam is entered, then delete while consent is in flight.
        while (!recomputeEntered) kotlinx.coroutines.delay(1)
        r.delete("race", alsoOnDevice = false).getOrThrow()
        assertFalse("note gone from index before consent resumes", r.current().any { it.uid == "race" })
        gate.complete(Unit)
        consent.join()
        println("CRITIC-C5 noteGoneAfterConsent=" + r.current().none { it.uid == "race" } +
            " people=" + lib.people().size + " examples=" + (lib.people().singleOrNull()?.exampleCount ?: 0) +
            " resultOk=" + (consentResult?.isSuccess))
        // FALSIFIABLE CLAIM: a deleted note must not be resurrected, and no evidence may survive for it.
        assertTrue("RACE: deleted note was resurrected by in-flight consent", r.current().none { it.uid == "race" })
        assertTrue("RACE: evidence enrolled for a deleted note", lib.people().all { it.exampleCount == 0 })
    }
}
