package app.notebuddy.core.llm

import app.notebuddy.core.net.Http
import app.notebuddy.core.secret.SecretStore
import app.notebuddy.domain.ProcessingSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The remote backend (plan Q3/Q14): any provider-compatible `/v1/chat/completions` endpoint, i.e. an
 * OpenAI-style JSON body with `tools`. URL and model come from [ProcessingSettings]; the bearer token is
 * read from [SecretStore] so it never lands in the settings file.
 */
internal class RemoteLlmBackend(
    private val settings: ProcessingSettings,
    private val secrets: SecretStore?,
) : LlmBackend {

    override val label: String get() = "remote ${settings.remoteLlmModel}"

    override fun complete(request: LlmRequest): LlmReply {
        val url = settings.remoteLlmUrl.trimEnd('/') + "/chat/completions"
        val body = JSONObject()
            .put("model", settings.remoteLlmModel)
            .put("stream", true)
            .put("temperature", 0)
            .put("max_tokens", request.maxOutputTokens)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", request.system))
                    .put(JSONObject().put("role", "user").put("content", request.prompt)),
            )
        if (request.tools) {
            body.put("tools", JSONArray().put(runIntentTool()))
            body.put("tool_choice", "auto")
        }
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
        secrets?.get(SECRET_KEY)?.takeIf { it.isNotBlank() }
            ?.let { builder.header("Authorization", "Bearer $it") }

        Http.streaming.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("remote LLM HTTP ${response.code}: ${text.take(200)}")
            }
            return decodeReply(text, label)
        }
    }

    /** Assemble OpenAI SSE deltas, including fragmented tool arguments, before returning a reply. */
    internal fun decodeReply(text: String, label: String): LlmReply {
        if (text.trimStart().startsWith("{")) {
            val choice = JSONObject(text).getJSONArray("choices").getJSONObject(0)
            check(choice.optString("finish_reason") != "length") { "Remote LLM output was truncated" }
            val message = choice.getJSONObject("message")
            val calls = message.optJSONArray("tool_calls")?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    val call = array.optJSONObject(i) ?: return@mapNotNull null
                    val fn = call.optJSONObject("function") ?: return@mapNotNull null
                    LlmToolCall(fn.optString("name"), fn.optString("arguments"))
                }
            }.orEmpty()
            return LlmReply(message.optString("content").trim(), calls, label)
        }
        val content = StringBuilder()
        val calls = sortedMapOf<Int, Pair<StringBuilder, StringBuilder>>()
        var finished = false
        for (line in text.lineSequence()) {
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]" || data.isEmpty()) continue
            val chunk = JSONObject(data)
            check(!chunk.has("error")) { "Remote LLM stream failed" }
            val choices = chunk.optJSONArray("choices") ?: continue
            for (i in 0 until choices.length()) {
                val choice = choices.getJSONObject(i)
                if (choice.optInt("index", 0) != 0) continue
                val reason = choice.opt("finish_reason") as? String
                if (reason != null) {
                    check(reason == "stop" || reason == "tool_calls") { "Remote LLM output incomplete: $reason" }
                    finished = true
                }
                val delta = choice.optJSONObject("delta") ?: continue
                (delta.opt("content") as? String)?.let(content::append)
                val fragments = delta.optJSONArray("tool_calls") ?: continue
                for (j in 0 until fragments.length()) {
                    val fragment = fragments.getJSONObject(j)
                    val index = fragment.getInt("index")
                    val function = fragment.optJSONObject("function") ?: continue
                    val buffers = calls.getOrPut(index) { StringBuilder() to StringBuilder() }
                    (function.opt("name") as? String)?.let(buffers.first::append)
                    (function.opt("arguments") as? String)?.let(buffers.second::append)
                }
            }
        }
        check(finished) { "Remote LLM stream ended before completion" }
        return LlmReply(content.toString().trim(), calls.values.map { (name, arguments) ->
            check(name.isNotEmpty()) { "Remote LLM tool call has no name" }
            LlmToolCall(name.toString(), arguments.toString())
        }, label)
    }

    /** OpenAI function schema for the same single tool the on-device path offers. */
    private fun runIntentTool(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", "run_intent")
                .put("description", "Run an Android intent. It is used to interact with the app to perform certain actions.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("intent", JSONObject().put("type", "string").put("description", "The intent to run."))
                                .put(
                                    "parameters",
                                    JSONObject().put("type", "string")
                                        .put("description", "A JSON string containing the parameter values required for the intent."),
                                ),
                        )
                        .put("required", JSONArray().put("intent").put("parameters")),
                ),
        )

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** Key name in the encrypted store, written by the settings screen. */
        const val SECRET_KEY = "remoteLlmApiKey"

        fun describeFailure(e: Throwable): String = e.message ?: e.javaClass.simpleName
    }
}
