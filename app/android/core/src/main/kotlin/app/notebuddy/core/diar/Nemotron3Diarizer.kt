/*
 * Ported from the LiteRT community Nemotron-3-Diarization Android sample:
 *   https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT
 *   (android/app/src/main/java/com/nemotron3diar/Nemotron3Diarizer.kt)
 * Licence: OpenMDW-1.1 (see models/nemotron3-diar/LICENSE and the HF repo NOTICE).
 * Local benchmark copy: bench/nemotron3-diar/src/android/app/src/main/java/com/nemotron3diar/Nemotron3Diarizer.kt
 * Changes: package move; offline file mode is the only path used here.
 */
package app.notebuddy.core.diar

import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Chunking of one graph-B build, in encoder frames (1 encoder frame = 8 mel frames = 80 ms).
 * [maxRows] is graph B's fixed T; [padBias] marks rows past the step's length, [maskedBias] a real masked row.
 */
data class StreamConfig(
  val name: String,
  val chunkFrames: Int,
  val rightContext: Int,
  val fifoLength: Int,
  val updatePeriod: Int,
  val maxRows: Int,
  val padBias: Float,
  val maskedBias: Float,
) {
  val melFramesPerChunk = (chunkFrames + rightContext) * SUBSAMPLING
  val melFramesPerStep = chunkFrames * SUBSAMPLING

  companion object {
    const val SUBSAMPLING = 8

    val LOW_LATENCY = StreamConfig("low_latency", 9, 4, 264, 222, 541, -3.0e4f, -3.0e4f)

    /** Offline pass of the whole file: chunk_length 340 / right_context 40 / fifo 40 / period 300. */
    val OFFLINE = StreamConfig("offline", 340, 40, 40, 300, 684, -32768f, -16384f)
  }
}

/** One graph-B step and the logits it emits. */
class Step(
  val index: Int,
  /** First mel frame (10 ms) of the chunk and of [logits]. */
  val firstFrame: Int,
  val melFrames: Int,
  val lookahead: Int,
  val length: Int,
  val pre: IntArray,
  val post: IntArray,
  /** Logits of the frames this step emits, [numFrames x 8]. */
  val logits: FloatArray,
  val numFrames: Int,
  val melMs: Double,
  val frontendMs: Double,
  val encoderMs: Double,
  val cacheMs: Double,
  val totalMs: Double,
)

/**
 * Offline host of Nemotron-3-Diarization: 16 kHz audio in, per-frame speaker logits out.
 * Only the offline file path is used by the app (`runFile`).
 */
