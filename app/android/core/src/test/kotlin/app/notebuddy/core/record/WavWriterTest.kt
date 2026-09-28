package app.notebuddy.core.record

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recorder writes WAV straight to disk while capturing, so a process kill must leave a playable file. These
 * tests pin the two properties that make that true: the header is refreshed as data lands, and the frame count in
 * the header always matches the bytes after it.
 */
class WavWriterTest {

    private val dir: File = Files.createTempDirectory("wavwriter").toFile()
    private val file = File(dir, "audio.wav")

    /** Minimal reader for the canonical 44-byte header this writer emits. */
    private class Wav(val bytes: ByteArray) {
        val riff = String(bytes, 0, 4)
        val wave = String(bytes, 8, 4)
        val channels = le16(22)
        val sampleRate = le32(24)
        val bitsPerSample = le16(34)
        val dataBytes = le32(40)

        fun le16(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
        fun le32(at: Int) = le16(at) or (le16(at + 2) shl 16)
    }

    private fun read() = Wav(file.readBytes())

    @Test
    fun anEmptyFileIsAlreadyAValidWavHeader() {
        WavWriter(file).close()
        val w = read()
        assertEquals("RIFF", w.riff)
        assertEquals("WAVE", w.wave)
        assertEquals(1, w.channels)
        assertEquals(16_000, w.sampleRate)
        assertEquals(16, w.bitsPerSample)
        assertEquals(0, w.dataBytes)
        assertEquals(WavWriter.HEADER, file.length().toInt())
    }

    @Test
    fun flushMakesTheOnDiskHeaderMatchTheBytesWritten() {
        val w = WavWriter(file)
        w.append(ByteArray(200) { 1 }, 200)
        w.flush() // pause / periodic boundary: read the file as it stands mid-recording.
        assertEquals(200, read().dataBytes)
        w.append(ByteArray(600) { 1 }, 600)
        w.flush()
        assertEquals(800, read().dataBytes)
        assertEquals(WavWriter.HEADER + 800, file.length().toInt())
        w.close()
    }

    @Test
    fun headerIsRefreshedOnItsOwnAtEachTwoSecondBoundary() {
        // One refresh window is 2 s of 16 kHz mono s16 = 64_000 bytes. Six 0.5 s chunks (96_000 bytes) must leave
        // the header already advanced to the first window boundary with no explicit flush.
        val w = WavWriter(file)
        val chunk = ByteArray(16_000) // 0.5 s of mono s16
        repeat(6) { w.append(chunk, chunk.size) } // 96_000 bytes = 1.5 windows
        assertEquals(64_000, read().dataBytes)
        w.close()
        assertEquals(96_000, read().dataBytes)
    }

    @Test
    fun frameCountIsHalfTheDataBytes() {
        val w = WavWriter(file)
        w.append(ByteArray(320) { 1 }, 320)
        assertEquals(160L, w.frames)
        w.close()
        assertEquals(320, read().dataBytes)
    }

    @Test
    fun audioAfterTheHeaderIsUntouched() {
        val w = WavWriter(file)
        val pcm = ByteArray(64) { it.toByte() }
        w.append(pcm, pcm.size)
        w.close()
        val onDisk = file.readBytes()
        assertTrue(onDisk.size == WavWriter.HEADER + 64)
        for (i in pcm.indices) assertEquals(pcm[i], onDisk[WavWriter.HEADER + i])
    }
}
