package app.notebuddy.core.llm

import com.google.ai.edge.litertlm.tool
import com.google.gson.Gson
import java.io.File

/**
 * The on-device backend: [LlmRuntime] (LiteRT-LM) with thinking disabled and the model's tool-call channel
 * decoded by the runtime itself. One engine instance serves every window of a run.
 */
internal class OnDeviceLlmBackend(private val model: File) : LlmBackend {

    private val runtime: LlmRuntime by lazy { LlmRuntime.open(model, useGpu = false) }

    override val label: String get() = "on-device ${model.name}"

    override fun complete(request: LlmRequest): LlmReply {
        val runtime = runtime
        // `Capabilities.supportsFunctionCalling` is a metadata flag that nothing in LiteRT-LM's conversation
        // path reads (bench/llm/RESULTS.md §10: the parser is selected by model type), and both pinned models
        // report it as false. Gating on it would silently disable tool calling on the shipped default, so the
        // tool is always offered when the caller asked for tools.
        val tools = if (request.tools) listOf(tool(DeviceActionTool())) else emptyList()
        val result = runtime.run(
            prompt = request.prompt,
            systemInstruction = request.system,
            tools = tools,
            maxOutputToken = request.maxOutputTokens,
            enableThinking = false,
        )
        return LlmReply(
            text = result.text.trim(),
            toolCalls = result.toolCalls.map { LlmToolCall(it.name, Gson().toJson(it.arguments)) },
            backendLabel = label,
        )
    }
}
