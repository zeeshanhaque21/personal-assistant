/*
 * Incremental driver of the OFFLINE Nemotron-3-Diarization graph.
 *
 * The whole-file path (`Nemotron3Diarizer.runFile`) computes every mel frame and every graph-A block up front and
 * keeps all of them (plus all embeds) in memory; that is what makes a 3 h clip impossible. This class keeps the
 * same arithmetic but bounds every buffer:
 *
 *   - samples: the mel front end runs with `cacheFrames = false`, so a frame is computed once and its samples can
 *     be dropped (`trimBefore`) as soon as the frame is done. The retained sample window is one feed sub-chunk
 *     plus one graph-A block (~104 mel frames) long, independent of the stream length.
 *   - mel frames: never stored (the offline cache would be ~184 MB per hour).
 *   - embeds: only the embeds of the steps not yet encoded are kept, in a fixed window of
 *     `chunkFrames + rightContext + 2 * blockEmbeds` rows (406 rows = 831 KB for OFFLINE).
 *
 * Everything that genuinely crosses a step boundary - the Arrival-Order Speaker Cache, the FIFO of recent encoder
 * frames, the rope tables and the packed buffer - lives in [Nemotron3Diarizer] and is untouched by this class, so
 * it carries across [feed] calls unchanged. See bench/diarization/STREAMING_SPIKE.md for the equivalence argument
 * against `runFile` and for the measured parity.
 */
package app.notebuddy.core.diar

/**
 * Feeds 16 kHz mono audio into the offline graph-B build incrementally.
 *
 * [feed] appends audio and returns every [Step] whose inputs are complete; [finish] closes the stream, zero-pads
 * the tail exactly like `runFile` does and returns the remaining steps. A session is single-use.
 */
