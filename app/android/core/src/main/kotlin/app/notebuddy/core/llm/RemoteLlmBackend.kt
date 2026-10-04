package app.notebuddy.core.llm

import app.notebuddy.core.net.Http
import app.notebuddy.core.secret.SecretStore
import app.notebuddy.domain.ProcessingSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient

internal class RemoteLlmHttpException(status: Int) : IllegalStateException("Remote LLM HTTP $status")

/**
 * The remote backend (plan Q3/Q14): any provider-compatible `/v1/chat/completions` endpoint, i.e. an
 * OpenAI-style JSON body with `tools`. URL and model come from [ProcessingSettings]; the bearer token is
 * read from [SecretStore] so it never lands in the settings file.
 */
internal class RemoteLlmBackend(
    private val settings: ProcessingSettings,
    private val secrets: SecretStore?,
    private val client: OkHttpClient = Http.streaming,
) : LlmBackend {

    override val label: String get() = "remote ${settings.remoteLlmModel}"

    override fun complete(request: LlmRequest): LlmReply = complete(request, null)

    override fun complete(request: LlmRequest, cancellation: Job?): LlmReply {
        cancellation?.ensureActive()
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

        val call = client.newCall(builder.build())
        // A child completes on cancellation immediately, unlike a parent's completion handler which
        // waits for the blocking IO child to finish. Dispose it after this request, never cancel a later call.
        val guard = cancellation?.let { Job(it) }
        val registration = guard?.invokeOnCompletion { if (guard.isCancelled) call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    // Never read an error body: providers can echo the private prompt and bearer token.
                    throw RemoteLlmHttpException(response.code)
                }
                val text = response.body?.byteStream()?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        check(out.size() + n <= 1_048_576) { "Remote LLM response too large" }
                        out.write(buffer, 0, n)
                    }
                    out.toString("UTF-8")
                }.orEmpty()
                cancellation?.ensureActive()
                return decodeReply(text, label)
            }
        } catch (e: Exception) {
            cancellation?.ensureActive()
            if (e is java.util.concurrent.CancellationException) throw e
            if (e is RemoteLlmHttpException) throw e
            throw IllegalStateException("Transcript enrichment unavailable")
        } finally {
            registration?.dispose()
            guard?.complete()
        }
    }

    /** Assemble OpenAI SSE deltas, including fragmented tool arguments, before returning a reply. */
    internal fun decodeReply(text: String, label: String): LlmReply {
        if (text.trimStart().startsWith("{")) {
            val choice = JSONObject(text).getJSONArray("choices").getJSONObject(0)
            check(choice.optString("finish_reason") in setOf("stop", "tool_calls")) { "Remote LLM output incomplete" }
            val message = choice.getJSONObject("message")
            val calls = message.optJSONArray("tool_calls")?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    val call = array.optJSONObject(i) ?: return@mapNotNull null
                    val fn = call.optJSONObject("function") ?: return@mapNotNull null
                    LlmToolCall(fn.optString("name"), fn.optString("arguments"))
                }
            }.orEmpty()
            check(message.isNull("refusal")) { "Remote LLM refused completion" }
            return LlmReply((message.opt("content") as? String).orEmpty().trim(), calls, label)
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
                    check(reason == "stop" || reason == "tool_calls") { "Remote LLM output incomplete" }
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

        fun describeFailure(e: Throwable): String =
            if (e is java.util.concurrent.CancellationException) "Processing cancelled"
            else "Transcript enrichment unavailable"
    }
}
