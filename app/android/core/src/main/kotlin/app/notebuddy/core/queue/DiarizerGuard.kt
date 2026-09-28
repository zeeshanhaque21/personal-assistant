/*
 * Run-time guard for diarization.
 *
 * A calibrated device normally diarizes once and is done. But a GPU can misbehave only on certain inputs (large
 * batches, long clips, thermal downclock), so this guard checks the result of each run: if ASR heard speech but
 * the diarization produced no speakers, or the logits are non-finite / degenerate, it tears the engine down,
 * steps to the next safer configuration, and reruns. The reason is returned so the note can record it and the
 * transcript is never shipped silently unlabelled.
 */
package app.notebuddy.core.queue

import android.content.Context
import android.util.Log
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.diar.DiarizationResult
import app.notebuddy.core.diar.Diarizer
import app.notebuddy.core.diar.LiteRtEngine
import app.notebuddy.core.model.ModelRepositoryImpl

/**
 * One guarded diarization attempt: the [result] actually used, the [retryReason] when a retry happened (null on a
 * clean first pass), and the [config] the used result came from.
 */
internal data class GuardedDiarization(
    val result: DiarizationResult?,
    val retryReason: String?,
) {
    val configLabel: String get() = result?.configLabel ?: "none"
    val accelerator: String get() = result?.accelerator ?: "none"

    /** Front-matter value: the model plus the config and any fallback, so a note is never silently unlabelled. */
    val diarizationModelLabel: String
        get() {
            val base = "nemotron-3-diarization"
            val cfg = configLabel
            return if (retryReason == null) "$base-$cfg" else "$base-$cfg-retry"
        }
}

/**
 * Owns one calibrated [Diarizer] for the process lifetime and reruns it on a safer configuration when a run
 * looks wrong. Keep one instance per process alongside the STT engine.
 */
internal class DiarizerGuard(
    private val context: Context,
    private val models: ModelRepositoryImpl,
) {
    private var diar: Diarizer? = null
    private var currentConfig: LiteRtEngine.Config? = null

    /**
     * Diarizes [samples], retrying on safer configurations when the first pass is not trustworthy.
     *
     * [expectSpeakers] is true when the ASR produced words; only then does "zero speakers" count as a failure,
     * because a genuinely silent note may legitimately have none.
     */
    fun run(samples: FloatArray, expectSpeakers: Boolean): GuardedDiarization {
        val engine = ensureDiarizer() ?: return GuardedDiarization(null, "diarizer unavailable")
        var result = engine.run(samples)
        val firstConfig = result.configLabel
        var reason = check(result, expectSpeakers)
        if (reason == null) return GuardedDiarization(result, null)

        Log.w(TAG, "diarization looked wrong on $firstConfig (${reason}); retrying on a safer configuration")
        var lastReason = reason
        for (config in nextConfigs(currentConfig)) {
            close()
            currentConfig = config
            val retried = ensureDiarizer() ?: continue
            result = retried.run(samples)
            reason = check(result, expectSpeakers)
            if (reason == null) {
                val note = "first pass $firstConfig: $lastReason; recovered on ${config.label}"
                Log.w(TAG, "diarization recovered on ${config.label}")
                return GuardedDiarization(result, note)
            }
            lastReason = reason
        }
        // Nothing recovered; return the last result but say so plainly so the caller records it.
        return GuardedDiarization(result, "all configs failed: $lastReason")
    }

    /**
     * Streaming counterpart of [run]: diarizes the file through [reader] and retries the whole pass on a safer
     * configuration when the first one is not trustworthy. Same [check] decision, same config ladder, same
     * returned reason; a retry simply rewinds the reader and feeds the stream again.
     */
    fun runStream(
        reader: WindowedWavReader,
        expectSpeakers: Boolean,
        onProgress: (Float) -> Unit = {},
    ): GuardedDiarization {
        val engine = ensureDiarizer() ?: return GuardedDiarization(null, "diarizer unavailable")
        reader.reset()
        var result = engine.runStream(reader, onProgress)
        val firstConfig = result.configLabel
        var reason = check(result, expectSpeakers)
        if (reason == null) return GuardedDiarization(result, null)

        Log.w(TAG, "streamed diarization looked wrong on $firstConfig (${reason}); retrying on a safer configuration")
        var lastReason = reason
        for (config in nextConfigs(currentConfig)) {
            close()
            currentConfig = config
            val retried = ensureDiarizer() ?: continue
            reader.reset()
            result = retried.runStream(reader, onProgress)
            reason = check(result, expectSpeakers)
            if (reason == null) {
                val note = "first pass $firstConfig: $lastReason; recovered on ${config.label}"
                Log.w(TAG, "streamed diarization recovered on ${config.label}")
                return GuardedDiarization(result, note)
            }
            lastReason = reason
        }
        return GuardedDiarization(result, "all configs failed: $lastReason")
    }

    /** Null when the result is usable; otherwise a human-readable reason to retry. */
    private fun check(result: DiarizationResult, expectSpeakers: Boolean): String? =
        checkResult(result, expectSpeakers)

    private fun nextConfigs(from: LiteRtEngine.Config?): List<LiteRtEngine.Config> {
        val order = Diarizer.CONFIG_PREFERENCE
        val start = if (from == null) 0 else order.indexOf(from) + 1
        return order.drop(start.coerceAtLeast(0))
    }

    private fun ensureDiarizer(): Diarizer? {
        diar?.let { return it }
        val created = Diarizer.create(
            models.dir,
            assets = context.assets,
            cacheDir = context.cacheDir,
            onlyConfig = currentConfig,
        )
        diar = created
        if (created != null && currentConfig == null) {
            currentConfig = Diarizer.CONFIG_PREFERENCE.firstOrNull { it.label == created.configLabel }
        }
        return created
    }

    /**
     * Sets the configuration of the first attempt, for the debug probe only. A production caller leaves this null
     * so the guard starts from the calibrated choice; the probe pins a deliberately broken config to exercise the
     * retry path on real hardware.
     */
    internal fun startAtForProbe(config: LiteRtEngine.Config) {
        currentConfig = config
    }

    fun close() {
        diar?.close()
        diar = null
    }

    companion object {
        private const val TAG = "NoteBuddyQueue"

        /**
         * Null when [result] is usable; otherwise a reason to retry on a safer configuration. Pure, so the decision
         * is unit-testable without a device or model: the three failure modes are non-finite logits, "ASR heard
         * speech but diarization found no speaker", and degenerate (never-crosses-0.5) logits.
         *
         * [expectSpeakers] is true when the ASR produced words; only then does zero-speakers count as a failure,
         * because a genuinely silent note may legitimately have none.
         */
        internal fun checkResult(result: DiarizationResult, expectSpeakers: Boolean): String? {
            val stats = result.logitsStats
            if (stats != null && !stats.finite) {
                return "non-finite logits (nan=${stats.nanCount} inf=${stats.infCount})"
            }
            if (expectSpeakers && result.runs.isEmpty()) {
                return "ASR produced words but diarization produced 0 speaker runs" +
                    (stats?.let { " (maxProb=%.4f)".format(it.maxProb) } ?: "")
            }
            if (expectSpeakers && result.logitsStats?.degenerate == true) {
                return "degenerate logits ${result.logitsStats}"
            }
            return null
        }
    }
}
