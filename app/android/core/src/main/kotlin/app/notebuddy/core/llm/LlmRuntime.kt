@file:OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)

package app.notebuddy.core.llm

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Capabilities
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.ToolProvider
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.TimeSource

/**
 * Thin wrapper over the LiteRT-LM `Engine`/`Conversation` API for the LLM-actions feature.
 *
 * It exists so the rest of `:core` never touches `com.google.ai.edge.litertlm` directly: the engine is
 * created and torn down in one place, tool calling is always run in "return the call, do not execute it"
 * mode, and every run reports LiteRT-LM's own benchmark counters plus this process's peak RSS.
 *
 * The native runtime is loaded lazily by the bindings themselves ([com.google.ai.edge.litertlm.NativeLibraryLoader]
 * `System.loadLibrary("litertlm_jni")`), and `liblitertlm_jni.so` plus the OpenCL accelerators are placed in
 * `jniLibs` by `core/fetch-libs.sh`.
 */
class LlmRuntime private constructor(
    private val engine: Engine,
    val modelPath: String,
    val backendLabel: String,
    val supportsFunctionCalling: Boolean,
    val initMs: Long,
) : AutoCloseable {

    /**
     * Runs one prompt on a fresh [com.google.ai.edge.litertlm.Conversation] (so snippets cannot leak state
     * into each other) and returns the text plus any tool calls the model asked for.
     *
     * Tool calling is deliberately left to the caller: LiteRT-LM is configured with
     * `automaticToolCalling = false`, so a `run_intent` request comes back as [LlmResult.toolCalls] for
     * scoring instead of being executed.
     *
     * @param enableThinking `false` disables the reasoning channel. It must be passed explicitly: LiteRT-LM's
     *   `ThinkingConfig` defaults to `enableThinking = true` and `conversation.cc` then injects
     *   `enable_thinking = true` into the model's template, so a model whose metadata declares a reasoning
     *   channel (MiniCPM5 `<think>`, Gemma 4 `<|channel>thought`) spends its whole output budget inside that
     *   channel and leaves [LlmResult.text] empty.
     */
    fun run(
        prompt: String,
        systemInstruction: String? = null,
        tools: List<ToolProvider> = emptyList(),
        maxOutputToken: Int? = null,
        temperature: Double = 0.0,
        topK: Int = 1,
        enableThinking: Boolean = false,
    ): LlmResult {
        val config = ConversationConfig(
            systemInstruction = systemInstruction?.let { Contents.of(it) },
            tools = tools,
            samplerConfig = SamplerConfig(topK = topK, topP = 1.0, temperature = temperature),
            automaticToolCalling = false,
            maxOutputToken = maxOutputToken,
            thinkingConfig = ThinkingConfig(enableThinking),
        )
        val rssBefore = peakRssKb()
        val start = TimeSource.Monotonic.markNow()
        engine.createConversation(config).use { conversation ->
            val message: Message = conversation.sendMessage(prompt)
            val elapsedMs = start.elapsedNow().inWholeMilliseconds
            val info = conversation.getBenchmarkInfo()
            return LlmResult(
                text = message.contents.toString(),
                toolCalls = message.toolCalls,
                thinking = message.channels["thought"].orEmpty(),
                stats = LlmStats(
                    totalMs = elapsedMs,
                    ttftMs = (info.timeToFirstTokenInSecond * 1000).toLong(),
                    prefillTokens = info.lastPrefillTokenCount,
                    decodeTokens = info.lastDecodeTokenCount,
                    prefillTokPerSec = info.lastPrefillTokensPerSecond,
                    decodeTokPerSec = info.lastDecodeTokensPerSecond,
                    kvTokenCount = conversation.getTokenCount(),
                    peakRssKb = maxOf(rssBefore, peakRssKb()),
                ),
            )
        }
    }

    override fun close() {
        runCatching { engine.close() }.onFailure { Log.w(TAG, "engine close failed", it) }
    }

    companion object {
        private const val TAG = "LlmRuntime"

        /** CPU thread count that maps to the Snapdragon 855's four "big" cores (1 Gold + 3 Gold). */
        const val BIG_CORE_THREADS = 4

        /**
         * Loads [modelFile] and initializes the engine. Blocking; call from a background dispatcher.
         *
         * @param useGpu `true` selects [Backend.GPU] (OpenCL on this device), `false` the CPU backend.
         */
        fun open(modelFile: File, useGpu: Boolean, maxNumTokens: Int? = null): LlmRuntime {
            // Before the engine exists: a malformed header makes the native loader throw a non-UTF-8 message
            // and JNI's ThrowNew then aborts the process, so the header is checked in Kotlin first.
            LlmModelFile.validate(modelFile)
            // MiniCPM5-2B's metadata declares the generic model type, which has no tool-call parser at all;
            // without this its `run_intent` call comes back as plain text. One idempotent byte, see
            // LlmModelFile.modelTypePatch.
            LlmModelFile.modelTypePatch(modelFile)?.let { (offset, replacement) ->
                RandomAccessFile(modelFile, "rw").use { it.seek(offset); it.write(replacement.toInt()) }
                Log.i(TAG, "model type corrected to minicpm5 at offset $offset in ${modelFile.name}")
            }
            // Read once, at engine creation: without it `Conversation.getBenchmarkInfo()` throws. It is a
            // process-global, so this wrapper is the only place that sets it.
            ExperimentalFlags.enableBenchmark = true
            // Constrained decoding is what makes small models emit a schema-valid tool call; LiteRT-LM
            // reads it when a Conversation is created, so set it here rather than per conversation.
            ExperimentalFlags.enableConversationConstrainedDecoding = true
            // Gemma 4 .litertlm files ship an MTP drafter (`tf_lite_mtp_drafter`); speculative decoding uses it to
            // draft several tokens per step and verify them in one pass, cutting decode time with identical output.
            // Models without a drafter ignore the flag.
            ExperimentalFlags.enableSpeculativeDecoding = true
            // MiniCPM5-2B's bundled template calls `tojson(ensure_ascii=False)`, which LiteRT-LM's minijinja
            // renderer rejects, failing every turn that carries tools. Repair it in memory before the engine
            // reads the model; models whose template is already accepted (Gemma 4 E2B) are left untouched.
            val repairedTemplate = LlmModelFile.promptTemplate(modelFile)
            if (repairedTemplate != null) {
                ExperimentalFlags.overwritePromptTemplate = repairedTemplate
                Log.i(TAG, "repaired prompt template for ${modelFile.name}")
            }
            val backend: Backend = if (useGpu) Backend.GPU() else Backend.CPU(BIG_CORE_THREADS)
            val mark = TimeSource.Monotonic.markNow()
            val engine = Engine(
                EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = backend,
                    maxNumTokens = maxNumTokens,
                    // Keep the compiled-model cache next to the weights, not in the app's cache dir, so a
                    // cache wipe by the system cannot silently change load-time numbers between runs.
                    cacheDir = File(modelFile.parentFile, "litertlm-cache").apply { mkdirs() }.absolutePath,
                ),
            )
            engine.initialize()
            val initMs = mark.elapsedNow().inWholeMilliseconds
            val supportsTools = runCatching { Capabilities(modelFile.absolutePath).use { it.supportsFunctionCalling() } }
                .getOrElse {
                    Log.w(TAG, "capability probe failed", it)
                    false
                }
            Log.i(TAG, "engine ready: ${modelFile.name} backend=$backend initMs=$initMs tools=$supportsTools")
            return LlmRuntime(engine, modelFile.absolutePath, backend.name, supportsTools, initMs)
        }

        /** Peak resident set size of this process in kB, straight from `/proc/self/status` (`VmHWM`). */
        fun peakRssKb(): Long = runCatching {
            RandomAccessFile("/proc/self/status", "r").use { f ->
                generateSequence { f.readLine() }
                    .firstOrNull { it.startsWith("VmHWM:") }
                    ?.filter { it.isDigit() }
                    ?.toLongOrNull() ?: 0L
            }
        }.getOrDefault(0L)
    }
}

/** Text and tool calls from one prompt, plus the counters LiteRT-LM reports for that turn. */
data class LlmResult(
    val text: String,
    val toolCalls: List<ToolCall>,
    /** Content the model emitted inside its reasoning channel, e.g. MiniCPM5's `<think>` block. */
    val thinking: String,
    val stats: LlmStats,
)

/**
 * Per-turn measurements. Prefill/decode rates are LiteRT-LM's own counters; [peakRssKb] is this process's
 * `VmHWM`, which is monotonic, so it is only meaningful as "peak so far" for a process that ran one config.
 */
data class LlmStats(
    val totalMs: Long,
    val ttftMs: Long,
    val prefillTokens: Int,
    val decodeTokens: Int,
    val prefillTokPerSec: Double,
    val decodeTokPerSec: Double,
    val kvTokenCount: Int,
    val peakRssKb: Long,
)