class DiarStreamSession(
  internal val engine: Engine,
  melFilters: FloatArray,
  hann: FloatArray,
  silence: FloatArray,
  val config: StreamConfig = StreamConfig.OFFLINE,
  /**
   * Whether to keep the emitted [Step]s (each holds a `numFrames x 8` logits array). Off by default: a stream that
   * runs for hours must not accumulate anything proportional to its length. The parity probe turns it on for the
   * short clips where the steps are compared.
   */
  private val retainSteps: Boolean = false,
) : AutoCloseable {

  private val mel = MelFrontend(melFilters, hann, cacheFrames = false)
  private val diar = Nemotron3Diarizer(engine, mel, silence, config)

  private val blockEmbeds = Nemotron3Diarizer.FRONTEND_FRAMES / Nemotron3Diarizer.SUBSAMPLING
  private val melBuf = FloatArray(Nemotron3Diarizer.FRONTEND_FRAMES * MelFrontend.N_MELS)

  /** Embeds of the steps not yet encoded. Absolute embed index of [win][0] is [winBase]. */
  private var win = FloatArray(WIN_EMBEDS * Nemotron3Diarizer.HIDDEN)
  private var winBase = 0

  /** Embeds produced by graph A so far (always a multiple of [blockEmbeds]). */
  private var producedEmbeds = 0

  /** Start embed of the next step. */
  private var nextStart = 0
  private var k = 0
  private var closed = false
  private val emitted = mutableListOf<Step>()

  /** Peak samples retained by the mel front end: the quantity that must stay flat over a multi-hour stream. */
  var peakWindowSamples = 0
    private set

  /** Peak embeds retained. Constant by construction; reported as the memory bound proof. */
  var peakEmbeds = 0
    private set

  /** Samples appended so far. */
  val totalSamples: Int get() = mel.numSamples

  /** Steps emitted so far; empty unless [retainSteps] is on. */
  val steps: List<Step> get() = emitted

  /** Steps emitted so far, whether or not they are retained. */
  var emittedSteps = 0
    private set

  val numSteps: Int get() = k

  /** Bytes of sample window retained right now. */
  val windowSamples: Int get() = mel.windowSamples

  /**
   * Appends [count] samples of the stream and returns the steps that became complete. Large inputs are processed
   * in [FEED_CHUNK]-sample sub-chunks, so the caller may hand over any amount of audio without growing memory.
   */
  fun feed(samples: FloatArray, offset: Int = 0, count: Int = samples.size - offset): List<Step> {
    check(!closed) { "session already finished" }
    require(count >= 0 && offset + count <= samples.size) { "feed window out of range" }
    val out = mutableListOf<Step>()
    var at = offset
    var left = count
    while (left > 0) {
      val n = minOf(left, FEED_CHUNK)
      mel.append(samples, at, n)
      at += n
      left -= n
      val ready = producedSteps()
      out += ready
    }
    peakWindowSamples = maxOf(peakWindowSamples, mel.windowSamples)
    peakEmbeds = maxOf(peakEmbeds, producedEmbeds - winBase)
    emittedSteps += out.size
    if (retainSteps) emitted += out
    return out
  }

  /**
   * Ends the stream, computes the zero-padded tail and returns the remaining steps. The last block(s) are pushed
   * through graph A with the same zero padding `runFile` uses, so the final steps match it bit for bit.
   */
  fun finish(): List<Step> {
    check(!closed) { "already finished" }
    closed = true
    mel.close()
    val valid = mel.numSamples / MelFrontend.HOP
    val frames = valid + 1
    val numEmbeds = (frames + Nemotron3Diarizer.SUBSAMPLING - 1) / Nemotron3Diarizer.SUBSAMPLING
    val out = mutableListOf<Step>()
    var start = nextStart
    while (start < numEmbeds) {
      val end = minOf(start + config.chunkFrames, numEmbeds)
      val hi = minOf(end + config.rightContext, numEmbeds)
      produceFor(hi)
      val count = hi - start
      // runFile's `frames` argument is min(frames - start*8, count*8); for an unclipped step the first term wins,
      // for a clipped tail the second one does. Same expression, same inputs.
      val framesParam = minOf(frames - start * Nemotron3Diarizer.SUBSAMPLING, count * Nemotron3Diarizer.SUBSAMPLING)
      // runFile always passes the full validity array, but every row of an unclipped step is valid (proved in the
      // spike report), and passing null is exactly equivalent there. Only the clipped tail needs the array.
      val allValid = (hi - 1) * Nemotron3Diarizer.SUBSAMPLING < valid
      val embedValid =
        if (allValid) null
        else BooleanArray(count) { (start + it) * Nemotron3Diarizer.SUBSAMPLING < valid }
      out += encode(start, count, end - start, hi - end, framesParam, embedValid)
      // Retain from the NEXT step's start, exactly like producedSteps() does. `hi` can run up to `rightContext`
      // rows past the next start; trimming to it drops embeds that step still reads and `encode` then gets a
      // negative `from` (crash at Nemotron3Diarizer.kt:111). On the clipped tail the min() keeps `size` >= 0.
      trim(minOf(start + count, start + config.chunkFrames))
      start += config.chunkFrames
    }
    peakWindowSamples = maxOf(peakWindowSamples, mel.windowSamples)
    peakEmbeds = maxOf(peakEmbeds, producedEmbeds - winBase)
    emittedSteps += out.size
    if (retainSteps) emitted += out
    return out
  }

  /** Pushes every block whose 104 mel frames are final, then emits every step whose 380 embeds exist. */
  private fun producedSteps(): List<Step> {
    val out = mutableListOf<Step>()
    while (true) {
      produceFor(nextStart + config.chunkFrames + config.rightContext)
      if (producedEmbeds < nextStart + config.chunkFrames + config.rightContext) break
      // Unclipped: runFile would take end = start + chunkFrames and hi = end + rightContext here, because the
      // final embed count can only be larger than the 380 embeds that already exist (see the report).
      out += encode(
        nextStart,
        config.chunkFrames + config.rightContext,
        config.chunkFrames,
        config.rightContext,
        (config.chunkFrames + config.rightContext) * Nemotron3Diarizer.SUBSAMPLING,
        null,
      )
      trim(nextStart + config.chunkFrames)
      nextStart += config.chunkFrames
    }
    return out
  }

  /** One graph-B step over the embed window, in runFile's argument order. */
  private fun encode(start: Int, count: Int, numChunk: Int, lookahead: Int, framesParam: Int, embedValid: BooleanArray?): Step {
    val t0 = System.nanoTime()
    val step = diar.encode(
      k,
      start * Nemotron3Diarizer.SUBSAMPLING,
      framesParam,
      lookahead,
      win,
      start - winBase,
      count,
      numChunk,
      start,
      embedValid,
      t0,
      t0,
      t0,
    )
    k++
    return step
  }

  /** Computes graph-A blocks until [target] embeds exist or the next block still reaches past the known samples. */
  private fun produceFor(target: Int) {
    while (producedEmbeds < target) {
      val b = producedEmbeds / blockEmbeds
      val f0 = b * Nemotron3Diarizer.FRONTEND_FRAMES
      if (!mel.closed && !mel.isFinal(f0 + Nemotron3Diarizer.FRONTEND_FRAMES - 1)) return
      // Blocks are computed in order, so every frame before f0 is done and the samples they read can go.
      mel.trimBefore(MelFrontend.HOP * f0 - MelFrontend.N_FFT / 2)
      melBuf.fill(0f)
      val computed = minOf(Nemotron3Diarizer.FRONTEND_FRAMES, mel.numSamples / MelFrontend.HOP - f0)
      if (computed > 0) mel.frames(f0, computed, melBuf)
      val emb = engine.frontend(melBuf)
      val at = (producedEmbeds - winBase) * Nemotron3Diarizer.HIDDEN
      require(at + emb.size <= win.size) { "embed window overflow: ${producedEmbeds - winBase} rows" }
      emb.copyInto(win, at)
      producedEmbeds += blockEmbeds
    }
  }

  /** Drops the embeds before [start]; the next step never reads them again. */
  private fun trim(start: Int) {
    if (start <= winBase) return
    val from = (start - winBase) * Nemotron3Diarizer.HIDDEN
    val size = (producedEmbeds - winBase) * Nemotron3Diarizer.HIDDEN
    win.copyInto(win, 0, from, size)
    winBase = start
  }

  override fun close() {
    // The mel front end holds no native resource; the engine is owned by the caller.
    if (!closed) {
      closed = true
      mel.close()
    }
  }

  companion object {
    /** Largest slice of one [feed] call appended before blocks are computed; bounds the sample window. */
    const val FEED_CHUNK = MelFrontend.SAMPLE_RATE

    /** Embed window capacity for the OFFLINE config: 340 + 40 + 2 * 13 = 406 rows = 831 KB. */
    private val WIN_EMBEDS =
      StreamConfig.OFFLINE.chunkFrames + StreamConfig.OFFLINE.rightContext +
        2 * (Nemotron3Diarizer.FRONTEND_FRAMES / Nemotron3Diarizer.SUBSAMPLING)
  }
}
