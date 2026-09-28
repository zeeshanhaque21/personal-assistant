package app.notebuddy.core.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reader's header handling, pinned without a device or a model.
 *
 * The measured failure this locks down: the recorder refreshes the RIFF/data sizes only every 60 s, so a recording
 * interrupted by a process kill (or the AP 48-58 °C `EXCESSIVE_CPU_KILL`) is left on disk with a data size that is
 * stale, and a streamed WAV declares 0xFFFFFFFF. Trusting either number would transcribe a whole note as nothing or
 * overrun the file. The reader must therefore trust the file length, and this is the only place that rule is
 * exercised.
 */
class WindowedWavReaderTest {

    private val dir: File = Files.createTempDirectory("windowedreader").toFile()

    private fun wav(
        frames: Int,
        declaredDataBytes: Long = -1,
        format: Int = 1,
        channels: Int = 1,
        bits: Int = 16,
        sampleRate: Int = 16_000,
        extraBeforeData: ByteArray = ByteArray(0),
        sample: (Int) -> Float = { (it % 64) / 64f },
    ): File {
        val bytesPerSample = bits / 8
        val frameBytes = bytesPerSample * channels
        val data = ByteBuffer.allocate(frames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = sample(i)
            for (c in 0 until channels) {
                if (format == 3) data.putFloat(v) else data.putShort((v * 32767f).toInt().toShort())
            }
        }
        val declared = if (declaredDataBytes >= 0) declaredDataBytes else data.capacity().toLong()
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray(Charsets.US_ASCII))
        head.putInt(36 + data.capacity() + extraBeforeData.size)
        head.put("WAVE".toByteArray(Charsets.US_ASCII))
        head.put("fmt ".toByteArray(Charsets.US_ASCII))
        head.putInt(16)
        head.putShort(format.toShort())
        head.putShort(channels.toShort())
        head.putInt(sampleRate)
        head.putInt(sampleRate * frameBytes)
        head.putShort(frameBytes.toShort())
        head.putShort(bits.toShort())
        head.put("data".toByteArray(Charsets.US_ASCII))
        head.putInt(declared.toInt())
        val file = File(dir, "t${System.nanoTime()}.wav")
        file.writeBytes(head.array() + extraBeforeData + data.array())
        file.deleteOnExit()
        return file
    }

    /** The int16 the writer stored for frame [i] of the default generator, as the reader would convert it back. */
    private fun q(i: Int) = ((i % 64) / 64f * 32767f).toInt().toShort() / 32768f

    @Test
    fun staleDataSizeStillReadsToTheRealEndOfFile() {
        // What a killed recording looks like: the header still claims zero bytes, the audio is all there.
        val file = wav(frames = 16_000, declaredDataBytes = 0)
        WindowedWavReader.open(file).use { r ->
            assertEquals(16_000L, r.numFrames)
            assertEquals(1.0, r.durationSec, 1e-9)
            val out = FloatArray(16_000)
            assertEquals(16_000, r.read(out))
            // int16 scales by 1/32768, the same convention as the whole-file reader; the writer quantized the
            // generator's value to the nearest int16, so the expectation is that same quantized value.
            assertEquals(q(1), out[1], 1e-6f)
            assertEquals(q(15_999), out[15_999], 1e-6f)
        }
    }

    @Test
    fun streamedDataSizeOfAllOnesStillReadsToTheRealEndOfFile() {
        val file = wav(frames = 5_000, declaredDataBytes = 0xFFFFFFFFL)
        WindowedWavReader.open(file).use { r ->
            assertEquals(5_000L, r.numFrames)
        }
    }

    @Test
    fun aDataSizeLongerThanTheFileIsClampedToTheBytesThatExist() {
        // The other half of the same bug: a stale header can also over-claim, which must not overrun the file.
        val file = wav(frames = 5_000, declaredDataBytes = 5_000_000)
        WindowedWavReader.open(file).use { r ->
            assertEquals(5_000L, r.numFrames)
            assertEquals(0, r.readRange(5_000, 100, FloatArray(100)))
        }
    }

    @Test
    fun aDataChunkPastTheScannedHeaderIsStillFound() {
        // A long-recording WAV can carry a big metadata chunk first; `data` then lies past the 64 KiB header scan.
        val file = wav(frames = 1_000, extraBeforeData = ByteArray(70_000) { 0x7f })
        WindowedWavReader.open(file).use { r ->
            assertEquals(1_000L, r.numFrames)
            assertEquals(16_000, r.sampleRate)
        }
    }

    @Test
    fun randomAccessReadsDoNotMoveTheSequentialCursor() {
        val file = wav(frames = 4_000)
        WindowedWavReader.open(file).use { r ->
            val peek = FloatArray(100)
            assertEquals(100, r.readRange(2_000, 100, peek))
            assertEquals(0L, r.cursor)
            assertEquals(100, r.read(FloatArray(100)))
            assertEquals(100L, r.cursor)
            r.seek(0)
            assertEquals(0L, r.cursor)
        }
    }

    @Test
    fun multichannelIsTheMeanOfTheChannelsAndFloatFormatIsTakenAsIs() {
        val stereo = wav(frames = 10, channels = 2, sample = { 0.5f })
        WindowedWavReader.open(stereo).use { r ->
            assertEquals(2, r.channels)
            assertEquals(10L, r.numFrames)
            val out = FloatArray(10)
            assertEquals(10, r.read(out))
            assertEquals(0.5f, out[0], 1e-3f)
        }
        val f32 = wav(frames = 10, format = 3, bits = 32, sample = { 0.25f })
        WindowedWavReader.open(f32).use { r ->
            val out = FloatArray(10)
            assertEquals(10, r.read(out))
            assertEquals(0.25f, out[9], 1e-9f)
        }
    }

    @Test
    fun aFileThatIsNotWaveIsRejected() {
        val file = File(dir, "junk.wav")
        file.writeBytes(ByteArray(100))
        file.deleteOnExit()
        val failed = runCatching { WindowedWavReader.open(file) }.isFailure
        assertTrue("junk must not open as audio", failed)
    }
}
