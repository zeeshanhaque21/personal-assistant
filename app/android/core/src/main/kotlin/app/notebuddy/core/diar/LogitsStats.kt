/*
 * Numeric self-check and run-time diagnostics for Nemotron-3-Diarization graph B.
 *
 * Motivation: on an Adreno 640 (Galaxy Note 10+) graph B compiles on the OpenCL delegate and runs, but emits
 * output that yields zero speaker runs, with no error reported anywhere. A silent wrong answer is worse than a
 * crash, so every diarization run carries a [LogitsStats] summary and the engine refuses a configuration whose
 * self-check does not pass.
 */
package app.notebuddy.core.diar

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Summary statistics of one batch of graph-B logits, used both for the load-time self-check and to record what
 * a production run actually produced.
 *
 * [nanCount] and [infCount] are hard failures: a delegate that emits NaN/Inf cannot be trusted. [maxProb] is the
 * largest sigmoid over all rows and speakers; a run that produced speech but never crosses 0.5 (i.e. [maxProb]
 * far below 0.5) explains "words but no speakers" without any NaN.
 */
data class LogitsStats(
  val rows: Int,
  val speakers: Int,
  val min: Float,
  val max: Float,
  val mean: Float,
  val nanCount: Int,
  val infCount: Int,
  val maxProb: Float,
) {
  val finite: Boolean get() = nanCount == 0 && infCount == 0

  /** True when the logits carry no usable signal at all (all-zero, or no speaker ever crosses the threshold). */
  val degenerate: Boolean get() = !finite || maxProb < 0.5f

  override fun toString(): String {
    val s = StringBuilder()
    s.append("rows=").append(rows)
    s.append(" speakers=").append(speakers)
    s.append(" min=").append("%.4f".format(min))
    s.append(" max=").append("%.4f".format(max))
    s.append(" mean=").append("%.4f".format(mean))
    s.append(" nan=").append(nanCount)
    s.append(" inf=").append(infCount)
    s.append(" maxProb=").append("%.4f".format(maxProb))
    return s.toString()
  }

  companion object {
    /** Summarizes [logits] laid out as [rows x speakers]. [speakers] is normally 8. */
    fun of(logits: FloatArray, speakers: Int): LogitsStats {
      if (logits.isEmpty() || speakers <= 0) {
        // No output at all is not "clean"; report it as non-finite so callers treat it as a failure.
        return LogitsStats(0, speakers, 0f, 0f, 0f, 1, 0, 0f)
      }
      val rows = logits.size / speakers
      var lo = Float.MAX_VALUE
      var hi = -Float.MAX_VALUE
      var sum = 0.0
      var nan = 0
      var inf = 0
      var maxProb = 0f
      for (i in logits.indices) {
        val v = logits[i]
        if (v.isNaN()) {
          nan++
          continue
        }
        if (v.isInfinite()) {
          inf++
          continue
        }
        if (v < lo) lo = v
        if (v > hi) hi = v
        sum += v
        val p = sigmoid(v)
        if (p > maxProb) maxProb = p
      }
      val finiteCount = (logits.size - nan - inf).coerceAtLeast(1)
      if (nan + inf == logits.size) {
        lo = 0f
        hi = 0f
      }
      return LogitsStats(
        rows = rows,
        speakers = speakers,
        min = lo,
        max = hi,
        mean = (sum / finiteCount).toFloat(),
        nanCount = nan,
        infCount = inf,
        maxProb = maxProb,
      )
    }

    /** Numerically stable sigmoid; shared with [SpeakerCache]. */
    fun sigmoid(x: Float): Float {
      if (x >= 0f) {
        val e = exp(-x.toDouble())
        return (1.0 / (1.0 + e)).toFloat()
      }
      val e = exp(x.toDouble())
      return (e / (1.0 + e)).toFloat()
    }
  }
}

/**
 * Running version of [LogitsStats.of] for a stream whose steps are never all in memory at once.
 *
 * `of` concatenates every step's logits into one array (O(duration): 1.1 MB per hour of audio, and it is the only
 * per-duration allocation the streaming diarizer would otherwise still make). This keeps the same summary in O(1)
 * by folding each step as it is emitted, so a multi-hour run produces the guard's self-check numbers for free.
 */
class LogitsAccumulator(private val speakers: Int) {
  private var rows = 0
  private var lo = Float.MAX_VALUE
  private var hi = -Float.MAX_VALUE
  private var sum = 0.0
  private var finite = 0L
  private var nan = 0L
  private var inf = 0L
  private var maxProb = 0f

  fun feed(logits: FloatArray) {
    rows += logits.size / speakers
    for (v in logits) {
      if (v.isNaN()) {
        nan++
        continue
      }
      if (v.isInfinite()) {
        inf++
        continue
      }
      if (v < lo) lo = v
      if (v > hi) hi = v
      sum += v
      finite++
      val p = LogitsStats.sigmoid(v)
      if (p > maxProb) maxProb = p
    }
  }

