/*
 * Streaming WAV writer for in-app recording.
 *
 * The file must survive a kill: the RIFF header is rewritten every couple of seconds and again on close, so
 * whatever is on disk is always a playable 16 kHz mono s16 WAV (the firmware uses the same trick). Nothing is
 * buffered in memory, so a three-hour recording costs no heap.
 */
package app.notebuddy.core.record

import java.io.File
import java.io.RandomAccessFile

/** Appends 16-bit mono PCM to [file], keeping the RIFF header current. Not thread-safe; one writer per file. */
internal class WavWriter(private val file: File, private val sampleRate: Int = 16_000) : AutoCloseable {

    private val raf = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private var lastHeader = -1L

    /** Frames written so far (one frame = one mono sample). */
    val frames: Long get() = dataBytes / 2

    init {
        raf.setLength(0)
        writeHeader(0L)
    }

    /** Appends [len] bytes of little-endian s16 PCM from [buf]. */
    fun append(buf: ByteArray, len: Int) {
        raf.seek(HEADER + dataBytes)
        raf.write(buf, 0, len)
        dataBytes += len
        // Refresh every ~2 s so a process kill leaves a playable file.
        if (dataBytes - lastHeader >= sampleRate.toLong() * 2 * 2) writeHeader(dataBytes)
    }

    /** Rewrites the header for the bytes written so far, without closing. Used on pause and on stop. */
    fun flush() {
        writeHeader(dataBytes)
    }

    override fun close() {
        runCatching { writeHeader(dataBytes) }
        runCatching { raf.close() }
    }

    private fun writeHeader(data: Long) {
        lastHeader = data
        raf.seek(0)
        raf.write("RIFF".toByteArray())
        raf.writeIntLe(36L + data)
        raf.write("WAVE".toByteArray())
        raf.write("fmt ".toByteArray())
        raf.writeIntLe(16L)
        raf.writeShortLe(1)
        raf.writeShortLe(1)
        raf.writeIntLe(sampleRate.toLong())
        raf.writeIntLe(sampleRate * 2L)
        raf.writeShortLe(2)
        raf.writeShortLe(16)
        raf.write("data".toByteArray())
        raf.writeIntLe(data)
        raf.seek(HEADER + data)
    }

    private fun RandomAccessFile.writeIntLe(v: Long) {
        write(v.toInt() and 0xFF)
        write((v shr 8).toInt() and 0xFF)
        write((v shr 16).toInt() and 0xFF)
        write((v shr 24).toInt() and 0xFF)
    }

    private fun RandomAccessFile.writeShortLe(v: Int) {
        write(v and 0xFF)
        write((v shr 8) and 0xFF)
    }

    companion object {
        /** 44-byte canonical WAV header. */
        const val HEADER = 44
    }
}
