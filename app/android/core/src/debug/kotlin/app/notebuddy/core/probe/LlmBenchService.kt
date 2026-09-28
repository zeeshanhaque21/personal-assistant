package app.notebuddy.core.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import app.notebuddy.core.llm.ActionSkill
import app.notebuddy.core.llm.DeviceActionTool
import app.notebuddy.core.llm.LlmRuntime
import com.google.ai.edge.litertlm.tool
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Debug-only probe that benchmarks a `.litertlm` model through the production [LlmRuntime] wrapper, from a
 * normal app process (instrumentation cannot load the GPU accelerators and is scheduled off the big cores).
 *
 * Inputs are files, not extras, so prompts and the eval set can be changed without rebuilding:
 *  - `filesDir/llm/snippets.json` - the tool-calling eval set (pushed from `bench/llm/`).
 *  - `filesDir/llm/prefill_seed.txt` - seed text for the long-prompt prefill runs.
 *  - `filesDir/models/llm/<model>` - the `.litertlm` weights.
 *
 * Trigger (debug manifest declares this service exported):
 *
 *   adb shell am start-foreground-service -n app.notebuddy/app.notebuddy.core.probe.LlmBenchService \
 *     --es model MiniCPM5-2B_int4.litertlm --es backend cpu --es tag minicpm-cpu --ei maxNumTokens 8192
 *
 * `--ei maxOutputToken <n>` bounds a turn. It is not optional in practice: MiniCPM5-2B does not emit EOS
 * after a tool call, so an unbounded turn decodes until the KV cache fills (measured: still running 22 min
 * after the first snippet, 10 snippets pending). `--ei maxSnippets <n>` bounds the eval-set prefix so a run
 * fits a device window.
 *
 * Output lands in `getExternalFilesDir("llm")/<tag>.json` and `<tag>.log`.
 */
