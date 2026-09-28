package app.notebuddy.demo

import app.notebuddy.domain.Transcript
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * Writes a 16 kHz, 16-bit mono WAV (the device's format) with a voiced tone burst per syllable,
 * pitched per speaker and placed exactly on the transcript's word timings. Tones only, no speech.
 */
internal object DemoAudio {
    private const val RATE = 16_000
    private val basePitch = floatArrayOf(118f, 205f, 158f, 178f)

    fun write(file: File, transcript: Transcript, durationMs: Long) {
        val n = (durationMs * RATE / 1000).toInt()
        val pcm = FloatArray(n)
        var seed = transcript.text.hashCode()
        fun rnd(): Float {
            seed = seed * 1103515245 + 12345
            return ((seed ushr 8) and 0xFFFF) / 65535f
        }
        for (w in transcript.words) {
            val f0Base = basePitch[Math.floorMod(w.speakerId ?: 0, basePitch.size)]
            val syllables = Regex("[aeiouyAEIOUY]+").findAll(w.text).count().coerceIn(1, 4)
            val start = (w.startMs * RATE / 1000).toInt()
            val end = (w.endMs * RATE / 1000).toInt().coerceAtMost(n)
            val len = (end - start).coerceAtLeast(1)
            // Wide word-to-word dynamics (short function words quiet, stressed words loud) so the
            // waveform has visible shape at note scale.
            val amp = (0.12f + 0.78f * rnd() * rnd().coerceAtLeast(0.35f)) * (if (w.text.length <= 3) 0.55f else 1f)
            val glide = 0.92f + 0.16f * rnd()
            var phase = 0.0
            for (i in 0 until len) {
                val x = i.toFloat() / len
                val syl = (x * syllables) % 1f
                val env = sin(PI * syl).toFloat() * minOf(1f, x * 12f, (1f - x) * 12f)
                val f0 = f0Base * (1f + 0.05f * sin(2 * PI * 3.1 * i / RATE).toFloat()) * (glide + (1f - glide) * (1f - x))
                phase += 2 * PI * f0 / RATE
                val v = 0.62 * sin(phase) + 0.24 * sin(2 * phase) + 0.10 * sin(3 * phase) + 0.04 * sin(5 * phase)
                pcm[start + i] += (v * amp * env).toFloat()
            }
        }
        for (i in 0 until n) pcm[i] += (rnd() - 0.5f) * 0.006f

        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        BufferedOutputStream(FileOutputStream(tmp)).use { out ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray())
            header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            header.put("data".toByteArray()).putInt(n * 2)
            out.write(header.array())
            val buf = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (v in pcm) buf.putShort((v.coerceIn(-1f, 1f) * 32000).toInt().toShort())
            out.write(buf.array())
        }
        tmp.renameTo(file)
    }
}
