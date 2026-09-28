/*
 * The activity-to-segment conversion (sigmoid > 0.5 per 10 ms mel frame, gaps under 0.3 s merged) is the working
 * RTTM method validated in bench/nemotron3-diar (logs/patch.diff, ClosedLoopTest.writeRttm, RESULTS.md DER 0.013).
 * The model emits one logit row per 10 ms mel frame, NOT per 80 ms encoder row.
 */
package app.notebuddy.core.diar

import android.util.Log
import app.notebuddy.core.audio.WindowedWavReader
import com.google.ai.edge.litert.Environment
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One active run of a speaker: frames are 10 ms mel frames. */
data class SpeakerRun(val speaker: Int, val startFrame: Int, val endFrameExclusive: Int)

/** Result of one diarization pass. */
data class DiarizationResult(
  val runs: List<SpeakerRun>,
  val accelerator: String,
  val gpuFallbackReason: String?,
  val loadMs: Long,
  val diarizeMs: Long,
  val frameCount: Int,
  /** Requested config label ("gpu_fp16" / "gpu_fp32" / "gpu_accum" / "cpu"). */
  val configLabel: String = "unknown",
  /** Numeric summary of the logits this run produced; see [LogitsStats]. */
  val logitsStats: LogitsStats? = null,
  /** Set when the pipeline had to rerun diarization on a safer config; null when the first pass was used. */
  val retryReason: String? = null,
)

/**
 * Runs Nemotron-3-Diarization offline on a 16 kHz mono WAV.
 *
 * Assets (frontend_mel128_257.bin, hann400.bin, silence_embeds.bin) and the three .tflite graphs live in
 * filesDir/models/nemotron/. One [Diarizer] owns one engine; call [close] when done.
 */
