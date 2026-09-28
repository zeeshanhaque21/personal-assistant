package app.notebuddy.core.stt.google

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * A microphone-shaped source for the ML Kit recognizer, fed from a file.
 *
 * `AudioSource.fromPfd` is not a file reader: the engine drains the descriptor as fast as it can and raises
 * `ERROR_TYPE_AUDIO_BUFFER_OVERFLOW` within a second or two when it is handed a whole recording, however short.
 * What it wants is the microphone pattern — bytes arriving at the pace they were spoken. So the raw PCM is
 * written into a pipe by a feeder thread that sleeps between blocks, giving the engine a real-time stream.
 *
 * Real time is the floor, not the goal: the recognizer consumes faster than playback, so as soon as a block is
 * taken the next is due. A 5-minute file therefore takes far less than 5 minutes while no queue ever builds up.
 * The reader end is handed to the engine; [close] waits for the feeder and releases both ends.
 */
class PacedPcmSource(pcm: File, sampleRate: Int = 16_000) : AutoCloseable {

    private val pipe = ParcelFileDescriptor.createPipe()
    private val stop = AtomicBoolean(false)
    private val feeder = thread(name = "paced-pcm", isDaemon = true) { feed(pcm, sampleRate) }

    /** The descriptor the recognizer reads. */
    val source: ParcelFileDescriptor get() = pipe[0]

    private fun feed(pcm: File, sampleRate: Int) {
        val block = max(BLOCK_SEC * sampleRate * 2, 2)
        val buf = ByteArray(block)
        var due = SystemClock.elapsedRealtime()
        try {
            FileInputStream(pcm).use { input ->
                val out = FileOutputStream(pipe[1].fileDescriptor)
                while (!stop.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.flush()
                    due += n * 1000L / (sampleRate * 2L)
                    val wait = due - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                }
            }
        } catch (_: Throwable) {
            // The engine closes its end when it finishes or fails; the next write then throws and the feed ends.
        } finally {
            runCatching { pipe[1].close() }
        }
    }

    override fun close() {
        stop.set(true)
        feeder.interrupt()
        runCatching { feeder.join(FEEDER_JOIN_MS) }
        runCatching { pipe[1].close() }
        runCatching { pipe[0].close() }
    }

    private companion object {
        /** One write per this many seconds of audio, so the engine sees a steady stream. */
        const val BLOCK_SEC = 1
        const val FEEDER_JOIN_MS = 3_000L
    }
}