class Nemotron3Diarizer(
  internal val engine: Engine,
  internal val mel: MelFrontend,
  silence: FloatArray,
  val config: StreamConfig = StreamConfig.OFFLINE,
) {
  val cache = SpeakerCache(config.fifoLength, config.updatePeriod, silence)
  private val t = config.maxRows
  private val ropeCos: FloatArray
  private val ropeSin: FloatArray
  private val packed = FloatArray(t * HIDDEN)
  private val bias = FloatArray(t)
  private val melBuf = FloatArray(FRONTEND_FRAMES * MelFrontend.N_MELS)
  private var nextChunk = 0
  private var finished = false

  val numSteps: Int
    get() = nextChunk

  init {
    val tables = ropeTables(t)
    ropeCos = tables.first
    ropeSin = tables.second
  }

  internal fun encode(
    k: Int,
    g0: Int,
    frames: Int,
    lookahead: Int,
    embeds: FloatArray,
    from: Int,
    count: Int,
    numChunk: Int,
    firstId: Int,
    embedValid: BooleanArray?,
    t0: Long,
    t1: Long,
    t2: Long,
  ): Step {
    val pre = state()
    packed.fill(0f)
    val cached = cache.rows(packed)
    val length = cached + count
    check(length <= t) { "step $k: $length rows > T=$t" }
    embeds.copyInto(packed, cached * HIDDEN, from * HIDDEN, (from + count) * HIDDEN)
    var rowValid: BooleanArray? = null
    for (r in 0 until t) bias[r] = if (r < length) 0f else config.padBias
    if (embedValid != null) {
      rowValid = BooleanArray(length) { r -> r < cached || embedValid[from + r - cached] }
      for (r in 0 until length) if (!rowValid[r]) bias[r] = config.maskedBias
    }
    val t3 = System.nanoTime()
    val logits = engine.encoder(packed, bias, ropeCos, ropeSin)
    val t4 = System.nanoTime()
    cache.update(k, packed, length, logits, numChunk, firstId, rowValid)
    val numOut = minOf(numChunk * SUBSAMPLING, frames)
    val out = logits.copyOfRange(cached * SUBSAMPLING * NUM_SPEAKERS, (cached * SUBSAMPLING + numOut) * NUM_SPEAKERS)
    val t5 = System.nanoTime()
    return Step(
      index = k,
      firstFrame = g0,
      melFrames = frames,
      lookahead = lookahead,
      length = length,
      pre = pre,
      post = state(),
      logits = out,
      numFrames = numOut,
      melMs = (t1 - t0) / 1e6,
      frontendMs = (t2 - t1) / 1e6,
      encoderMs = (t4 - t3) / 1e6,
      cacheMs = ((t3 - t2) + (t5 - t4)) / 1e6,
      totalMs = (t5 - t0) / 1e6,
    )
  }

  private fun state() = intArrayOf(cache.numCacheFrames, cache.numFifoFrames, if (cache.isCompressed) 1 else 0)

  /** The offline pass over a whole file (StreamConfig.OFFLINE). Returns one [Step] per chunk. */
  fun runFile(samples: FloatArray): List<Step> {
    check(nextChunk == 0 && !finished) { "runFile needs a fresh diarizer" }
    finished = true
    mel.append(samples)
    mel.close()
    val valid = samples.size / MelFrontend.HOP
    val frames = valid + 1
    val numEmbeds = (frames + SUBSAMPLING - 1) / SUBSAMPLING
    val blockEmbeds = FRONTEND_FRAMES / SUBSAMPLING
    val embeds = FloatArray(numEmbeds * HIDDEN)
    val embedValid = BooleanArray(numEmbeds) { it * SUBSAMPLING < valid }
    var melMs = 0.0
    var frontendMs = 0.0
    var b = 0
    while (b * blockEmbeds < numEmbeds) {
      val f0 = b * FRONTEND_FRAMES
      val nf = minOf(FRONTEND_FRAMES, frames - f0)
      val ta = System.nanoTime()
      melBuf.fill(0f)
      val computed = minOf(nf, valid - f0)
      if (computed > 0) mel.frames(f0, computed, melBuf)
      val tb = System.nanoTime()
      val emb = engine.frontend(melBuf)
      val tc = System.nanoTime()
      val e0 = b * blockEmbeds
      val ne = minOf(blockEmbeds, numEmbeds - e0)
      emb.copyInto(embeds, e0 * HIDDEN, 0, ne * HIDDEN)
      melMs += (tb - ta) / 1e6
      frontendMs += (tc - tb) / 1e6
      b++
    }
    val steps = mutableListOf<Step>()
    var start = 0
    var k = 0
    while (start < numEmbeds) {
      val end = minOf(start + config.chunkFrames, numEmbeds)
      val hi = minOf(end + config.rightContext, numEmbeds)
      val t0 = System.nanoTime()
      val step =
        encode(k, start * SUBSAMPLING, minOf(frames - start * SUBSAMPLING, (hi - start) * SUBSAMPLING), hi - end,
          embeds, start, hi - start, end - start, start, embedValid, t0, t0, t0)
      steps += if (k == 0) step.withFrontTime(melMs, frontendMs) else step
      start = end
      k++
    }
    nextChunk = k
    return steps
  }

  internal fun Step.withFrontTime(mel: Double, frontend: Double) =
    Step(index, firstFrame, melFrames, lookahead, length, pre, post, logits, numFrames, mel, frontend, encoderMs,
      cacheMs, totalMs + mel + frontend)

  override fun toString() = "Nemotron3Diarizer(${config.name}, T=$t)"

  companion object {
    const val HIDDEN = 512
    const val HEAD_DIM = 64
    const val NUM_SPEAKERS = 8
    const val SUBSAMPLING = 8
    const val FRONTEND_FRAMES = 104
    const val ROPE_THETA = 10000f

    fun ropeTables(t: Int): Pair<FloatArray, FloatArray> {
      val half = HEAD_DIM / 2
      val invFreq = FloatArray(half) { 1f / ROPE_THETA.pow((2 * it).toFloat() / HEAD_DIM) }
      val c = FloatArray(t * HEAD_DIM)
      val s = FloatArray(t * HEAD_DIM)
      for (p in 0 until t) for (j in 0 until half) {
        val f = p.toFloat() * invFreq[j]
        val cf = cos(f)
        val sf = sin(f)
        c[p * HEAD_DIM + j] = cf
        c[p * HEAD_DIM + half + j] = cf
        s[p * HEAD_DIM + j] = sf
        s[p * HEAD_DIM + half + j] = sf
      }
      return c to s
    }

    /** Speech segments of [probability > threshold] per speaker: (start frame, end frame exclusive, speaker). */
    fun segments(logits: FloatArray, frames: Int, threshold: Float = 0.5f): List<IntArray> {
      val out = mutableListOf<IntArray>()
      for (s in 0 until NUM_SPEAKERS) {
        var start = -1
        for (f in 0..frames) {
          val active = f < frames && SpeakerCache.sigmoid(logits[f * NUM_SPEAKERS + s]) > threshold
          if (active && start < 0) start = f
          if (!active && start >= 0) {
            out += intArrayOf(start, f, s)
            start = -1
          }
        }
      }
      out.sortWith(compareBy<IntArray>({ it[0] }, { it[2] }))
      return out
    }
  }
}
