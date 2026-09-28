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
import app.notebuddy.core.align.Aligner
import app.notebuddy.core.diar.DiarizationCalibration
import app.notebuddy.core.diar.Diarizer
import app.notebuddy.core.diar.LiteRtEngine
import app.notebuddy.core.diar.MelFrontend
import app.notebuddy.core.diar.SpeakerRun
import app.notebuddy.core.diar.WavReader
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.model.ModelRepositoryImpl
import app.notebuddy.core.queue.DiarizerGuard
import app.notebuddy.core.stt.ChunkedTranscriber
import app.notebuddy.core.stt.SttEngine
import java.io.File

/**
 * Debug-only probe that runs the exact production pipeline (the same `:core` classes the app uses) on a WAV in
 * the app's files dir, from a normal app process, and writes timing JSON plus the transcript and RTTM to the
 * app's external files dir. It exists so validation A/C performance and accelerator selection can be measured
 * outside the instrumentation process (which cannot load OpenCL and is scheduled off the big cores).
 *
 * It is declared `exported="true"` only in the debug source set's manifest so `adb shell` can start it.
 * Trigger with:
 *
 *   adb shell am start-foreground-service -n app.notebuddy/app.notebuddy.core.probe.PipelineProbeService \
 *     --es wav pyannote_sample
 *
 * The WAV is read from `filesDir/probe/<name>.wav`; models are read from `filesDir/models`. Outputs land in
 * `getExternalFilesDir("probe")/<name>.{txt,rttm,json,log}`.
 */
class PipelineProbeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val wavName = intent?.getStringExtra(EXTRA_WAV) ?: "pyannote_sample"
        val configLabel = intent?.getStringExtra(EXTRA_DIAR_CONFIG)
        val selfCheck = intent?.getBooleanExtra(EXTRA_SELFCHECK, false) ?: false
        val guardCheck = intent?.getBooleanExtra(EXTRA_GUARD, false) ?: false
        val repeat = intent?.getIntExtra(EXTRA_REPEAT, 0) ?: 0
        Thread({
            when {
                repeat > 0 -> runRepeat(configLabel, repeat)
                guardCheck -> runGuardCheck(configLabel)
                selfCheck -> runSelfCheck(configLabel)
                else -> runProbe(wavName, configLabel)
            }
        }, "pipeline-probe").start()
        return START_NOT_STICKY
    }

    /**
     * Runs the graph-B self-check for one config (or every config when [configLabel] is null) inside the normal
     * app process, where OpenCL is loadable, and logs the logits statistics. This is the only valid place to
     * compare GPU FP16 / FP32 / ACCUM / CPU: the instrumentation process cannot load OpenCL.
     */
    private fun runSelfCheck(configLabel: String?) {
        val modelsDir = File(filesDir, "models")
        val external = getExternalFilesDir("probe") ?: filesDir
        external.mkdirs()
        val sb = StringBuilder()
        fun say(line: String) {
            Log.i(TAG, line)
            sb.append(line).append('\n')
        }
        val env = com.google.ai.edge.litert.Environment.create()
        val clip = DiarizationCalibration.loadClip(assets)
        if (clip == null) {
            say("selfcheck: calibration clip missing from assets")
            File(external, "selfcheck.log").writeText(sb.toString())
            stopSelf()
            return
        }
        val configs = configLabel?.let { label ->
            LiteRtEngine.Config.entries.filter { it.label == label }
        } ?: LiteRtEngine.Config.entries.toList()
        say("selfcheck: configs=${configs.map { it.label }} clip=${clip.size} samples pid=${android.os.Process.myPid()}")
        for (config in configs) {
            val engine = try {
                LiteRtEngine.create(modelsDir, env, config)
            } catch (t: Throwable) {
                say("selfcheck ${config.label}: LOAD FAILED ${t.javaClass.simpleName}: ${t.message}")
                continue
            }
            try {
                if (engine.acceleratorLabel != config.accelerator.label) {
                    say("selfcheck ${config.label}: fell back at load: ${engine.fallbackReason}")
                    continue
                }
                val filters = floats(File(modelsDir, Diarizer.ASSET_FILTERS))
                val hann = floats(File(modelsDir, Diarizer.ASSET_HANN))
                val silence = floats(File(modelsDir, Diarizer.ASSET_SILENCE))
                val diar = Diarizer.forProbe(engine, filters, hann, silence)
                val probe = DiarizationCalibration.probe(diar, clip)
                say(
                    "selfcheck ${config.label}: passed=${probe.passed} runs=${probe.runs} spread=%.4f %s reason=%s".format(
                        probe.spread, probe.stats, probe.reason ?: "none",
                    ),
                )
            } finally {
                engine.close()
            }
        }
        File(external, "selfcheck.log").writeText(sb.toString())
        stopSelf()
    }

    /**
     * `--ei repeat N` runs [N] back-to-back diarizations on ONE freshly compiled engine for the requested config,
     * recording per-run pass index, logits stats, speaker count and the RTTM. This is the experiment that separates
     * a genuinely broken precision path from a first-run-after-compile hazard: a config that fails only on pass 0
     * (and never again) is a synchronization problem, not a numeric one.
     *
     * Each launch of the service is one fresh process, so the caller can also compare pass 0 across processes.
     */
    private fun runRepeat(configLabel: String?, count: Int) {
        val modelsDir = File(filesDir, "models")
        val external = getExternalFilesDir("probe") ?: filesDir
        external.mkdirs()
        val sb = StringBuilder()
        fun say(line: String) {
            Log.i(TAG, line)
            sb.append(line).append('\n')
        }
        val config = LiteRtEngine.Config.entries.firstOrNull { it.label == configLabel } ?: LiteRtEngine.Config.GPU_FP32
        val input = File(File(filesDir, "probe"), "pyannote_sample.wav")
        val wav = WavReader.read(input)
        say("repeat: cfg=${config.label} count=$count pid=${android.os.Process.myPid()} samples=${wav.samples.size}")

        val env = com.google.ai.edge.litert.Environment.create()
        val engine = try {
            LiteRtEngine.create(modelsDir, env, config)
        } catch (t: Throwable) {
            say("repeat: LOAD FAILED ${t.javaClass.simpleName}: ${t.message}")
            File(external, "repeat.log").writeText(sb.toString())
            stopSelf()
            return
        }
        say("repeat: compiled cfg=${engine.configLabel} accel=${engine.acceleratorLabel} fallback=${engine.fallbackReason ?: "none"}")
        try {
            val filters = floats(File(modelsDir, Diarizer.ASSET_FILTERS))
            val hann = floats(File(modelsDir, Diarizer.ASSET_HANN))
            val silence = floats(File(modelsDir, Diarizer.ASSET_SILENCE))
            val diar = Diarizer.forProbe(engine, filters, hann, silence)
            // Header matches the CSV parsed on the host.
            say("pass,cfg,runs,speakers,maxProb,nan,inf,validSpread")
            for (pass in 0 until count) {
                val r = try {
                    diar.run(wav.samples)
                } catch (t: Throwable) {
                    say("$pass,${config.label},ERROR,,,,,,${t.javaClass.simpleName}:${t.message}")
                    continue
                }
                val st = r.logitsStats
                val speakers = r.runs.map { it.speaker }.distinct().size
                say(
                    "$pass,${config.label},${r.runs.size},$speakers," +
                        "${"%.4f".format(st?.maxProb ?: -1f)},${st?.nanCount ?: -1},${st?.infCount ?: -1}," +
                        "${st?.let { it.max > it.min } ?: false}",
                )
                // Keep the RTTM of every pass so DER can be scored per pass on the host.
                File(external, "repeat_${config.label}_pass$pass.rttm").writeText(rttm("sample", r.runs))
            }
        } finally {
            engine.close()
        }
        File(external, "repeat.log").writeText(sb.toString())
        stopSelf()
    }

    /** `--ez guard true` runs diarization through the production [DiarizerGuard] instead of a raw diarizer. */
    private fun runGuardCheck(configLabel: String?) {
        val modelsDir = File(filesDir, "models")
        val external = getExternalFilesDir("probe") ?: filesDir
        external.mkdirs()
        val sb = StringBuilder()
        fun say(line: String) {
            Log.i(TAG, line)
            sb.append(line).append('\n')
        }
        val input = File(File(filesDir, "probe"), "pyannote_sample.wav")
        val wav = WavReader.read(input)
        val pinned = configLabel?.let { label -> LiteRtEngine.Config.entries.firstOrNull { it.label == label } }
        say("guard: pinned=${pinned?.label ?: "calibrated"} pid=${android.os.Process.myPid()}")

        // Drive the real guard. To force the failure path without a broken device, pin the first attempt to the
        // requested config; the guard must detect the bad result and move itself to a safer one.
        val guard = DiarizerGuard(
            applicationContext,
            ModelRepositoryImpl(modelsDir, devModelDir = null, scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)),
        )
        if (pinned != null) guard.startAtForProbe(pinned)
        val guarded = guard.run(wav.samples, expectSpeakers = true)
        say(
            "guard: config=${guarded.configLabel} accel=${guarded.accelerator} " +
                "runs=${guarded.result?.runs?.size} retry=${guarded.retryReason ?: "none"} " +
                "label=${guarded.diarizationModelLabel} logits=[${guarded.result?.logitsStats}]",
        )
        guard.close()
        File(external, "guard.log").writeText(sb.toString())
        stopSelf()
    }

    private fun runProbe(name: String, configLabel: String?) {
        val log = StringBuilder()
        fun say(line: String) {
            Log.i(TAG, line)
            synchronized(log) { log.append(line).append('\n') }
        }
        val external = getExternalFilesDir("probe") ?: filesDir
        external.mkdirs()
        val outJson = File(external, "$name.json")
        val sampler = PssSampler().also { it.start() }
        var failed = false
        try {
            val modelsDir = File(filesDir, "models")
            val input = File(File(filesDir, "probe"), "$name.wav")
            check(input.isFile) { "missing input ${input.absolutePath}" }

            val missing = ModelCatalog.PARAKEET.files.filter { !File(modelsDir, it.name).isFile }
            check(missing.isEmpty()) { "parakeet models missing: ${missing.map { it.name }}" }
            check(File(modelsDir, ChunkedTranscriber.VAD_FILE).isFile) { "VAD model missing" }
            val needDiar = listOf(
                Diarizer.FRONTEND, Diarizer.ENCODER_OFFLINE,
                Diarizer.ASSET_FILTERS, Diarizer.ASSET_HANN, Diarizer.ASSET_SILENCE,
            )
            val missDiar = needDiar.filter { !File(modelsDir, it).isFile }
            check(missDiar.isEmpty()) { "diarization models missing: $missDiar" }

            val wallT0 = System.currentTimeMillis()
            val wav = WavReader.read(input)
            val readMs = System.currentTimeMillis() - wallT0
            say("$name: ${wav.samples.size} samples @ ${wav.sampleRate} Hz, read ${readMs}ms, pid=${android.os.Process.myPid()}")

            val sttT0 = System.currentTimeMillis()
            val stt = ChunkedTranscriber.create(assets, modelsDir)
            val sttLoadMs = System.currentTimeMillis() - sttT0
            val sttResult = try {
                stt.transcribe(wav.samples, wav.sampleRate)
            } finally {
                stt.close()
            }
            val chunkWords = stt.lastChunkWords
            val chunkStarts = stt.lastChunkStartsSec
            say(
                "$name: stt load=${sttLoadMs}ms decode=${sttResult.decodeMs}ms words=${sttResult.words.size} " +
                    "chunks=${stt.lastChunkCount} per_chunk=$chunkWords starts=$chunkStarts " +
                    "retries=${stt.lastChunkRetries} retry_total=${stt.lastRetryCount}",
            )

            val diarT0 = System.currentTimeMillis()
            val pinned = configLabel?.let { label ->
                LiteRtEngine.Config.entries.firstOrNull { it.label == label }
            }
            val diarizer = Diarizer.create(modelsDir, assets = assets, cacheDir = cacheDir, onlyConfig = pinned)
            val diarLoadMs = System.currentTimeMillis() - diarT0
            checkNotNull(diarizer) { "diarizer unavailable" }
            val result = diarizer.run(wav.samples)
            diarizer.close()
            say(
                "$name: diar load=${diarLoadMs}ms run=${result.diarizeMs}ms runs=${result.runs.size} " +
                    "cfg=${result.configLabel} accel=${result.accelerator} " +
                    "fallback=${result.gpuFallbackReason ?: "none"} logits=[${result.logitsStats}]",
            )

            val words = Aligner.align(sttResult.words, result.runs)
            val speakers = Aligner.speakers(words)
            val totalMs = System.currentTimeMillis() - wallT0
            sampler.stopSampling()

            File(external, "$name.txt").writeText(sttResult.text)
            File(external, "$name.rttm").writeText(rttm(name, result.runs))
            // Note-format transcript (the same shape `NoteStore` persists) so bench scorers can read the
            // pipeline's speaker-attributed output without re-deriving it from the RTTM.
            val segments = Aligner.segments(words)
            File(external, "$name.transcript.json").writeText(
                buildString {
                    append("{\n  \"text\": ").append(jsonString(sttResult.text)).append(",\n")
                    append("  \"speakers\": [")
                    append(speakers.joinToString(", ") { "{\"id\": ${it.id}, \"label\": ${jsonString(it.label)}}" })
                    append("],\n  \"segments\": [\n")
                    append(
                        segments.joinToString(",\n") {
                            "    {\"speakerId\": ${it.speakerId}, \"startMs\": ${it.startMs}, " +
                                "\"endMs\": ${it.endMs}, \"text\": ${jsonString(it.text)}}"
                        },
                    )
                    append("\n  ]\n}\n")
                },
            )
            outJson.writeText(
                """
                {
                  "name": "$name",
                  "pid": ${android.os.Process.myPid()},
                  "samples": ${wav.samples.size},
                  "sample_rate": ${wav.sampleRate},
                  "duration_s": ${wav.samples.size.toDouble() / wav.sampleRate},
                  "text": ${jsonString(sttResult.text)},
                  "words": ${sttResult.words.size},
                  "speakers": ${speakers.size},
                  "runs": ${result.runs.size},
                  "frames": ${result.frameCount},
                  "accelerator": "${result.accelerator}",
                  "diar_config": "${result.configLabel}",
                  "diar_logits": ${result.logitsStats?.let { jsonString(it.toString()) } ?: "null"},
                  "diar_max_prob": ${result.logitsStats?.maxProb ?: "null"},
                  "gpu_fallback": ${if (result.gpuFallbackReason == null) "null" else jsonString(result.gpuFallbackReason)},
                  "read_ms": $readMs,
                  "stt_load_ms": $sttLoadMs,
                  "stt_decode_ms": ${sttResult.decodeMs},
                  "stt_chunks": ${stt.lastChunkCount},
                  "stt_chunk_words": ${chunkWords},
                  "stt_chunk_starts_sec": ${chunkStarts},
                  "diar_load_ms": $diarLoadMs,
                  "diar_run_ms": ${result.diarizeMs},
                  "total_ms": $totalMs,
                  "peak_pss_kb": ${sampler.peakPssKb},
                  "peak_heap_kb": ${sampler.peakHeapKb}
                }
                """.trimIndent(),
            )
            say("$name: wrote ${outJson.absolutePath} total=${totalMs}ms peakPss=${sampler.peakPssKb}KB heap=${sampler.peakHeapKb}KB")
        } catch (t: Throwable) {
            failed = true
            say("$name: FAILED ${t.javaClass.name}: ${t.message}")
            sampler.stopSampling()
        } finally {
            val external2 = getExternalFilesDir("probe") ?: filesDir
            File(external2, "$name.log").writeText(log.toString())
            stopSelf()
        }
        if (failed) Log.e(TAG, "$name probe failed, see ${File(external, "$name.log")}")
    }

    /** Little-endian float32 dump reader, matching the frontend asset format. */
    private fun floats(file: File): FloatArray {
        val bytes = file.readBytes()
        val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { bb.getFloat(it * 4) }
    }

    private fun rttm(name: String, runs: List<SpeakerRun>): String {
        val frameS = MelFrontend.HOP.toDouble() / MelFrontend.SAMPLE_RATE
        val sb = StringBuilder()
        for (r in runs.sortedWith(compareBy({ it.startFrame }, { it.speaker }))) {
            val startS = r.startFrame * frameS
            val durS = (r.endFrameExclusive - r.startFrame) * frameS
            if (durS <= 0.0) continue
            sb.append("SPEAKER %s 1 %.3f %.3f <NA> <NA> speaker%d <NA> <NA>%n".format(name, startS, durS, r.speaker))
        }
        return sb.toString()
    }

    private fun jsonString(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private class PssSampler : Thread("pss-sampler") {
        @Volatile private var running = true
        @Volatile var peakPssKb = 0L
            private set
        @Volatile var peakHeapKb = 0L
            private set

        override fun run() {
            val rt = Runtime.getRuntime()
            while (running) {
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                if (info.totalPss > peakPssKb) peakPssKb = info.totalPss.toLong()
                val heap = (rt.totalMemory() - rt.freeMemory()) / 1024
                if (heap > peakHeapKb) peakHeapKb = heap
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
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Probe", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Note Buddy probe")
            .setContentText("Running pipeline probe")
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
        private const val TAG = "NoteBuddyProbe"
        private const val CHANNEL = "note_buddy_probe"
        private const val NOTIFICATION_ID = 4102
        const val EXTRA_WAV = "wav"

        /** Optional `--es diar_config gpu_fp16|gpu_fp32|gpu_accum|cpu` to pin the diarization configuration. */
        const val EXTRA_DIAR_CONFIG = "diar_config"

        /** `--ez selfcheck true` runs only the graph-B self-check (no STT/diarization) in the app process. */
        const val EXTRA_SELFCHECK = "selfcheck"

        /** `--ez guard true` runs diarization through the production DiarizerGuard to exercise its retry path. */
        const val EXTRA_GUARD = "guard"

        /** `--ei repeat N` runs N back-to-back diarizations on one engine for the requested config. */
        const val EXTRA_REPEAT = "repeat"

        fun start(context: Context, wav: String) {
            val i = Intent(context, PipelineProbeService::class.java).putExtra(EXTRA_WAV, wav)
            context.startForegroundService(i)
        }
    }
}