class Diarizer private constructor(
  private val engine: LiteRtEngine,
  private val melFilters: FloatArray,
  private val hann: FloatArray,
  private val silence: FloatArray,
  val loadMs: Long,
) : AutoCloseable {

  /** Diarize the whole clip. [samples] must be 16 kHz mono. */
  fun run(samples: FloatArray): DiarizationResult {
    val t0 = System.nanoTime()
    val diarizer = Nemotron3Diarizer(engine, MelFrontend(melFilters, hann), silence, StreamConfig.OFFLINE)
    val steps = diarizer.runFile(samples)
    val diarizeMs = (System.nanoTime() - t0) / 1_000_000L
    val runs = runsFromSteps(steps)
    val stats = statsOf(steps)
    if (stats != null && stats.degenerate) {
      Log.w(TAG, "run produced degenerate logits on ${engine.configLabel}: $stats")
    }
    return DiarizationResult(
      runs = runs,
      accelerator = engine.acceleratorLabel,
      gpuFallbackReason = engine.fallbackReason,
      loadMs = loadMs,
      diarizeMs = diarizeMs,
      frameCount = if (steps.isEmpty()) 0 else steps.last().firstFrame + steps.last().numFrames,
      configLabel = engine.configLabel,
      logitsStats = stats,
      retryReason = null,
    )
  }

  /** Concatenates every step's logits into one [LogitsStats] summary, or null when no step emitted frames. */
  private fun statsOf(steps: List<Step>): LogitsStats? {
    if (steps.isEmpty()) return null
    val speakers = Nemotron3Diarizer.NUM_SPEAKERS
    val total = steps.sumOf { it.logits.size }
    if (total == 0) return null
    val all = FloatArray(total)
    var at = 0
    for (s in steps) {
      s.logits.copyInto(all, at)
      at += s.logits.size
    }
    return LogitsStats.of(all, speakers)
  }

  /**
   * Diarizes a whole file incrementally, reading it through [reader] one second at a time.
   *
   * Same arithmetic and same result as [run] (the P0 spike proved the streamed steps are bit-identical to the
   * whole-file ones), but nothing proportional to the file length is ever held: the sample window, the embed
   * window and the runs are all bounded, so a 3 h recording costs what a 5 min one does.
   *
   * [onProgress] receives the fed fraction of the file, for the UI.
   */
  fun runStream(reader: WindowedWavReader, onProgress: (Float) -> Unit = {}): DiarizationResult {
    val t0 = System.nanoTime()
    val session = openStream()
    val tracker = RunTracker()
    val acc = LogitsAccumulator(Nemotron3Diarizer.NUM_SPEAKERS)
    val buf = FloatArray(WindowedWavReader.WINDOW)
    reader.reset()
    var fed = 0L
    try {
      while (fed < reader.numFrames) {
        val n = reader.read(buf, minOf(buf.size.toLong(), reader.numFrames - fed).toInt())
        if (n <= 0) break
        for (s in session.feed(buf, 0, n)) {
          tracker.feed(s)
          acc.feed(s.logits)
        }
        fed += n
        onProgress(fed.toFloat() / reader.numFrames)
      }
      for (s in session.finish()) {
        tracker.feed(s)
        acc.feed(s.logits)
      }
    } finally {
      session.close()
    }
    val diarizeMs = (System.nanoTime() - t0) / 1_000_000L
    val stats = acc.stats()
    if (stats != null && stats.degenerate) {
      Log.w(TAG, "streamed run produced degenerate logits on ${engine.configLabel}: $stats")
    }
    return DiarizationResult(
      runs = tracker.finish(),
      accelerator = engine.acceleratorLabel,
      gpuFallbackReason = engine.fallbackReason,
      loadMs = loadMs,
      diarizeMs = diarizeMs,
      frameCount = tracker.frames,
      configLabel = engine.configLabel,
      logitsStats = stats,
      retryReason = null,
    )
  }

  /**
   * The offline whole-file pass over [samples], as steps instead of segments. Same call `run` makes; exposed so
   * the streaming parity probe can compare per-frame logits against [openStream] on one engine.
   */
  fun runFileSteps(samples: FloatArray): List<Step> =
    Nemotron3Diarizer(engine, MelFrontend(melFilters, hann), silence, StreamConfig.OFFLINE).runFile(samples)

  /**
   * Opens an incremental session that feeds the same offline graph in bounded windows. The engine is shared with
   * this `Diarizer`, so a session must be finished (or closed) before [run] or another session is started.
   */
  fun openStream(config: StreamConfig = StreamConfig.OFFLINE, retainSteps: Boolean = false): DiarStreamSession =
    DiarStreamSession(engine, melFilters, hann, silence, config, retainSteps)

  /** The configuration this engine is actually running ("gpu_fp16" / "cpu" / ...). */
  val configLabel: String get() = engine.configLabel

  /** The accelerator in use ("gpu" / "cpu"), as reported by the engine. */
  val acceleratorLabel: String get() = engine.acceleratorLabel

  /** Compile-failure fallback reason, if the requested config did not load. */
  val fallbackReason: String? get() = engine.fallbackLabel

  override fun close() = engine.close()

  companion object {
    private const val TAG = "NoteBuddyDiar"
    private const val THRESHOLD = 0.5f
    private const val MERGE_GAP_S = 0.3

    /** Expected file names in the models directory. */
    const val FRONTEND = "nemotron3_diar_frontend.tflite"
    const val ENCODER_OFFLINE = "nemotron3_diar_encoder_offline_fp16.tflite"
    const val ENCODER_LOW_LATENCY = "nemotron3_diar_encoder_low_latency_fp16.tflite"
    const val ASSET_FILTERS = "frontend_mel128_257.bin"
    const val ASSET_HANN = "hann400.bin"
    const val ASSET_SILENCE = "silence_embeds.bin"

    /**
     * Preference order tried when calibrating a device: the upstream default first, then the numerically safer
     * GPU configs, then the CPU reference. The CPU is always last because it is correct but slowest.
     */
    val CONFIG_PREFERENCE = listOf(
      LiteRtEngine.Config.GPU_FP16,
      LiteRtEngine.Config.GPU_ACCUM,
      LiteRtEngine.Config.GPU_FP32,
      LiteRtEngine.Config.CPU,
    )

    /** Name of the file (inside [cacheDir]) that records the configuration chosen by the last calibration. */
    const val CALIBRATION_FILE = "diar_calibration.txt"

    /**
     * Loads the graphs and the assets, picking a configuration that is numerically correct on this device.
     * Returns null when any file is missing.
     *
     * The choice is made once by [DiarizationCalibration] and cached in [cacheDir] (pass the app's cache dir).
     * Pass a non-null [cacheDir] on the first load; later loads reuse the recorded config unless [forceProbe].
     * [onlyConfig] pins one configuration (used by benchmarks and tests).
     */
    fun create(
      modelsDir: File,
      assets: android.content.res.AssetManager? = null,
      cacheDir: File? = null,
      onlyConfig: LiteRtEngine.Config? = null,
      forceCpu: Boolean = false,
    ): Diarizer? {
      val pinned = onlyConfig ?: if (forceCpu) LiteRtEngine.Config.CPU else null
      val need = listOf(FRONTEND, ENCODER_OFFLINE, ASSET_FILTERS, ASSET_HANN, ASSET_SILENCE)
      val missing = need.filter { !File(modelsDir, it).isFile }
      if (missing.isNotEmpty()) {
        Log.w(TAG, "diarization models missing: $missing")
        return null
      }
      val t0 = System.nanoTime()
      val env = Environment.create()
      val filters = floats(File(modelsDir, ASSET_FILTERS))
      val hann = floats(File(modelsDir, ASSET_HANN))
      val silence = floats(File(modelsDir, ASSET_SILENCE))
      val engine = if (pinned != null) {
        val e = LiteRtEngine.create(modelsDir, env, pinned)
        Log.i(TAG, "diar engine pinned to ${pinned.label}: accel=${e.acceleratorLabel} fallback=${e.fallbackReason ?: "none"}")
        e
      } else {
        calibrate(modelsDir, env, assets, cacheDir, filters, hann, silence)
      }
      val loadMs = (System.nanoTime() - t0) / 1_000_000L
      Log.i(
        TAG,
        "diar engine ready: config=${engine.configLabel} accel=${engine.acceleratorLabel} load=${loadMs}ms " +
          "fallback=${engine.fallbackReason ?: "none"}",
      )
      return Diarizer(engine, filters, hann, silence, loadMs)
    }

    /**
     * Loads the cached configuration if it still passes the calibration clip; otherwise probes the preference
     * order and caches the first configuration that does. Throws when nothing passes, so diarization never runs
     * on a configuration known to be wrong.
     *
     * The calibration clip ships with the models as [DiarizationCalibration.CLIP_FILE]. When it is absent (an
     * older model set), calibration cannot run, so the first GPU config is used as-is and that is logged plainly.
     */
    private fun calibrate(
      modelsDir: File,
      env: Environment,
      assets: android.content.res.AssetManager?,
      cacheDir: File?,
      filters: FloatArray,
      hann: FloatArray,
      silence: FloatArray,
    ): LiteRtEngine {
      val clip = DiarizationCalibration.loadClip(assets)
      if (clip == null) {
        // No verification clip, so the config cannot be checked. On a GPU whose DEFAULT-precision graph produces
        // zero speakers (measured on the Adreno 640), the first preference would ship a silently-wrong result.
        // Fall back to the numerically safe GPU config (FP32) instead: it is the same graph at full precision, so
        // it is correct on every GPU seen, and it is what calibration converges to on a device like that anyway.
        val safe = CONFIG_PREFERENCE.firstOrNull { it == LiteRtEngine.Config.GPU_FP32 }
          ?: CONFIG_PREFERENCE.first()
        Log.w(
          TAG,
          "calibration clip unavailable (${DiarizationCalibration.CLIP_ASSET}); using ${safe.label} unverified",
        )
        return LiteRtEngine.create(modelsDir, env, safe)
      }
      val cache = cacheDir?.let { File(it, CALIBRATION_FILE) }
      val cached = cache?.takeIf { it.isFile }?.readText()?.trim()?.let { label ->
        CONFIG_PREFERENCE.firstOrNull { it.label == label }
      }
      val order = if (cached != null) listOf(cached) + CONFIG_PREFERENCE.filter { it != cached } else CONFIG_PREFERENCE
      for ((rank, config) in order.withIndex()) {
        val engine = try {
          LiteRtEngine.create(modelsDir, env, config)
        } catch (t: Throwable) {
          Log.w(TAG, "calibration: ${config.label} failed to load: ${t.message}")
          continue
        }
        // A compile-failure fallback already put this engine on the CPU; do not probe it as if it were the GPU.
        if (engine.acceleratorLabel != config.accelerator.label) {
          Log.w(TAG, "calibration: ${config.label} fell back at load: ${engine.fallbackReason}")
          engine.close()
          continue
        }
        val probe = DiarizationCalibration.probe(Diarizer(engine, filters, hann, silence, 0L), clip)
        if (probe.passed) {
          Log.i(
            TAG,
            "calibration: chose ${config.label} (runs=${probe.runs} ${probe.stats} spread=%.4f)".format(probe.spread),
          )
          if (rank > 0) Log.w(TAG, "calibration: preferred configs unusable, settled on ${config.label}")
          cache?.writeText(config.label)
          return engine
        }
        Log.w(TAG, "calibration: ${config.label} REJECTED: ${probe.reason} (${probe.stats})")
        engine.close()
      }
      throw IllegalStateException("no usable diarization configuration (all probes failed)")
    }

    /** Wraps an already-built engine with the frontend assets, for tests and the debug probe. */
    fun forProbe(
      engine: LiteRtEngine,
      filters: FloatArray,
      hann: FloatArray,
      silence: FloatArray,
      loadMs: Long = 0L,
    ): Diarizer = Diarizer(engine, filters, hann, silence, loadMs)

    private fun floats(file: File): FloatArray {
      val bytes = file.readBytes()
      val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      return FloatArray(bytes.size / 4) { bb.getFloat(it * 4) }
    }

    /**
     * Turns per-frame logits into merged active runs. A speaker is active where sigmoid(logit) > 0.5; two active
     * runs of the same speaker separated by a gap of at most 0.3 s merge. Frame rate is 10 ms (mel frames).
     */
    fun runsFromSteps(steps: List<Step>, threshold: Float = THRESHOLD, mergeGapS: Double = MERGE_GAP_S): List<SpeakerRun> {
      if (steps.isEmpty()) return emptyList()
      val numSpeakers = Nemotron3Diarizer.NUM_SPEAKERS
      val frameS = MelFrontend.HOP.toDouble() / MelFrontend.SAMPLE_RATE
      val last = steps.last()
      val total = last.firstFrame + last.numFrames + 2
      val probs = Array(numSpeakers) { FloatArray(total) { 0f } }
      for (s in steps) {
        val base = s.firstFrame
        for (f in 0 until s.numFrames) {
          for (sp in 0 until numSpeakers) {
            probs[sp][base + f] = SpeakerCache.sigmoid(s.logits[f * numSpeakers + sp])
          }
        }
      }
      val out = mutableListOf<SpeakerRun>()
      val mergeFrames = (mergeGapS / frameS).toInt()
      for (sp in 0 until numSpeakers) {
        var startF = -1
        var lastActiveF = -1
        var f = 0
        while (f <= total) {
          val on = f < total && probs[sp][f] > threshold
          if (on) {
            if (startF < 0) startF = f
            lastActiveF = f
          } else if (startF >= 0) {
            var nf = f
            var nextOn = false
            while (nf < total && (nf - lastActiveF) <= mergeFrames) {
              if (probs[sp][nf] > threshold) {
                nextOn = true
                break
              }
              nf++
            }
            if (!nextOn) {
              out += SpeakerRun(sp, startF, lastActiveF + 1)
              startF = -1
            }
          }
          f++
        }
      }
      return out
    }
  }
}