class LlmBenchService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val model = intent?.getStringExtra(EXTRA_MODEL) ?: "MiniCPM5-2B_int4.litertlm"
        val backend = intent?.getStringExtra(EXTRA_BACKEND) ?: "cpu"
        val tag = intent?.getStringExtra(EXTRA_TAG) ?: "${File(model).nameWithoutExtension}-$backend"
        val maxNumTokens = intent?.getIntExtra(EXTRA_MAX_TOKENS, 0)?.takeIf { it > 0 }
        val maxOutputToken = intent?.getIntExtra(EXTRA_MAX_OUTPUT, 0)?.takeIf { it > 0 }
        val skipPrefill = intent?.getBooleanExtra(EXTRA_SKIP_PREFILL, false) ?: false
        val skipSnippets = intent?.getBooleanExtra(EXTRA_SKIP_SNIPPETS, false) ?: false
        val maxSnippets = intent?.getIntExtra(EXTRA_MAX_SNIPPETS, 0)?.takeIf { it > 0 }
        Thread({ runBench(model, backend, tag, maxNumTokens, maxOutputToken, skipPrefill, skipSnippets, maxSnippets) }, "llm-bench").start()
        return START_NOT_STICKY
    }

    private fun runBench(
        modelName: String,
        backend: String,
        tag: String,
        maxNumTokens: Int?,
        maxOutputToken: Int?,
        skipPrefill: Boolean,
        skipSnippets: Boolean,
        maxSnippets: Int?,
    ) {
        val outDir = getExternalFilesDir("llm") ?: filesDir
        outDir.mkdirs()
        val log = StringBuilder()
        fun say(line: String) {
            Log.i(TAG, line)
            log.append(line).append('\n')
        }
        val root = JsonObject()
        val nowMillis = System.currentTimeMillis()
        try {
            val modelFile = File(File(filesDir, "models/llm"), modelName)
            say("model=${modelFile.absolutePath} exists=${modelFile.isFile} bytes=${modelFile.length()}")
            say("backend=$backend maxNumTokens=$maxNumTokens maxOutputToken=$maxOutputToken")
            root.addProperty("tag", tag)
            root.addProperty("model", modelName)
            root.addProperty("modelBytes", modelFile.length())
            root.addProperty("backendRequested", backend)
            root.addProperty("maxNumTokens", maxNumTokens ?: -1)
            root.addProperty("nowMillis", nowMillis)
            root.addProperty("now", isoLocal(nowMillis))
            root.addProperty("timezone", TimeZone.getDefault().id)
            root.addProperty("device", "${Build.MODEL} ${Build.SOC_MODEL} sdk=${Build.VERSION.SDK_INT}")
            // The cpuset decides which cores the run got, so it is part of the result: `0-3` is the four
            // little cores (/abnormal, what a background app gets) and `0-7` includes the 2.84 GHz prime.
            // Without this a throttled run and a full-speed run are indistinguishable in the JSON.
            root.addProperty("cpusAllowed", cpuAllowedList())

            val runtime = LlmRuntime.open(modelFile, useGpu = backend.equals("gpu", true), maxNumTokens = maxNumTokens)
            val rssAfterLoadKb = LlmRuntime.peakRssKb()
            runtime.use {
                root.addProperty("initMs", runtime.initMs)
                root.addProperty("backendName", runtime.backendLabel)
                root.addProperty("supportsFunctionCalling", runtime.supportsFunctionCalling)
                root.addProperty("rssAfterLoadKb", rssAfterLoadKb)
                say("initMs=${runtime.initMs} backend=${runtime.backendLabel} tools=${runtime.supportsFunctionCalling}")

                val system = ActionSkill.render(this@LlmBenchService, nowMillis)
                root.addProperty("systemPrompt", system)
                val tools = listOf(tool(DeviceActionTool()))

                // Results are flushed after every snippet. A snippet can take minutes, and a run that is killed
                // (device window, thermal, keyguard) otherwise loses every snippet it already paid for.
                fun flush() {
                    File(outDir, "$tag.json").writeText(GSON.toJson(root))
                    File(outDir, "$tag.log").writeText(log.toString())
                }
                val snippetsArr = JsonArray()
                root.add("snippets", snippetsArr)
                if (!skipSnippets) {
                    runSnippets(runtime, system, tools, maxOutputToken, maxSnippets, snippetsArr, ::flush, ::say)
                }
                if (!skipPrefill) {
                    root.add("prefill", runPrefill(runtime, system, tools, maxOutputToken, ::say))
                    flush()
                }
                root.addProperty("peakRssKb", LlmRuntime.peakRssKb())
            }
            root.addProperty("ok", true)
            say("PEAK_RSS_KB=${root.get("peakRssKb").asLong}")
        } catch (t: Throwable) {
            Log.e(TAG, "bench failed", t)
            root.addProperty("ok", false)
            root.addProperty("error", t.toString())
            say("ERROR: $t")
        }
        File(outDir, "$tag.json").writeText(GSON.toJson(root))
        File(outDir, "$tag.log").writeText(log.toString())
        // The JSON is flushed after every snippet, so its existence no longer means "finished": the driver
        // waits for this marker instead. It is written last, and only when the bench ran to completion.
        File(outDir, "$tag.done").writeText("${System.currentTimeMillis()}\n")
        say("wrote ${File(outDir, "$tag.json").absolutePath}")
        stopSelf()
    }

    /** Runs every snippet in `snippets.json`, each in its own conversation so state cannot leak between them. */
    private fun runSnippets(
        runtime: LlmRuntime,
        system: String,
        tools: List<com.google.ai.edge.litertlm.ToolProvider>,
        maxOutputToken: Int?,
        maxSnippets: Int?,
        arr: JsonArray,
        flush: () -> Unit,
        say: (String) -> Unit,
    ) {
        val file = File(File(filesDir, "llm"), "snippets.json")
        if (!file.isFile) {
            say("no snippets.json at ${file.absolutePath}")
            return
        }
        val spec = JsonParser.parseString(file.readText()).asJsonObject
        val all = spec.getAsJsonArray("snippets")
        // A run is only as long as its slowest snippet, so the count is capped by the caller: one runaway
        // generation must not consume a whole device window with nothing to show for it.
        val snippets = if (maxSnippets == null) all else JsonArray().apply { all.take(maxSnippets).forEach { add(it) } }
        say("running ${snippets.size()} of ${all.size()} snippets")
        var index = 0
        for (element in snippets) {
            index++
            val snippet = element.asJsonObject
            val id = snippet.get("id").asString
            val prompt = snippet.get("transcript").asString
            val row = JsonObject()
            row.addProperty("id", id)
            row.addProperty("prompt", prompt)
            say("snippet $id start ($index/${snippets.size()})")
            val started = System.currentTimeMillis()
            try {
                val result = runtime.run(
                    prompt = prompt,
                    systemInstruction = system,
                    tools = tools,
                    maxOutputToken = maxOutputToken,
                )
                row.addProperty("wallMs", System.currentTimeMillis() - started)
                row.addProperty("text", result.text)
                // Kept so an empty `text` can be attributed: reasoning-channel output is invisible in `text`.
                row.addProperty("thinking", result.thinking.take(2000))
                row.addProperty("ttftMs", result.stats.ttftMs)
                row.addProperty("prefillTokens", result.stats.prefillTokens)
                row.addProperty("decodeTokens", result.stats.decodeTokens)
                row.addProperty("prefillTokPerSec", result.stats.prefillTokPerSec)
                row.addProperty("decodeTokPerSec", result.stats.decodeTokPerSec)
                row.addProperty("peakRssKb", result.stats.peakRssKb)
                val calls = JsonArray()
                for (call in result.toolCalls) {
                    val callJson = JsonObject()
                    callJson.addProperty("name", call.name)
                    callJson.add("arguments", GSON.toJsonTree(call.arguments))
                    calls.add(callJson)
                }
                row.add("toolCalls", calls)
                say("snippet $id done in ${row.get("wallMs").asLong}ms: calls=${result.toolCalls.size} decode=${result.stats.decodeTokPerSec} tok/s")
            } catch (t: Throwable) {
                row.addProperty("error", t.toString())
                say("snippet $id FAILED: $t")
            }
            arr.add(row)
            flush()
        }
    }

    /**
     * Prefill measurements on long transcripts. The seed text is repeated until the word count reaches the
     * target; LiteRT-LM's own `lastPrefillTokenCount` is recorded, so the real token count is measured rather
     * than assumed from the word count.
     */
    private fun runPrefill(
        runtime: LlmRuntime,
        system: String,
        tools: List<com.google.ai.edge.litertlm.ToolProvider>,
        maxOutputToken: Int?,
        say: (String) -> Unit,
    ): JsonArray {
        val arr = JsonArray()
        val seed = File(File(filesDir, "llm"), "prefill_seed.txt").takeIf { it.isFile }?.readText()
        if (seed.isNullOrBlank()) {
            say("no prefill_seed.txt")
            return arr
        }
        val words = seed.trim().split(Regex("\\s+"))
        for (target in listOf(1000, 4000)) {
            val repeats = (target / words.size) + 1
            val body = (1..repeats).joinToString("\n") { words.joinToString(" ") }
            val prompt = "$body\n\nSummarize the conversation above in one sentence."
            val row = JsonObject()
            row.addProperty("targetTokens", target)
            row.addProperty("promptWords", prompt.split(Regex("\\s+")).size)
            val started = System.currentTimeMillis()
            try {
                val result = runtime.run(prompt = prompt, systemInstruction = system, tools = tools, maxOutputToken = maxOutputToken)
                row.addProperty("wallMs", System.currentTimeMillis() - started)
                row.addProperty("ttftMs", result.stats.ttftMs)
                row.addProperty("prefillTokens", result.stats.prefillTokens)
                row.addProperty("decodeTokens", result.stats.decodeTokens)
                row.addProperty("prefillTokPerSec", result.stats.prefillTokPerSec)
                row.addProperty("decodeTokPerSec", result.stats.decodeTokPerSec)
                row.addProperty("kvTokenCount", result.stats.kvTokenCount)
                row.addProperty("peakRssKb", result.stats.peakRssKb)
                row.addProperty("text", result.text.take(400))
                row.addProperty("thinking", result.thinking.take(400))
                say("prefill target=$target actual=${result.stats.prefillTokens} tok ${result.stats.prefillTokPerSec} tok/s ttft=${result.stats.ttftMs}ms")
            } catch (t: Throwable) {
                row.addProperty("error", t.toString())
                say("prefill target=$target FAILED: $t")
            }
            arr.add(row)
        }
        return arr
    }

    private fun isoLocal(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getDefault() }.format(Date(millis))

    /**
     * This process's `Cpus_allowed_list`, e.g. `0-3` (the four 1.78 GHz little cores: what a background app
     * gets, and roughly half the wall-clock throughput) or `0-7` (top-app, includes the 2.84 GHz prime).
     *
     * The cpuset is assigned when the process forks, so it cannot be changed from inside the app: the driver
     * has to resume the activity *before* starting this service. Recording it here is what makes a throttled
     * run self-evident instead of being averaged into the results.
     */
    private fun cpuAllowedList(): String = runCatching {
        java.io.File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("Cpus_allowed_list:") }
            ?.substringAfter(':')
            ?.trim()
            ?: "unknown"
    }.getOrDefault("unknown")

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "LLM bench", NotificationManager.IMPORTANCE_LOW),
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("NoteBuddy LLM bench")
            .setContentText("Benchmarking on-device LLM")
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
        private const val TAG = "LlmBenchService"
        private const val CHANNEL = "note_buddy_llm_bench"
        private const val NOTIFICATION_ID = 4103
        private const val EXTRA_MODEL = "model"
        private const val EXTRA_BACKEND = "backend"
        private const val EXTRA_TAG = "tag"
        private const val EXTRA_MAX_SNIPPETS = "maxSnippets"
        private const val EXTRA_MAX_TOKENS = "maxNumTokens"
        private const val EXTRA_MAX_OUTPUT = "maxOutputToken"
        private const val EXTRA_SKIP_PREFILL = "skipPrefill"
        private const val EXTRA_SKIP_SNIPPETS = "skipSnippets"
        private val GSON = GsonBuilder().serializeNulls().create()
    }
}