  /** Null when nothing was fed, matching [Diarizer.statsOf]'s "no step emitted frames" case. */
  fun stats(): LogitsStats? {
    if (finite + nan + inf == 0L) return null
    val any = finite + nan + inf
    if (nan + inf == any) {
      lo = 0f
      hi = 0f
    }
    return LogitsStats(
      rows = rows,
      speakers = speakers,
      min = if (lo == Float.MAX_VALUE) 0f else lo,
      max = if (hi == -Float.MAX_VALUE) 0f else hi,
      mean = (sum / finite.coerceAtLeast(1L)).toFloat(),
      nanCount = nan.toInt(),
      infCount = inf.toInt(),
      maxProb = maxProb,
    )
  }
}

/**
 * One candidate configuration's calibration outcome: what [config] produced on the real calibration clip, and
 * whether it is usable. [reason] is null when the config passed. [runs] is the number of speaker runs produced.
 */
data class CalibrationProbe(
  val config: LiteRtEngine.Config,
  val stats: LogitsStats,
  val spread: Float,
  val runs: Int,
  val passed: Boolean,
  val reason: String?,
)

/**
 * Calibrates a device by running a real, short built-in speech clip through a full diarization pass and scoring
 * the result, so the engine picks the configuration that is actually correct on its GPU instead of assuming
 * FP16 works.
 *
 * Why a real clip and not a synthetic input vector: graph B's output is [8*maxRows x 8] (5472 rows) and it pads
 * every row past the step length. A fabricated input leaves most rows masked, which drives even a correct CPU
 * pass to NaN (measured: 43776 NaN values in 5472x8), so the comparison is meaningless. A real clip exercises
 * the production path, and the property worth asserting is exactly what production needs: does this
 * configuration produce speaker runs on speech.
 */
object DiarizationCalibration {

  /** Asset path of the calibration clip bundled in the APK. */
  const val CLIP_ASSET = "nemotron3_diar_calibration.wav"

  /** Seconds of the calibration clip to use; 8 s keeps a once-per-device calibration quick. */
  const val CLIP_SECONDS = 8

  /**
   * Reads the calibration clip from the app assets and trims it to [CLIP_SECONDS]; null when absent or bad.
   * The clip is bundled in the APK rather than downloaded, because it is a fixed bench artifact with no upstream
   * home and must exist before the first diarization on a fresh install.
   */
  fun loadClip(assets: android.content.res.AssetManager?, sampleRate: Int = 16000): FloatArray? {
    if (assets == null) return null
    return try {
      val bytes = assets.open(CLIP_ASSET).use { it.readBytes() }
      val all = WavReader.readBytes(bytes, CLIP_ASSET).samples
      val want = CLIP_SECONDS * sampleRate
      if (all.size <= want) all else all.copyOf(want)
    } catch (t: Throwable) {
      null
    }
  }

  /** Logit spread below this on real speech means the graph collapsed. */
  const val MIN_SPREAD = 1.0f

  /**
   * A healthy graph B on real speech puts at least one logit well above 0.5. Adreno FP16 does not overflow to
   * NaN; it saturates every logit into a narrow negative band (observed max sigmoid 0.086 versus 0.999 for
   * FP32/cpu), so a probability floor is the discriminator that actually separates the two.
   */
  const val MIN_MAX_PROB = 0.5f

  /**
   * Probes one diarizer: runs [samples] through a full diarization pass and reports whether the result is
   * usable. Never throws; a thrown error is reported as a failed probe with the exception text as the reason.
   */
  fun probe(diarizer: Diarizer, samples: FloatArray): CalibrationProbe {
    val config = configOf(diarizer)
    val result = try {
      diarizer.run(samples)
    } catch (t: Throwable) {
      return CalibrationProbe(
        config = config,
        stats = emptyStats(),
        spread = 0f,
        runs = 0,
        passed = false,
        reason = "diarize threw ${t.javaClass.simpleName}: ${t.message}",
      )
    }
    val stats = result.logitsStats ?: emptyStats()
    val spread = stats.max - stats.min
    val reason = when {
      !stats.finite -> "non-finite logits (nan=${stats.nanCount} inf=${stats.infCount})"
      result.runs.isEmpty() -> "0 speaker runs on a known-speech clip (maxProb=%.4f max=%.4f)".format(
        stats.maxProb, stats.max,
      )
      stats.maxProb < MIN_MAX_PROB -> "logits saturated low (maxProb=%.4f < %.4f)".format(stats.maxProb, MIN_MAX_PROB)
      spread < MIN_SPREAD -> "logits collapsed (spread=%.4f < %.4f)".format(spread, MIN_SPREAD)
      else -> null
    }
    return CalibrationProbe(
      config = config,
      stats = stats,
      spread = spread,
      runs = result.runs.size,
      passed = reason == null,
      reason = reason,
    )
  }



  private fun emptyStats() = LogitsStats(0, Nemotron3Diarizer.NUM_SPEAKERS, 0f, 0f, 0f, 0, 0, 0f)

  private fun configOf(diarizer: Diarizer): LiteRtEngine.Config =
    LiteRtEngine.Config.entries.firstOrNull { it.label == diarizer.configLabel } ?: LiteRtEngine.Config.GPU_FP16
}
