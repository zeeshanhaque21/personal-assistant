package app.notebuddy.core

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.notebuddy.core.align.Aligner
import app.notebuddy.core.diar.Diarizer
import app.notebuddy.core.diar.LiteRtEngine
import app.notebuddy.core.diar.MelFrontend
import app.notebuddy.core.diar.SpeakerRun
import app.notebuddy.core.diar.WavReader
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.stt.ChunkedTranscriber
import app.notebuddy.core.stt.SttEngine
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Validation A/C driver: runs the real engine pipeline (WER/DER on Pixel, 5-minute note memory/time)
 * without any UI. The WAV is pushed to the app's external files dir; results are written next to it.
 *
 * Inputs and outputs (relative to `context.getExternalFilesDir("bench")`):
 *   in/<name>.wav   -> out/<name>.txt, out/<name>.rttm, out/<name>.json
 *
 * Models must already be in `filesDir/models` (the app downloads them, or adb push an
 * outer `getExternalFilesDir("models")` copy the repository moves in). This test never downloads.
 */
class PipelineBenchTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()

    /** Models live in the app's internal filesDir by default; a bench run can point `-e models_dir` elsewhere. */
    private val modelsDir: File
        get() = args.getString("models_dir")?.let { File(it) } ?: File(ctx.filesDir, "models")

    /** Run the WAV from `-e input_dir` when set (bench sideload), else the external files dir. */
    private val inputDir: File
        get() = args.getString("input_dir")?.let { File(it) }
            ?: (ctx.getExternalFilesDir("bench") ?: error("no external files dir")).resolve("in")

    /** Parakeet only: validation A WER. */
    @Test
    fun transcribeSample() = runPipeline("pyannote_sample", diarize = false)

    /** Parakeet + Nemotron on the pyannote sample: validation A WER and DER. */
    @Test
    fun fullPipelineSample() = runPipeline("pyannote_sample", diarize = true)

    /** Validation C: the same sample concatenated to about five minutes, chunked through Silero VAD. */
    @Test
    fun fiveMinuteNote() = runPipeline("five_minute", diarize = true, expectMinWords = 700, expectSpanSec = 295.0)

    private fun runPipeline(
        name: String,
        diarize: Boolean,
        expectMinWords: Int = 0,
        expectSpanSec: Double = 0.0,
    ) {
        val root = ctx.getExternalFilesDir("bench") ?: error("no external files dir")
        // The app owns these directories (adb-created ones are not traversable under scoped storage).
        inputDir.mkdirs()
        modelsDir.mkdirs()
        val input = File(inputDir, "$name.wav")
        assertTrue("missing input ${input.absolutePath}", input.isFile)

        val outDir = File(root, "out").apply { mkdirs() }

        // Model readiness: fail loudly rather than silently producing an empty transcript.
        val missing = ModelCatalog.PARAKEET.files.filter { !File(modelsDir, it.name).isFile }
        assertTrue("parakeet models missing: ${missing.map { it.name }}", missing.isEmpty())
        if (diarize) {
            val need = listOf(
                Diarizer.FRONTEND, Diarizer.ENCODER_OFFLINE,
                Diarizer.ASSET_FILTERS, Diarizer.ASSET_HANN, Diarizer.ASSET_SILENCE,
            )
            val miss = need.filter { !File(modelsDir, it).isFile }
            assertTrue("diarization models missing: $miss", miss.isEmpty())
        }

        val wallT0 = System.currentTimeMillis()
        val sampler = PssSampler().also { it.start() }
        val wav = WavReader.read(input)
        val readMs = System.currentTimeMillis() - wallT0
        Log.i(TAG, "$name: ${wav.samples.size} samples @ ${wav.sampleRate} Hz, read ${readMs}ms")

        val sttT0 = System.currentTimeMillis()
        val stt = ChunkedTranscriber.create(ctx.assets, modelsDir)
        val sttLoadMs = System.currentTimeMillis() - sttT0
        val sttResult = try {
            stt.transcribe(wav.samples, wav.sampleRate)
        } finally {
            stt.close()
        }
        val chunks = stt.lastChunkCount
        Log.i(
            TAG,
            "$name: stt load=${sttLoadMs}ms decode=${sttResult.decodeMs}ms words=${sttResult.words.size} chunks=$chunks",
        )

        // Chunking correctness: a long note must not silently lose content, and its timestamps must be monotonic.
        if (expectMinWords > 0) {
            assertTrue("$name produced ${sttResult.words.size} words, expected >= $expectMinWords", sttResult.words.size >= expectMinWords)
            var prev = -1f
            var last = 0f
            for (w in sttResult.words) {
                assertTrue("$name word '${w.text}' start ${w.startSec} < previous end", w.startSec >= prev - 0.05f)
                assertTrue("$name word '${w.text}' end < start", w.endSec >= w.startSec)
                prev = w.endSec
                last = w.endSec
            }
            val first = sttResult.words.firstOrNull()?.startSec ?: 0f
            assertTrue("$name first word starts at $first s, expected near 0", first <= 1.0f)
            assertTrue("$name last word ends at $last s, expected >= $expectSpanSec", last >= expectSpanSec)
        }

        var runs: List<SpeakerRun> = emptyList()
        var accelerator = "none"
        var fallback: String? = null
        var diarLoadMs = 0L
        var diarMs = 0L
        var frameCount = 0
        var diarConfig = "none"
        var diarLogits: String? = null
        var diarMaxProb: Float? = null
        if (diarize) {
            // The instrumentation process cannot load OpenCL, so it cannot exercise the GPU delegate. Pin the CPU
            // here for the DER correctness check; GPU behaviour is measured in the app process via the debug
            // PipelineProbeService (`--ez selfcheck true`, `--es diar_config gpu_fp32`).
            val diarT0 = System.currentTimeMillis()
            val diarizer = Diarizer.create(modelsDir, assets = ctx.assets, cacheDir = ctx.cacheDir, onlyConfig = LiteRtEngine.Config.CPU)
            diarLoadMs = System.currentTimeMillis() - diarT0
            assertTrue("diarizer unavailable", diarizer != null)
            val result = diarizer!!.run(wav.samples)
            diarizer.close()
            runs = result.runs
            accelerator = result.accelerator
            fallback = result.gpuFallbackReason
            diarMs = result.diarizeMs
            frameCount = result.frameCount
            diarConfig = result.configLabel
            diarLogits = result.logitsStats?.toString()
            diarMaxProb = result.logitsStats?.maxProb
            Log.i(
                TAG,
                "$name: diar load=${diarLoadMs}ms run=${diarMs}ms runs=${runs.size} accel=$accelerator " +
                    "cfg=$diarConfig logits=[$diarLogits] fallback=${fallback ?: "none"}",
            )
            // A note with speech must not come back silently unlabelled: the Adreno bug produced 0 runs here.
            assertTrue(
                "$name: ASR produced ${sttResult.words.size} words but diarization produced 0 runs (cfg=$diarConfig logits=[$diarLogits])",
                sttResult.words.isEmpty() || runs.isNotEmpty(),
            )
            assertTrue("$name: logits non-finite ([$diarLogits])", result.logitsStats?.finite != false)
        }

        val words = Aligner.align(sttResult.words, runs)
        val speakers = Aligner.speakers(words)
        val totalMs = System.currentTimeMillis() - wallT0
        sampler.stopSampling()
        val peakPssKb = sampler.peakPssKb
        val peakHeapKb = sampler.peakHeapKb

        File(outDir, "$name.txt").writeText(sttResult.text)
        File(outDir, "$name.rttm").writeText(rttm(name, runs))
        File(outDir, "$name.json").writeText(
            """
            {
              "name": "$name",
              "samples": ${wav.samples.size},
              "sample_rate": ${wav.sampleRate},
              "duration_s": ${wav.samples.size.toDouble() / wav.sampleRate},
              "text": ${jsonString(sttResult.text)},
              "words": ${sttResult.words.size},
              "speakers": ${speakers.size},
              "runs": ${runs.size},
              "frames": $frameCount,
              "accelerator": "$accelerator",
              "diar_config": "$diarConfig",
              "diar_logits": ${if (diarLogits == null) "null" else jsonString(diarLogits!!)},
              "diar_max_prob": ${diarMaxProb ?: "null"},
              "gpu_fallback": ${if (fallback == null) "null" else jsonString(fallback)},
              "read_ms": $readMs,
              "stt_load_ms": $sttLoadMs,
              "stt_decode_ms": ${sttResult.decodeMs},
              "stt_chunks": $chunks,
              "diar_load_ms": $diarLoadMs,
              "diar_run_ms": $diarMs,
              "total_ms": $totalMs,
              "peak_pss_kb": $peakPssKb,
              "peak_heap_kb": $peakHeapKb
            }
            """.trimIndent(),
        )
        Log.i(TAG, "$name: wrote ${outDir.absolutePath}/$name.{txt,rttm,json} total=${totalMs}ms peakPss=${peakPssKb}KB peakHeap=${peakHeapKb}KB")
    }

    /**
     * Samples the process PSS and Java heap every 200 ms on a daemon thread, tracking the peaks, so the
     * five-minute run reports the true high-water mark rather than a single end-of-run reading.
     */
    private class PssSampler : Thread("pss-sampler") {
        @Volatile private var running = true
        @Volatile var peakPssKb = 0L
            private set
        @Volatile var peakHeapKb = 0L
            private set

        override fun run() {
            val rt = Runtime.getRuntime()
            while (running) {
                val info = android.os.Debug.MemoryInfo()
                android.os.Debug.getMemoryInfo(info)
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

    /** RTTM in the same shape bench/score.py reads (one speaker run per line, 10 ms mel frames). */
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

    private companion object {
        const val TAG = "NoteBuddyBench"
    }
}
