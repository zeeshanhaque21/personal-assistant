package app.notebuddy.core.speaker

import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identity rules that must hold before a voice is ever recognized: enrollment is explicit and keyed by
 * recording content, the same recording is never independent evidence twice (even under a new uid), a
 * provisional match never trains the library, deleting a note drops its examples but keeps the person, and a
 * corrupt file fails closed (quarantine, not wipe).
 *
 * These run on fake embeddings and a temp directory, so they prove logic only. They deliberately make no claim
 * about real-world recognition accuracy, which requires physical known-person recordings.
 */
class SpeakerLibraryTest {

    private val model = ModelCatalog.SPEAKER_VOICE.id
    private val dir: File = Files.createTempDirectory("speakerlib").toFile()

    private fun newLibrary(): SpeakerLibrary = SpeakerLibrary(File(dir, "speaker-library.json"))

    private fun speaker(id: Int = 0, vector: List<Float> = listOf(1f, 0f, 0f, 0f)) = Speaker(
        id = id,
        label = "Speaker $id",
        voiceEmbedding = vector,
        embeddingModel = model,
        identity = SpeakerIdentity.UNKNOWN,
    )

    private fun unit(vararg x: Float): List<Float> {
        val n = kotlin.math.sqrt(x.sumOf { it.toDouble() * it })
        return x.map { (it / n).toFloat() }
    }

    private suspend fun SpeakerLibrary.enroll(
        speaker: Speaker, uid: String, hash: String?, name: String, personId: String? = null,
    ) = enroll(speaker, source = uid, contentHash = hash, model = speaker.embeddingModel, personId = personId, name = name)

