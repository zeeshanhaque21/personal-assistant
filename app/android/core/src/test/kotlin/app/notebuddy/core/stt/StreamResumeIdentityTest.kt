package app.notebuddy.core.stt

import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.queue.PipelineCheckpoint
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Resume after a kill produces identical output" (plan P1 acceptance), for a kill *during transcription*.
 *
 * The device run that proved resume on a real file (tmp/dp_check4) was killed during diarization, and the 77-minute
 * run had no uninterrupted reference, so the mid-STT leg had no evidence at all: the claim rested on the argument
 * that the decode loop reads only checkpointed fields. This test turns that argument into a run: the loop is driven
 * once end-to-end and once through a simulated kill plus a JSON round trip, over the same synthetic WAV, with a
 * recognizer whose output is derived from the exact samples it is handed. A dropped field changes a window boundary
 * or a word list, the samples the recognizer sees change, and the two runs stop matching.
 *
 * The recognizer is injected through the internal constructor; a test that pre-fills `speechEnds` and sets `vadDone`
 * never opens the VAD model, so this needs no model file, no ONNX runtime and no device.
 */
class StreamResumeIdentityTest {

    private val dir: File = Files.createTempDirectory("streamresume").toFile()
    private val rate = 16_000
    private val seconds = 120

    /** 120 s of 16 kHz mono PCM: long enough for ~9 windows of [ChunkedTranscriber.MAX_CHUNK_SECONDS]. */
    private fun wav(): File {
        val frames = seconds * rate
        val data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((((i % 64) / 64f) * 32767f).toInt().toShort())
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray(Charsets.US_ASCII))
        head.putInt(36 + data.capacity())
        head.put("WAVE".toByteArray(Charsets.US_ASCII))
        head.put("fmt ".toByteArray(Charsets.US_ASCII))
        head.putInt(16)
        head.putShort(1)
        head.putShort(1)
        head.putInt(rate)
        head.putInt(rate * 2)
        head.putShort(2)
        head.putShort(16)
        head.put("data".toByteArray(Charsets.US_ASCII))
        head.putInt(data.capacity())
        val file = File(dir, "long.wav")
        file.writeBytes(head.array() + data.array())
        file.deleteOnExit()
        return file
    }

    /** Decode calls served, so the test can tell a real resume from a silent restart from zero. */
    private var decodes = 0

    /**
     * Deterministic stand-in for Parakeet: the word text carries a checksum of the samples it was handed, so any
     * window boundary the two runs disagree on shows up as different text. Words start at the window head, so the
     * head-drop retry ladder never fires and the loop stays on the measured path.
     */
    private val recognize: (FloatArray, Int) -> SttResult = { samples, _ ->
        decodes++
        var sum = 0
        for (s in samples) sum = sum * 31 + (s * 1000f).roundToInt()
        val words = ArrayList<SttWord>(samples.size / 8_000)
        var k = 0
        while ((k + 1) * 8_000 <= samples.size) {
            words += SttWord("w${sum}_$k", k * 0.5f, k * 0.5f + 0.4f)
            k++
        }
        SttResult(words.joinToString(" ") { it.text }, words, 0L)
    }

    private fun transcriber() = ChunkedTranscriber(recognize, "unused.onnx", ChunkedTranscriber.MAX_CHUNK_SECONDS)

    private fun freshState() = SttStreamState().apply {
        vadDone = true
        // No VAD cut points: every window ends at the hard cap, which keeps the two runs' windows comparable
        // without the model. The cut points are checkpointed either way and are covered by PipelineCheckpointTest.
        speechEnds = IntArray(0)
    }

    @Test
    fun aKillMidTranscriptionResumesToTheSameTranscript() {
        val file = wav()
        val bytes = file.length()
        val modified = file.lastModified()
        val ckptFile = PipelineCheckpoint.file(dir)

        // Uninterrupted reference.
        val whole = transcriber().use { t ->
            WindowedWavReader.open(file).use { t.transcribeStream(it, freshState()) }
        }
        val wholeDecodes = decodes
        decodes = 0

        // Same run, killed after the third window, resumed in a new transcriber over a newly opened reader.
        val interrupted = freshState()
        var killed = false
        try {
            WindowedWavReader.open(file).use { reader ->
                transcriber().use { t ->
                    t.transcribeStream(reader, interrupted) { s ->
                        if (s.chunkStarts.size == 3) throw SimulatedKill()
                    }
                }
            }
        } catch (e: SimulatedKill) {
            killed = true
        }
        assertTrue("the kill must land mid-transcription", killed)
        assertTrue("the kill must land before the end", interrupted.offset < interrupted.totalFrames)

        PipelineCheckpoint(bytes, modified, interrupted).save(ckptFile)
        val resumed = PipelineCheckpoint.read(ckptFile, bytes, modified)!!.stt!!
        assertEquals("the checkpoint must carry the words decoded before the kill", 3, resumed.chunkStarts.size)
        assertEquals("the resumed run must not redo the VAD pass", true, resumed.vadDone)

        decodes = 0
        val after = transcriber().use { t ->
            WindowedWavReader.open(file).use { t.transcribeStream(it, resumed) }
        }

        assertEquals("word spans", whole.words.map { it.startSec to it.endSec }, after.words.map { it.startSec to it.endSec })
        assertEquals("resumed text", whole.text, after.text)
        assertEquals("resumed words", whole.words, after.words)
        assertEquals("window count", whole.words.size, after.words.size)
        assertTrue("the reference run must span several windows", whole.words.size > 3)
        // A resume that silently started over would still match the words above, so pin the work actually skipped:
        // the checkpoint sits at chunk 3's start, so exactly the three windows decoded before the kill are gone.
        assertEquals("windows decoded after the resume", wholeDecodes - 3, decodes)
    }

    private class SimulatedKill : RuntimeException()
}
