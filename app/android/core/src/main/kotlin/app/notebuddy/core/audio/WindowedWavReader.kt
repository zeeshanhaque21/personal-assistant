/*
 * Random-access window reader for the streaming path.
 *
 * [WavReader] loads the whole file into a ByteArray and then into a FloatArray (230 MB for 60 min, 690 MB for
 * 3 h), which is the other half of what makes the offline path unfit for long recordings. This reader keeps only a
 * caller-sized window and trusts the file length over the RIFF header, so a WAV whose data size is stale (or the
 * 0xFFFFFFFF of a streamed WAV) still reads to its real end.
 *
 * Same conversion as [WavReader]: 16-bit PCM scales by 1/32768, 32-bit float is taken as-is, multi-channel is the
 * mean of the channels.
 */
package app.notebuddy.core.audio

import java.io.File
import java.io.RandomAccessFile

/** 16 kHz mono WAV as a cursor over its data chunk, without ever holding the whole file. */
class WindowedWavReader private constructor(
  private val raf: RandomAccessFile,
  private val dataOffset: Long,
  private val dataBytes: Long,
  val format: Int,
  val channels: Int,
  val bits: Int,
  val sampleRate: Int,
  /** The file this reads. The Google engines need it by name: they hand the recognizer a file descriptor. */
  val file: File,
) : AutoCloseable {

  private val frameBytes = channels * bits / 8
  private val next = LongArray(1)
  private var buf = ByteArray(0)

  /** Frames in the data chunk (one frame = one output sample after the channel mean). */
  val numFrames: Long = dataBytes / frameBytes

  val durationSec: Double get() = numFrames.toDouble() / sampleRate

  /** Cursor of the sequential [read] path, in frames. */
  val cursor: Long get() = next[0]

  /** Rewinds to the first frame, so one reader can drive several passes over the same file. */
  fun reset() {
    next[0] = 0
  }

  /** Moves the sequential cursor to [frame]. */
  fun seek(frame: Long) {
    next[0] = frame.coerceIn(0, numFrames)
  }

  /** Reads the next frames, converted to float PCM. Returns the number of samples written, 0 at the end. */
  fun read(out: FloatArray, count: Int = out.size): Int {
    val n = readRange(next[0], count, out)
    next[0] += n
    return n
  }

  /**
   * Reads [count] frames starting at absolute [startFrame] into [out], without moving the sequential cursor.
   * This is what the streaming transcriber needs: a decode window at an arbitrary offset, plus the look-back the
   * empty-window retry re-decodes, without re-reading everything before it.
   */
  fun readRange(startFrame: Long, count: Int, out: FloatArray): Int {
    val from = startFrame.coerceAtLeast(0)
    val frames = minOf(count.toLong(), numFrames - from).toInt()
    if (frames <= 0) return 0
    val need = frames * frameBytes
    if (buf.size < need) buf = ByteArray(need)
    raf.seek(dataOffset + from * frameBytes)
    raf.readFully(buf, 0, need)
    val bb = java.nio.ByteBuffer.wrap(buf, 0, need).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until frames) {
      var acc = 0f
      for (c in 0 until channels) {
        val at = i * frameBytes + c * bits / 8
        acc +=
          when {
            format == 1 && bits == 16 -> bb.getShort(at) / 32768f
            format == 3 && bits == 32 -> bb.getFloat(at)
            else -> error("unsupported WAVE format $format / $bits bit")
          }
      }
      out[i] = if (channels == 1) acc else acc / channels
    }
    return frames
  }

  override fun close() = raf.close()

  companion object {
    /** Default window: one second of audio, the same slice [app.notebuddy.core.diar.DiarStreamSession.FEED_CHUNK] appends. */
    const val WINDOW = 16_000

    /** Bytes of header scanned up front; the chunk walk continues with seeks if `data` lies past it. */
    private const val HEAD = 64 * 1024

    fun open(file: File): WindowedWavReader {
      val raf = RandomAccessFile(file, "r")
      try {
        val length = raf.length()
        require(length >= 12) { "${file.name}: too short for a WAVE file" }
        val head = ByteArray(minOf(length, HEAD.toLong()).toInt())
        raf.seek(0)
        raf.readFully(head)
        require(tag(head, 0) == "RIFF" && tag(head, 8) == "WAVE") { "${file.name}: not a WAVE file" }
        var pos = 12
        var format = -1
        var channels = 0
        var rate = 0
        var bits = 0
        var dataOffset = -1L
        var declared = -1L
        while (pos + 8 <= head.size) {
          val id = tag(head, pos)
          val len = leInt(head, pos + 4).toLong() and 0xffffffffL
          val body = pos + 8
          when (id) {
            "fmt " -> {
              format = leShort(head, body)
              channels = leShort(head, body + 2)
              rate = leInt(head, body + 4)
              bits = leShort(head, body + 14)
              if (format == 0xfffe && len >= 26) format = leShort(head, body + 24)
            }
            "data" -> {
              dataOffset = body.toLong()
              declared = len
            }
          }
          if (id == "data") break
          val step = len + (len and 1L)
          if (step <= 0) break
          pos = (body.toLong() + step).toInt()
          if (pos + 8 > head.size) {
            // The data chunk starts past the scanned header: seek to it instead of reading more.
            require(pos <= length - 8) { "${file.name}: truncated WAVE header" }
            raf.seek(pos.toLong())
            val pair = ByteArray(8)
            raf.readFully(pair)
            val id2 = tag(pair, 0)
            val len2 = leInt(pair, 4).toLong() and 0xffffffffL
            require(id2 == "data") { "${file.name}: no data chunk" }
            dataOffset = pos + 8L
            declared = len2
            break
          }
        }
        require(dataOffset >= 0 && channels > 0 && rate > 0) { "${file.name}: no fmt / data chunk" }
        require(
          (format == 1 && bits == 16) || (format == 3 && bits == 32),
        ) { "${file.name}: unsupported WAVE format $format / $bits bit" }
        // Trust the file size: a stale data size must not truncate or overrun the read. The recorder flushes the
        // header every 60 s, so a recording killed before its first flush declares 0 bytes while holding real
        // audio; a streamed WAV declares 0xFFFFFFFF. Only a plausible in-file size is believed.
        val available = length - dataOffset
        val dataBytes = if (declared > 0 && declared <= available) declared else available
        return WindowedWavReader(raf, dataOffset, dataBytes, format, channels, bits, rate, file)
      } catch (t: Throwable) {
        raf.close()
        throw t
      }
    }

    private fun tag(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)

    private fun leShort(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun leInt(b: ByteArray, at: Int) =
      (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) or
        ((b[at + 2].toInt() and 0xff) shl 16) or ((b[at + 3].toInt() and 0xff) shl 24)
  }
}
