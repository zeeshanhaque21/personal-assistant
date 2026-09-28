package app.notebuddy.core.stt.google

import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.stt.SttWord
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The parts of the Google engines that run without a device: [Pcm]'s speech spans over a known WAV, and
 * [WordTiming]'s placement of untimed words. Both feed the transcript the aligner consumes, so a wrong span or a
 * non-monotonic word time is a visible defect in every note the engines produce.
 */
class GoogleSttTimingTest {

    /** 16 kHz mono 16-bit WAV: [silenceSec] quiet, [toneSec] a 440 Hz tone, [silenceSec] quiet again. */
    private fun wav(silenceSec: Double, toneSec: Double): File {
        val rate = 16_000
        val quiet = (rate * silenceSec).toInt()
        val loud = (rate * toneSec).toInt()
        val samples = ShortArray(quiet * 2 + loud)
        for (i in 0 until loud) {
            samples[quiet + i] = (0.5 * Short.MAX_VALUE * sin(2.0 * Math.PI * 440.0 * i / rate)).toInt().toShort()
        }
        val bytes = ByteBuffer.allocate(44 + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + samples.size * 2).put("WAVE".toByteArray())
        bytes.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        bytes.put("data".toByteArray()).putInt(samples.size * 2)
        for (s in samples) bytes.putShort(s)
        val file = File.createTempFile("stt-timing", ".wav")
        file.writeBytes(bytes.array())
        file.deleteOnExit()
        return file
    }

    @Test
    fun speechSpanCoversTheToneOnly() {
        val file = wav(silenceSec = 1.0, toneSec = 1.5)
        WindowedWavReader.open(file).use { reader ->
            val spans = Pcm.energySpans(reader)
            assertEquals("one run of speech", 1, spans.size)
            assertEquals(1.0f, spans[0][0], 0.2f)
            assertEquals(2.5f, spans[0][1], 0.2f)
        }
    }

    @Test
    fun allQuietFileReportsNoSpeech() {
        val file = wav(silenceSec = 0.0, toneSec = 0.0)
        WindowedWavReader.open(file).use { reader ->
            assertTrue(Pcm.energySpans(reader).isEmpty())
        }
    }

    @Test
    fun wordsArePlacedInsideTheSpanInOrder() {
        val words = listOf("one", "two", "three", "four", "five")
        val placed = WordTiming.distribute(words, listOf(floatArrayOf(1f, 2.5f)), durationSec = 4f)
        assertEquals(words, placed.map { it.text })
        assertEquals(1f, placed.first().startSec, 0.01f)
        assertEquals(2.5f, placed.last().endSec, 0.01f)
        for (i in 1 until placed.size) {
            assertTrue("word $i starts after the previous ends", placed[i].startSec >= placed[i - 1].endSec - 1e-4f)
            assertTrue("word $i has positive length", placed[i].endSec > placed[i].startSec)
        }
    }

    @Test
    fun wordsSpreadOverEverySpan() {
        val spans = listOf(floatArrayOf(0f, 1f), floatArrayOf(2f, 3f), floatArrayOf(4f, 5f))
        val placed = WordTiming.distribute(listOf("a", "b", "c", "d", "e", "f"), spans, durationSec = 6f)
        assertEquals(6, placed.size)
        assertTrue("first word in the first span", placed.first().startSec >= 0f && placed.first().startSec < 1f)
        assertTrue("last word in the last span", placed.last().endSec > 4f && placed.last().endSec <= 5f)
    }

    @Test
    fun noSpansFallsBackToWholeFile() {
        val placed = WordTiming.distribute(listOf("a", "b", "c"), emptyList(), durationSec = 3f)
        assertEquals(3, placed.size)
        assertEquals(0f, placed.first().startSec, 1e-4f)
        assertEquals(3f, placed.last().endSec, 1e-3f)
    }

    @Test
    fun moreWordsThanSpansStillMonotonic() {
        val spans = listOf(floatArrayOf(0.5f, 1f))
        val placed = WordTiming.distribute(List(12) { "w$it" }, spans, durationSec = 2f)
        assertEquals(12, placed.size)
        for (i in 1 until placed.size) {
            assertTrue(placed[i].startSec >= placed[i - 1].startSec)
        }
        assertEquals(0.5f, placed.first().startSec, 0.01f)
        assertEquals(1f, placed.last().endSec, 0.01f)
    }

    @Test
    fun platformWordTimesGetAnEndFromTheNextWord() {
        val words = listOf(
            SttWord("hello", 0.5f, 0.5f),
            SttWord("there", 0.9f, 0.9f),
            SttWord("friend", 1.4f, 1.4f),
        )
        val filled = WordTiming.fillEnds(words, durationSec = 10f)
        assertEquals(0.5f, filled[0].startSec, 1e-4f)
        assertEquals(0.9f, filled[0].endSec, 1e-4f)
        assertEquals(1.4f, filled[1].endSec, 1e-4f)
        assertEquals(10f, filled[2].endSec, 1e-4f)
        for (w in filled) assertTrue("${w.text} has length", w.endSec > w.startSec)
    }

    @Test
    fun lastWordOnATooShortFileStillHasLength() {
        val filled = WordTiming.fillEnds(listOf(SttWord("end", 4.9f, 4.9f)), durationSec = 5f)
        assertEquals(4.9f, filled[0].startSec, 1e-4f)
        assertTrue("last word not zero length", filled[0].endSec > filled[0].startSec)
    }

    @Test
    fun fillEndsOnNothingIsNothing() {
        assertTrue(WordTiming.fillEnds(emptyList(), 5f).isEmpty())
    }
}