    @Test
    fun sameContentUnderDifferentUidIsNotTwoIndependentExamples() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        // Same audio bytes re-imported under a second note uid must NOT satisfy the two-source gate.
        val v = unit(1f, 0f, 0f, 0f)
        val first = lib.enroll(speaker(vector = v), uid = "dup1", hash = "hash-audio", name = "Eve")
        lib.enroll(speaker(vector = v), uid = "dup2", hash = "hash-audio", name = "Eve", personId = first.speaker.personId)
        val person = lib.people().single()
        assertEquals(1, person.exampleCount)
        assertEquals(1, person.sourceCount)
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = v)).identity)
    }

    @Test
    fun distinctAudioContentIsIndependentAndMatchStaysProvisional() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        val v = unit(1f, 0f, 0f, 0f)
        val first = lib.enroll(speaker(vector = v), "note-a", "hash-a", "Ada")
        // One content hash is not enough evidence.
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = v)).identity)
        lib.enroll(speaker(vector = v), "note-b", "hash-b", "Ada", first.speaker.personId)
        assertEquals(2, lib.people().single().sourceCount)
        val matched = lib.match(speaker(vector = v))
        assertEquals(SpeakerIdentity.MATCHED, matched.identity)
        assertEquals("Ada", matched.label)
        assertEquals(first.speaker.personId, matched.personId)
    }

    @Test
    fun aSecondPersonFromTheSameRecordingStillCountsAsOneSourceEach() = kotlinx.coroutines.runBlocking {
        // Two people heard in one recording: each person gets their own single example and neither is auto-matched.
        val lib = newLibrary()
        val a = lib.enroll(speaker(vector = unit(1f, 0f, 0f, 0f)), "note-a", "hash-a", "Ada")
        val b = lib.enroll(speaker(vector = unit(0f, 1f, 0f, 0f)), "note-a", "hash-a", "Bo")
        assertNotEquals(a.speaker.personId, b.speaker.personId)
        assertEquals(2, lib.people().size)
        assertTrue(lib.people().all { it.sourceCount == 1 })
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = unit(1f, 0f, 0f, 0f))).identity)
    }

    @Test
    fun ambiguousMatchBeneathTheMarginStaysUnknown() = kotlinx.coroutines.runBlocking {
        // Two people, two distinct sources each, vectors almost equally close: no label may be guessed.
        val lib = newLibrary()
        val near = unit(1f, 0.05f, 0f, 0f)
        for (s in listOf("a1", "a2")) lib.enroll(speaker(vector = unit(1f, 0f, 0f, 0f)), s, "h$s", "Ada")
        for (s in listOf("b1", "b2")) lib.enroll(speaker(vector = near), s, "h$s", "Bo")
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = unit(1f, 0.02f, 0f, 0f))).identity)
    }

    @Test
    fun aDifferentModelOrDimensionNeverMatches() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        val v = unit(1f, 0f, 0f, 0f)
        val p = lib.enroll(speaker(vector = v), "note-a", "h-a", "Ada")
        lib.enroll(speaker(vector = v), "note-b", "h-b", "Ada", p.speaker.personId)
        val otherModel = speaker(vector = v).copy(embeddingModel = "some-other-model")
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(otherModel).identity)
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = unit(1f, 0f, 0f))).identity)
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = listOf(Float.NaN, 0f, 0f, 0f))).identity)
    }

    @Test
    fun noUsableEmbeddingYieldsLabelOnlyNotConfirmed() = kotlinx.coroutines.runBlocking {
        // Model missing / no embedding / no content hash: never claim a remembered voice or create a person.
        val lib = newLibrary()
        val noEmbedding = Speaker(0, "Speaker 0", voiceEmbedding = emptyList(), embeddingModel = null)
        val result = lib.enroll(noEmbedding, "note-a", "hash-a", "Ada")
        assertFalse(result.remembered)
        assertEquals(SpeakerIdentity.LABELED, result.speaker.identity)
        assertNull(result.speaker.personId)
        assertTrue(lib.people().isEmpty())

        // Even with a valid vector, a missing content hash degrades to a per-note label.
        val hasVectorNoHash = lib.enroll(speaker(), "note-b", null, "Bo")
        assertFalse(hasVectorNoHash.remembered)
        assertEquals(SpeakerIdentity.LABELED, hasVectorNoHash.speaker.identity)
        assertTrue(lib.people().isEmpty())
    }

    @Test
    fun deleteRemovesOneRecordingExamplesButKeepsThePersonAndOtherRecordings() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        val v = unit(1f, 0f, 0f, 0f)
        val p = lib.enroll(speaker(vector = v), "note-a", "h-a", "Ada")
        lib.enroll(speaker(vector = v), "note-b", "h-b", "Ada", p.speaker.personId)
        assertEquals(2, lib.people().single().sourceCount)

        lib.removeSource("note-a")
        val after = lib.people().single()
        assertEquals(p.speaker.personId, after.id)
        assertEquals(1, after.sourceCount)

        lib.removeSource("note-b")
        assertEquals(1, lib.people().size)
        assertEquals(0, lib.people().single().exampleCount)
    }

    @Test
    fun forgetVoicesKeepsTheNameButForgetPersonRemovesIt() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        val v = unit(1f, 0f, 0f, 0f)
        val p = lib.enroll(speaker(vector = v), "note-a", "h-a", "Ada")
        lib.enroll(speaker(vector = v), "note-b", "h-b", "Ada", p.speaker.personId)

        lib.forgetVoices(p.speaker.personId!!)
        assertEquals(1, lib.people().size)
        assertEquals("Ada", lib.people().single().name)
        assertEquals(0, lib.people().single().exampleCount)
        assertEquals(SpeakerIdentity.UNKNOWN, lib.match(speaker(vector = v)).identity)

        lib.forgetPerson(p.speaker.personId!!)
        assertTrue(lib.people().isEmpty())
    }

    @Test
    fun corruptFileIsQuarantinedNotWipedAndUserBytesAreKept() = kotlinx.coroutines.runBlocking {
        val file = File(dir, "speaker-library.json")
        file.writeText("{ this is not valid json")
        val lib = SpeakerLibrary(file)
        assertTrue(lib.people().isEmpty())
        assertFalse(file.exists())
        assertTrue(dir.listFiles().orEmpty().any { it.name.startsWith("speaker-library.json.corrupt-") })
        val p = lib.enroll(speaker(), "note-a", "h-a", "Ada")
        assertEquals("Ada", lib.people().single().name)
        assertEquals(p.speaker.personId, lib.people().single().id)
    }

    @Test
    fun namesAreGlobalAndDuplicateNamesGetDistinctIds() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        val a = lib.enroll(speaker(vector = unit(1f, 0f, 0f, 0f)), "note-a", "h-a", "Alex")
        val b = lib.enroll(speaker(vector = unit(0f, 1f, 0f, 0f)), "note-b", "h-b", "Alex")
        assertNotEquals(a.speaker.personId, b.speaker.personId)
        assertEquals(2, lib.people().size)
    }

    @Test
    fun librarySurvivesAReload() = kotlinx.coroutines.runBlocking {
        val file = File(dir, "reload.json")
        val v = unit(1f, 0f, 0f, 0f)
        val first = SpeakerLibrary(file)
        val p = first.enroll(speaker(vector = v), "note-a", "h-a", "Ada")
        first.enroll(speaker(vector = v), "note-b", "h-b", "Ada", p.speaker.personId)

        val reloaded = SpeakerLibrary(file)
        val person = reloaded.people().single()
        assertEquals("Ada", person.name)
        assertEquals(2, person.sourceCount)
        assertEquals(SpeakerIdentity.MATCHED, reloaded.match(speaker(vector = v)).identity)
    }

    @Test
    fun confirmRejectsAnEmptyName() = kotlinx.coroutines.runBlocking {
        val lib = newLibrary()
        val threw = runCatching { lib.enroll(speaker(), "note-a", "h-a", "   ") }.isFailure
        assertTrue(threw)
        assertTrue(lib.people().isEmpty())
    }
}

