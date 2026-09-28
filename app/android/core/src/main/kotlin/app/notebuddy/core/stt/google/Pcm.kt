package app.notebuddy.core.stt.google

import android.content.Context
import app.notebuddy.core.audio.WindowedWavReader
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Audio input for the two Google engines, which take a file descriptor instead of a sample array.
 *
 * Both want the same thing the microphone path gives them: 16 kHz mono 16-bit PCM. A note WAV is already that
 * shape, so the common case hands the recognizer the original file and costs nothing; anything else (32-bit float,
 * stereo, a different rate) is converted once into the cache directory.
 *
 * [energySpans] is the fallback clock for engines that return text without word times: one RMS value per 10 ms,
 * thresholded relative to the file's own peak so quiet recordings still split, then short gaps closed and short
 * runs dropped. The result is where speech is, which [WordTiming] uses to place words.
 */
object Pcm {
    private const val BLOCK = 16_000
    private const val HOP = 160

    /** Peak-relative speech threshold; the floor keeps an all-quiet file from reporting no speech at all. */
    private const val MIN_RMS = 0.008f
    private const val PEAK_FRAC = 0.15f

    /** Gaps shorter than this are inside a word; runs shorter than this are clicks. */
    private const val GAP_SEC = 0.35f
    private const val MIN_RUN_SEC = 0.15f

    /** True when the recognizers can read the file as it is. */
    fun isRecognizerReady(reader: WindowedWavReader): Boolean =
        reader.format == 1 && reader.bits == 16 && reader.channels == 1 && reader.sampleRate == 16_000

    /**
     * The file to hand the recognizer: [file] itself when it is already 16 kHz mono 16-bit, else a converted copy.
     * The reader is rewound before and after, so the caller's cursor is untouched.
     */
    fun sourceFile(context: Context, file: File, reader: WindowedWavReader): File {
        if (isRecognizerReady(reader)) return file
        val out = File(context.cacheDir, "stt-src-${file.nameWithoutExtension}.wav")
        val frames = reader.numFrames
        val dataBytes = frames * 2
        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(0)
            raf.write(wavHeader(dataBytes, 16_000))
            val buf = FloatArray(BLOCK)
            val bytes = ByteArray(BLOCK * 2)
            reader.reset()
            var written = 0L
            while (true) {
                val n = reader.read(buf)
                if (n <= 0) break
                for (i in 0 until n) {
                    val v = (buf[i].coerceIn(-1f, 1f) * 32767f).toInt()
                    bytes[i * 2] = (v and 0xff).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
                }
                raf.write(bytes, 0, n * 2)
                written += n * 2L
            }
            if (written != dataBytes) raf.setLength(44 + written)
        }
        reader.reset()
        return out
    }

    /**
     * Headerless 16 kHz mono 16-bit PCM, the only shape the ML Kit recognizer accepts: it reads its source at
     * its own pace and treats a WAV header as audio, so the file has to be stripped first. One sequential pass,
     * never more than [BLOCK] samples in memory. Returns the number of bytes written.
     */
    fun rawPcm(reader: WindowedWavReader, out: File): Long {
        val buf = FloatArray(BLOCK)
        val bytes = ByteArray(BLOCK * 2)
        var written = 0L
        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(0)
            reader.reset()
            while (true) {
                val n = reader.read(buf)
                if (n <= 0) break
                for (i in 0 until n) {
                    val v = (buf[i].coerceIn(-1f, 1f) * 32767f).toInt()
                    bytes[i * 2] = (v and 0xff).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
                }
                raf.write(bytes, 0, n * 2)
                written += n * 2L
            }
        }
        reader.reset()
        return written
    }

    /**
     * Speech spans in seconds, `[start, end]` pairs in order. One sequential pass over the file, one second at a
     * time, so this never holds more than [BLOCK] samples.
     */
    fun energySpans(reader: WindowedWavReader): List<FloatArray> {
        val hops = ArrayList<Float>(1024)
        val buf = FloatArray(BLOCK)
        reader.reset()
        var carry = 0
        var acc = 0.0
        var count = 0
        while (true) {
            val n = reader.read(buf)
            if (n <= 0) break
            for (i in 0 until n) {
                acc += buf[i].toDouble() * buf[i]
                count++
                if (count == HOP) {
                    hops += sqrt(acc / HOP).toFloat()
                    acc = 0.0
                    count = 0
                }
            }
            carry += n
        }
        reader.reset()
        if (carry == 0 || hops.isEmpty()) return emptyList()

        var peak = 0f
        for (h in hops) if (h > peak) peak = h
        val threshold = max(PEAK_FRAC * peak, MIN_RMS)

        val hopSec = HOP.toFloat() / reader.sampleRate
        val raw = ArrayList<FloatArray>(16)
        var start = -1
        for (i in hops.indices) {
            if (hops[i] >= threshold) {
                if (start < 0) start = i
            } else if (start >= 0) {
                raw += floatArrayOf(start * hopSec, i * hopSec)
                start = -1
            }
        }
        if (start >= 0) raw += floatArrayOf(start * hopSec, hops.size * hopSec)

        // Close the gaps first, then drop the runs too short to be a word: a click next to speech is swallowed
        // by the gap rule rather than left as its own span.
        val joined = ArrayList<FloatArray>(raw.size)
        for (s in raw) {
            val last = joined.lastOrNull()
            if (last != null && s[0] - last[1] < GAP_SEC) {
                last[1] = s[1]
            } else {
                joined += floatArrayOf(s[0], s[1])
            }
        }
        return joined.filter { it[1] - it[0] >= MIN_RUN_SEC }
    }

    private fun wavHeader(dataBytes: Long, sampleRate: Int): ByteArray {
        val out = ByteArray(44)
        fun ascii(at: Int, s: String) {
            for (i in s.indices) out[at + i] = s[i].code.toByte()
        }

        fun int(at: Int, v: Int) {
            for (i in 0 until 4) out[at + i] = ((v shr (8 * i)) and 0xff).toByte()
        }

        fun short(at: Int, v: Int) {
            for (i in 0 until 2) out[at + i] = ((v shr (8 * i)) and 0xff).toByte()
        }
        ascii(0, "RIFF")
        int(4, (36 + dataBytes).toInt())
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        int(16, 16)
        short(20, 1)
        short(22, 1)
        int(24, sampleRate)
        int(28, sampleRate * 2)
        short(32, 2)
        short(34, 16)
        ascii(36, "data")
        int(40, dataBytes.toInt())
        return out
    }
}
