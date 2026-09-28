package app.notebuddy.core.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Debug
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import app.notebuddy.core.diar.DiarStreamSession
import app.notebuddy.core.diar.Diarizer
import app.notebuddy.core.diar.LiteRtEngine
import app.notebuddy.core.diar.MelFrontend
import app.notebuddy.core.diar.Nemotron3Diarizer
import app.notebuddy.core.diar.SpeakerCache
import app.notebuddy.core.diar.SpeakerRun
import app.notebuddy.core.diar.Step
import app.notebuddy.core.audio.WindowedWavReader
import java.io.File
import kotlin.math.abs

/**
 * Debug-only probe for the streaming diarizer (P0 spike). It runs the offline whole-file path and the incremental
 * [DiarStreamSession] path over the same WAV in a normal app process and writes their parity plus the process
 * memory numbers to `externalFilesDir("probe")/diarstream-<name>-<mode>.json`.
 *
 * Declared in the debug manifest with `android:process=":diarstream"` so every run starts from a clean process
 * (the bench script force-stops between runs) and `VmHWM` is a per-duration number rather than a high-water mark
 * inherited from an earlier clip.
 *
 *   adb shell am start-foreground-service -n app.notebuddy/app.notebuddy.core.probe.DiarStreamProbeService \
 *     --es wav conv_005_a --es mode both
 *
 * `mode` is `both` (parity, holds the whole file and both step lists), `stream` (bounded memory, any duration) or
 * `offline` (whole-file path alone, for the memory contrast on a clip that fits).
 */
class DiarStreamProbeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val name = intent?.getStringExtra(EXTRA_WAV) ?: "conv_005_a"
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: "both"
        val window = intent?.getIntExtra(EXTRA_WINDOW, 0)?.takeIf { it > 0 } ?: WindowedWavReader.WINDOW
        val configLabel = intent?.getStringExtra(EXTRA_DIAR_CONFIG)
        // `am` has no double extra (no `--ed`), so the cap travels as an int second count.
        val maxSec = (intent?.getIntExtra(EXTRA_MAX_SEC, 0) ?: 0).toDouble()
        Thread({ runProbe(name, mode, window, configLabel, maxSec) }, "diarstream-probe").start()
        return START_NOT_STICKY
    }

    private fun runProbe(name: String, mode: String, window: Int, configLabel: String?, maxSec: Double) {
        val log = StringBuilder()
        fun say(line: String) {
            Log.i(TAG, line)
            synchronized(log) { log.append(line).append('\n') }
        }
        val external = getExternalFilesDir("probe") ?: filesDir
        external.mkdirs()
        val outJson = File(external, "diarstream-$name-$mode.json")
        val sampler = MemSampler().also { it.start() }
        try {
            val modelsDir = File(filesDir, "models")
            val input = File(File(filesDir, "probe"), "$name.wav")
            check(input.isFile) { "missing input ${input.absolutePath}" }
            val pinned = configLabel?.let { label -> LiteRtEngine.Config.entries.firstOrNull { it.label == label } }
            val loadT0 = System.currentTimeMillis()
            val diarizer = Diarizer.create(modelsDir, assets = assets, cacheDir = cacheDir, onlyConfig = pinned)
            val loadMs = System.currentTimeMillis() - loadT0
            checkNotNull(diarizer) { "diarizer unavailable" }
            val reader = WindowedWavReader.open(input)
            // Cap the comparison prefix: the offline path holds the whole clip in one FloatArray and a second one
            // for its embeds, so a 30 min clip already exceeds the app heap (measured, see the report).
            val used = if (maxSec > 0) minOf(reader.numFrames, (maxSec * reader.sampleRate).toLong()) else reader.numFrames
            say(
                "$name[$mode]: pid=${android.os.Process.myPid()} ${reader.sampleRate}Hz ch=${reader.channels} " +
                    "${"%.1f".format(reader.durationSec)}s use=${"%.1f".format(used / reader.sampleRate.toDouble())}s " +
                    "cfg=${diarizer.configLabel} load=${loadMs}ms",
            )

            var offlineSteps: List<Step>? = null
            var offlineMs = 0L
            var offlinePeakWindow = 0
            // `load`: model load only, so the RSS table can separate the engine's resident footprint (GPU driver
            // mappings dominate VmHWM) from what the streaming path adds.
            if (mode == "load") Thread.sleep(6000)
            if (mode == "both" || mode == "offline") {
                // The offline path needs the whole clip as one FloatArray; only run it where that fits.
                val t0 = System.currentTimeMillis()
                val all = FloatArray(used.toInt())
                var at = 0
                while (at < all.size) {
                    val n = reader.read(all, all.size - at)
                    if (n <= 0) break
                    at += n
                }
                val readMs = System.currentTimeMillis() - t0
                offlineSteps = diarizer.runFileSteps(all)
                offlineMs = System.currentTimeMillis() - t0 - readMs
                offlinePeakWindow = all.size
                say("$name[$mode]: offline samples=${all.size} steps=${offlineSteps.size} read=${readMs}ms run=${offlineMs}ms")
                reader.reset()
            }

            var streamSteps: List<Step>? = null
            var streamMs = 0L
            var feedMs = 0L
            var peakWindowSamples = 0
            var peakEmbeds = 0
            var emittedSteps = 0
            // A stream-only run must not retain steps, so its speaker runs come from this bounded extractor
            // instead of `runsFromSteps` (which needs every frame at once). `both` runs it too, purely to prove on
            // the same data that the bounded extractor agrees with the reference.
            val extractor = RunExtractor()
            if (mode == "both" || mode == "stream") {
                val buf = FloatArray(window)
                // `both` needs the steps for the parity diff; a stream-only run (the multi-hour memory runs) must
                // not accumulate anything proportional to its length.
                val session = diarizer.openStream(retainSteps = mode == "both")
                val t0 = System.currentTimeMillis()
                val steps = if (mode == "both") mutableListOf<Step>() else null
                var fed = 0L
                while (fed < used) {
                    val n = reader.read(buf, minOf(buf.size.toLong(), used - fed).toInt())
                    if (n <= 0) break
                    val tFeed = System.nanoTime()
                    val out = session.feed(buf, 0, n)
                    feedMs += (System.nanoTime() - tFeed) / 1_000_000L
                    steps?.addAll(out)
                    for (s in out) extractor.feed(s)
                    fed += n
                    if (fed % (window * 60L) < window) {
                        say(
                            "$name[$mode]: fed ${"%.0f".format(fed / 16000.0)}s window=${session.windowSamples} " +
                                "peakWin=${session.peakWindowSamples} pss=${sampler.lastPssKb}kb",
                        )
                    }
                }
                val tail = session.finish()
                steps?.addAll(tail)
                for (s in tail) extractor.feed(s)
                streamMs = System.currentTimeMillis() - t0
                peakWindowSamples = session.peakWindowSamples
                peakEmbeds = session.peakEmbeds
                emittedSteps = session.emittedSteps
                streamSteps = steps
                say(
                    "$name[$mode]: stream steps=$emittedSteps wall=${streamMs}ms peakWinSamples=$peakWindowSamples " +
                        "peakEmbeds=$peakEmbeds",
                )
            }
            reader.close()
            sampler.stopSampling()

            val sec = used / reader.sampleRate.toDouble()
            val offlineRuns = offlineSteps?.let { Diarizer.runsFromSteps(it) }
            val streamRuns = if (mode == "both" || mode == "stream") extractor.finish() else null
            // `both` holds the steps, so the reference merge can be run over them and compared to the bounded
            // extractor: identical output means the stream-mode runs (the only ones a long run can produce) are
            // the same quantity the offline reference produces.
            val refStreamRuns = streamSteps?.let { Diarizer.runsFromSteps(it) }
            val extractorAgrees = refStreamRuns?.let { ref ->
                ref.size == streamRuns!!.size && ref.indices.all { i ->
                    val a = ref[i]
                    val b = streamRuns!![i]
                    a.speaker == b.speaker && a.startFrame == b.startFrame && a.endFrameExclusive == b.endFrameExclusive
                }
            }
            if (extractorAgrees == false) {
                say("bounded extractor disagrees with runsFromSteps: ${refStreamRuns!!.size} vs ${streamRuns!!.size} runs")
            }
            val parity = if (offlineSteps != null && streamSteps != null) {
                compare(offlineSteps, streamSteps, offlineRuns!!, streamRuns!!, ::say)
            } else {
                null
            }
            val json = buildString {
                append("{\n")
                append("  \"name\": ${jsonString(name)},\n")
                append("  \"mode\": ${jsonString(mode)},\n")
                append("  \"config\": ${jsonString(diarizer.configLabel)},\n")
                append("  \"accelerator\": ${jsonString(diarizer.acceleratorLabel)},\n")
                append("  \"fallback\": ${jsonString(diarizer.fallbackReason ?: "none")},\n")
                append("  \"wavSec\": ${"%.3f".format(sec)},\n")
                append("  \"cappedSec\": ${if (maxSec > 0) "%.3f".format(maxSec) else "null"},\n")
                append("  \"fileSec\": ${"%.3f".format(reader.durationSec)},\n")
                append("  \"window\": $window,\n")
                append("  \"loadMs\": $loadMs,\n")
                append("  \"offlineMs\": $offlineMs,\n")
                append("  \"streamMs\": $streamMs,\n")
                append("  \"feedMs\": $feedMs,\n")
                append("  \"rtfOffline\": ${"%.4f".format(offlineMs / 1000.0 / sec)},\n")
                append("  \"rtfStream\": ${"%.4f".format(streamMs / 1000.0 / sec)},\n")
                append("  \"offlineSteps\": ${offlineSteps?.size ?: -1},\n")
                append("  \"streamSteps\": $emittedSteps,\n")
                append("  \"offlineSamples\": $offlinePeakWindow,\n")
                append("  \"peakWindowSamples\": $peakWindowSamples,\n")
                append("  \"peakEmbeds\": $peakEmbeds,\n")
                append("  \"offlineRuns\": ${offlineRuns?.size ?: -1},\n")
                append("  \"offlineRunsMs\": ${runListJson(offlineRuns)},\n")
                append("  \"streamRuns\": ${streamRuns?.size ?: -1},\n")
                append("  \"streamRunsMs\": ${runListJson(streamRuns)},\n")
                append("  \"extractorAgrees\": ${extractorAgrees ?: "null"},\n")
                append(
                    "  \"parity\": " +
                        (parity?.let {
                            "{\"frames\": ${it.frames}, \"maxAbsDiff\": ${it.maxAbsDiff}, " +
                                "\"maxProbDiff\": ${it.maxProbDiff}, \"runsEqual\": ${it.runsEqual}, " +
                                "\"derDelta\": ${it.derDelta}, \"runDelta\": ${it.runDelta}}"
                        } ?: "null") + ",\n",
                )
                append("  \"peakVmHwmKb\": ${sampler.peakVmHwmKb},\n")
                append("  \"peakPssKb\": ${sampler.peakPssKb},\n")
                append("  \"peakHeapKb\": ${sampler.peakHeapKb},\n")
                append("  \"finalPssKb\": ${sampler.lastPssKb},\n")
                append(
                    "  \"trace\": [" +
                        sampler.trace.joinToString(",") { "[${it[0]}, ${it[1]}, ${it[2]}]" } + "],\n",
                )
                append("  \"javaHeapKb\": ${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024},\n")
                append("  \"totalMs\": ${sampler.elapsedMs}\n")
                append("}\n")
            }
            outJson.writeText(json)
            say("$name[$mode]: wrote ${outJson.absolutePath}\n$json")
        } catch (t: Throwable) {
            Log.e(TAG, "$name probe failed", t)
            log.append("FAILED: ").append(t).append('\n')
        } finally {
            File(external, "diarstream-$name-$mode.log").writeText(log.toString())
            stopSelf()
        }
    }

    /** Per-frame logits / probability parity and speaker-run identity between the two paths. */
    private class Parity(
        val frames: Int,
        val maxAbsDiff: Double,
        val maxProbDiff: Double,
        val runsEqual: Boolean,
        val derDelta: Double,
        val runDelta: Int,
    )

    private fun compare(
        offline: List<Step>,
        stream: List<Step>,
        offlineRuns: List<SpeakerRun>,
        streamRuns: List<SpeakerRun>,
        say: (String) -> Unit,
    ): Parity {
        val nOff = offline.sumOf { it.numFrames }
        val nStr = stream.sumOf { it.numFrames }
        val frames = minOf(nOff, nStr)
        var maxAbs = 0.0
        var maxProb = 0.0
        val a = FloatArray(Nemotron3Diarizer.NUM_SPEAKERS)
        val b = FloatArray(Nemotron3Diarizer.NUM_SPEAKERS)
        for (f in 0 until frames) {
            frameLogits(offline, f, a)
            frameLogits(stream, f, b)
            for (s in 0 until Nemotron3Diarizer.NUM_SPEAKERS) {
                val d = abs(a[s].toDouble() - b[s].toDouble())
                if (d > maxAbs) maxAbs = d
                val dp = abs(sigmoid(a[s]) - sigmoid(b[s]))
                if (dp > maxProb) maxProb = dp
            }
        }
        var firstDiff = -1
        for (s in offlineRuns.indices) {
            val o = offlineRuns[s]
            val t = streamRuns.getOrNull(s)
            if (t == null || o.speaker != t.speaker || o.startFrame != t.startFrame || o.endFrameExclusive != t.endFrameExclusive) {
                firstDiff = s
                break
            }
        }
        val equal = offlineRuns.size == streamRuns.size && firstDiff < 0
        if (!equal) {
            say("runs differ at ${if (firstDiff < 0) "size ${offlineRuns.size} vs ${streamRuns.size}" else "index $firstDiff"}")
        }
        return Parity(frames, maxAbs, maxProb, equal, if (equal) 0.0 else Double.NaN, abs(offlineRuns.size - streamRuns.size))
    }

    /** Speaker runs as `[speaker, startMs, endMs]` triples, so a host-side DER can score the streaming path. */
    private fun runListJson(runs: List<SpeakerRun>?): String {
        if (runs == null) return "null"
        val ms = 1000.0 / 100.0
        return runs.joinToString(",", "[", "]") {
            "[${it.speaker}, ${"%.2f".format(it.startFrame * ms)}, ${"%.2f".format(it.endFrameExclusive * ms)}]"
        }
    }

    /**
     * Incremental equivalent of [Diarizer.runsFromSteps] for a stream that cannot retain its steps.
     *
     * `runsFromSteps` needs every frame's probability at once (a `numFrames x 8` array per step, i.e. O(duration));
     * this keeps O(#runs) state instead, which is what lets the 30/60/180 min runs produce speaker runs at all.
     *
     * Same rule: a speaker is active where `sigmoid(logit) > [THRESHOLD]`, and two active runs of one speaker
     * merge when the gap between them is at most [MERGE_GAP_S]. The reference decides that by looking ahead
     * `mergeFrames` from the last active frame; here the equivalent decision is made the moment a frame is
     * `mergeFrames + 1` past the last active frame. Emitted in `runsFromSteps` order (speaker, then start frame).
     */
    private class RunExtractor(
        private val threshold: Float = THRESHOLD,
        private val mergeGapS: Double = MERGE_GAP_S,
    ) {
        private val speakers = Nemotron3Diarizer.NUM_SPEAKERS
        private val mergeFrames = (mergeGapS * MelFrontend.SAMPLE_RATE / MelFrontend.HOP).toInt()
        private val start = IntArray(speakers) { -1 }
        private val lastActive = IntArray(speakers) { -1 }
        private val runs = mutableListOf<SpeakerRun>()

        fun feed(step: Step) {
            for (f in 0 until step.numFrames) {
                val frame = step.firstFrame + f
                val at = f * speakers
                for (sp in 0 until speakers) {
                    // The gap test comes first and applies whether or not this frame is active: `runsFromSteps`
                    // decides at the first inactive frame, looking ahead `mergeFrames`, so an active frame at
                    // `lastActive + mergeFrames + 1` starts a NEW run instead of extending the old one.
                    if (start[sp] >= 0 && frame - lastActive[sp] > mergeFrames) close(sp)
                    if (SpeakerCache.sigmoid(step.logits[at + sp]) > threshold) {
                        if (start[sp] < 0) start[sp] = frame
                        lastActive[sp] = frame
                    }
                }
            }
        }

        private fun close(sp: Int) {
            runs += SpeakerRun(sp, start[sp], lastActive[sp] + 1)
            start[sp] = -1
            lastActive[sp] = -1
        }

        /** Closes the trailing run of every speaker, then returns the runs in `runsFromSteps` order. */
        fun finish(): List<SpeakerRun> {
            for (sp in 0 until speakers) if (start[sp] >= 0) close(sp)
            return runs.sortedWith(compareBy({ it.speaker }, { it.startFrame }))
        }

        companion object {
            /** Must match `Diarizer`'s private defaults; `both` runs cross-check this via `extractorAgrees`. */
            private const val THRESHOLD = 0.5f
            private const val MERGE_GAP_S = 0.3
        }
    }

    private fun frameLogits(steps: List<Step>, frame: Int, out: FloatArray) {
        var base = 0
        for (s in steps) {
            if (frame < base + s.numFrames) {
                val at = (frame - base) * Nemotron3Diarizer.NUM_SPEAKERS
                for (k in 0 until Nemotron3Diarizer.NUM_SPEAKERS) out[k] = s.logits[at + k]
                return
            }
            base += s.numFrames
        }
        for (k in out.indices) out[k] = Float.NaN
    }

    private fun sigmoid(x: Float) = 1.0 / (1.0 + Math.exp(-x.toDouble()))

    private fun jsonString(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    /** Samples VmHWM (peak RSS as the kernel accounts it), PSS and Java heap while the probe runs. */
    private class MemSampler : Thread("mem-sampler") {
        @Volatile private var running = true
        @Volatile var peakVmHwmKb = 0L
            private set
        @Volatile var peakPssKb = 0L
            private set
        @Volatile var peakHeapKb = 0L
            private set
        @Volatile var lastPssKb = 0L
            private set
        private val t0 = System.currentTimeMillis()

        /** `[elapsedSec, pssKb, javaHeapKb]` every few seconds: the evidence that memory stays flat. */
        val trace = java.util.Collections.synchronizedList(mutableListOf<LongArray>())
        private var traceStepMs = 5000L

        val elapsedMs: Long get() = System.currentTimeMillis() - t0

        override fun run() {
            val rt = Runtime.getRuntime()
            var nextTrace = 0L
            while (running) {
                val hwm = vmHwmKb()
                if (hwm > peakVmHwmKb) peakVmHwmKb = hwm
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                lastPssKb = info.totalPss.toLong()
                if (info.totalPss > peakPssKb) peakPssKb = info.totalPss.toLong()
                val heap = (rt.totalMemory() - rt.freeMemory()) / 1024
                if (heap > peakHeapKb) peakHeapKb = heap
                val now = elapsedMs
                if (now >= nextTrace) {
                    nextTrace = now + traceStepMs
                    // Keep the trace bounded: at most ~2000 points, doubling the interval when it fills up.
                    if (trace.size >= 2000) {
                        synchronized(trace) {
                            val slim = mutableListOf<LongArray>()
                            for (i in trace.indices step 2) slim += trace[i]
                            trace.clear()
                            trace.addAll(slim)
                        }
                        traceStepMs *= 2
                    }
                    trace.add(longArrayOf(now / 1000, lastPssKb, heap))
                }
                try {
                    sleep(200)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        fun stopSampling() {
            running = false
            interrupt()
            join(1000)
        }

        /** `VmHWM` of this process; the number the RSS-vs-duration table is built from. */
        private fun vmHwmKb(): Long = try {
            File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("VmHWM:") }
                ?.let { it.substringAfter(":").trim().substringBefore(" ").toLong() } ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Probe", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Note Buddy diar streaming probe")
            .setContentText("Running streaming diarization parity")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "NoteBuddyDiarStream"
        private const val CHANNEL = "note_buddy_probe"
        private const val NOTIFICATION_ID = 4103

        const val EXTRA_WAV = "wav"

        /** `both` | `stream` | `offline`. */
        const val EXTRA_MODE = "mode"

        /** Read window in samples (default 1 s = [WindowedWavReader.WINDOW]). */
        const val EXTRA_WINDOW = "window"

        /** Optional `gpu_fp16|gpu_fp32|gpu_accum|cpu` to pin the diarization configuration. */
        const val EXTRA_DIAR_CONFIG = "diar_config"

        /** Optional prefix length in seconds; `both` compares only this much (the offline path is heap-bound). */
        const val EXTRA_MAX_SEC = "max_sec"

        fun start(context: Context, wav: String, mode: String) {
            val i = Intent(context, DiarStreamProbeService::class.java)
                .putExtra(EXTRA_WAV, wav)
                .putExtra(EXTRA_MODE, mode)
            context.startForegroundService(i)
        }
    }
}