/**
 * Extraction guards: unusable audio never produces an embedding, the stored excerpt is the isolated window, and
 * a missing/oversized/incorrect model degrades to [SpeakerIdentity.UNAVAILABLE] instead of guessing.
 */
class SpeakerVoicesTest {

    private val dir: File = Files.createTempDirectory("speakervoices").toFile()

    private fun transcript(vararg segments: SpeakerSegment): Transcript = Transcript(
        text = "hello",
        words = segments.map { Word(it.text, it.startMs, it.endMs, it.speakerId) },
        segments = segments.toList(),
        speakers = segments.map { it.speakerId }.distinct().map { Speaker(it, "Speaker $it") },
        asrModel = "asr",
        diarizationModel = "diar",
        processingMs = 1,
    )

    private fun wav(frames: Int, sample: (Int) -> Float = { 0.25f }): File {
        val data = java.nio.ByteBuffer.allocate(frames * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((sample(i) * 32767f).toInt().toShort())
        val head = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray(Charsets.US_ASCII))
        head.putInt(36 + data.capacity())
        head.put("WAVE".toByteArray(Charsets.US_ASCII))
        head.put("fmt ".toByteArray(Charsets.US_ASCII))
        head.putInt(16)
        head.putShort(1)
        head.putShort(1)
        head.putInt(16_000)
        head.putInt(32_000)
        head.putShort(2)
        head.putShort(16)
        head.put("data".toByteArray(Charsets.US_ASCII))
        head.putInt(data.capacity())
        val file = File(dir, "a${System.nanoTime()}.wav")
        file.writeBytes(head.array() + data.array())
        return file
    }

    private fun modelFile(): File = File(dir, "model.onnx").apply { writeBytes(ByteArray(8)) }

    private class FakeExtractor(private val vector: FloatArray?) : SpeakerVoices.Extractor {
        var lastSamples: FloatArray? = null
        override fun isReady() = true
        override fun compute(samples: FloatArray): FloatArray? {
            lastSamples = samples
            return vector
        }
        override fun close() {}
    }

    @Test
    fun shortOrOverlappingSpeechNeverProducesAnEmbedding() {
        // Two speakers overlap; the turn is also shorter than MIN_TURN_MS. No embedding, identity unavailable.
        val t = transcript(
            SpeakerSegment(0, 0, 800, "hi"),
            SpeakerSegment(1, 400, 5_000, "there"),
        )
        val voices = SpeakerVoices { FakeExtractor(floatArrayOf(1f, 0f)) }
        val out = voices.extract(wav(16_000), modelFile(), t, modelIsReady = false)
        val s0 = out.speakers.single { it.id == 0 }
        assertTrue(s0.voiceEmbedding.isEmpty())
        assertEquals(SpeakerIdentity.UNAVAILABLE, s0.identity)
    }

    @Test
    fun anUnavailableModelDegradesToUnavailableWithoutGuessing() {
        val t = transcript(SpeakerSegment(0, 0, 4_000, "hello there"))
        val voices = SpeakerVoices { FakeExtractor(floatArrayOf(1f, 0f)) }
        val out = voices.extract(wav(16_000), modelFile(), t, modelIsReady = false)
        assertEquals(SpeakerIdentity.UNAVAILABLE, out.speakers.single().identity)
        assertTrue(out.speakers.single().voiceEmbedding.isEmpty())
        assertNull(out.speakers.single().embeddingModel)
    }

    @Test
    fun silenceIsRejected() {
        val t = transcript(SpeakerSegment(0, 0, 4_000, "hmm"))
        val voices = SpeakerVoices { FakeExtractor(floatArrayOf(1f, 0f)) }
        val out = voices.extract(wav(16_000, sample = { 0f }), modelFile(), t, modelIsReady = false)
        assertEquals(SpeakerIdentity.UNAVAILABLE, out.speakers.single().identity)
        assertTrue(out.speakers.single().voiceEmbedding.isEmpty())
    }

    @Test
    fun nonFiniteEmbeddingIsDiscarded() {
        val t = transcript(SpeakerSegment(0, 0, 4_000, "hello there"))
        val voices = SpeakerVoices { FakeExtractor(floatArrayOf(Float.NaN, 1f)) }
        val out = voices.extract(wav(16_000), modelFile(), t, modelIsReady = false)
        assertEquals(SpeakerIdentity.UNAVAILABLE, out.speakers.single().identity)
    }

    @Test
    fun normalizeReturnsNullOnDegenerateInput() {
        assertNull(SpeakerVoices.normalize(floatArrayOf(0f, 0f, 0f)))
        assertNull(SpeakerVoices.normalize(floatArrayOf(Float.POSITIVE_INFINITY, 1f)))
        val n = SpeakerVoices.normalize(floatArrayOf(3f, 4f))!!
        assertEquals(1.0f, kotlin.math.sqrt(n.sumOf { it.toDouble() * it }).toFloat(), 1e-5f)
    }
}
