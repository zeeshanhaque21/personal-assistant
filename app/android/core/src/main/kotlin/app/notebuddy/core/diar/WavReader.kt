/*
 * Ported from the LiteRT community Nemotron-3-Diarization Android sample:
 *   https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT
 *   (android/app/src/main/java/com/nemotron3diar/WavReader.kt)
 * Licence: OpenMDW-1.1 (see models/nemotron3-diar/LICENSE and the HF repo NOTICE).
 * Local benchmark copy: bench/nemotron3-diar/src/android/app/src/main/java/com/nemotron3diar/WavReader.kt
 * Changes: package move; added [readBytes] for an already-loaded buffer.
 */
package app.notebuddy.core.diar

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal RIFF/WAVE reader: 16-bit PCM or 32-bit float, mono (or the channel mean), any chunk layout. */
object WavReader {

  class Wav(val samples: FloatArray, val sampleRate: Int)

  /** int16 samples scale by 1/32768, as soundfile / libsndfile read them. */
  fun read(file: File): Wav = readBytes(file.readBytes(), file.name)

  fun readBytes(bytes: ByteArray, name: String = "wav"): Wav {
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(bb.remaining() >= 12 && tag(bb, 0) == "RIFF" && tag(bb, 8) == "WAVE") { "$name: not a WAVE file" }
    var pos = 12
    var format = -1
    var channels = 0
    var rate = 0
    var bits = 0
    var dataPos = -1
    var dataLen = 0
    while (pos + 8 <= bb.limit()) {
      val id = tag(bb, pos)
      val len = bb.getInt(pos + 4)
      val body = pos + 8
      when (id) {
        "fmt " -> {
          format = bb.getShort(body).toInt() and 0xffff
          channels = bb.getShort(body + 2).toInt()
          rate = bb.getInt(body + 4)
          bits = bb.getShort(body + 14).toInt()
          if (format == 0xfffe && len >= 26) format = bb.getShort(body + 24).toInt() and 0xffff
        }
        "data" -> {
          dataPos = body
          dataLen = minOf(len, bb.limit() - body)
        }
      }
      pos = body + len + (len and 1)
    }
    require(dataPos >= 0 && channels > 0) { "$name: no fmt / data chunk" }
    val frameBytes = channels * bits / 8
    val n = dataLen / frameBytes
    val out = FloatArray(n)
    for (i in 0 until n) {
      var acc = 0f
      for (c in 0 until channels) {
        val at = dataPos + i * frameBytes + c * bits / 8
        acc +=
          when {
            format == 1 && bits == 16 -> bb.getShort(at) / 32768f
            format == 3 && bits == 32 -> bb.getFloat(at)
            else -> error("$name: unsupported WAVE format $format / $bits bit")
          }
      }
      out[i] = if (channels == 1) acc else acc / channels
    }
    return Wav(out, rate)
  }

  private fun tag(bb: ByteBuffer, at: Int) = String(ByteArray(4) { bb.get(at + it) }, Charsets.US_ASCII)
}
