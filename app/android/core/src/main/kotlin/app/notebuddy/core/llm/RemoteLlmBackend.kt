package app.notebuddy.core.llm

import app.notebuddy.core.net.Http
import app.notebuddy.core.secret.SecretStore
import app.notebuddy.domain.ProcessingSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

/**
 * A remote failure reduced to a message safe to persist and show. The message is built ONLY from a local,
 * fixed vocabulary: an HTTP status, and at most one allowlisted provider error code. It never carries the
 * bearer token, the transcript, the submitted prompt, or any provider-controlled free text, because a
 * provider can echo private data back inside an error `message` or an error `code`.
 *
 * [retryable] is false for deterministic failures (a 4xx, a refusal, a malformed reply): retrying those only
 * repeats the same failure and burns the caller's budget. It is true only for transport/5xx failures where a
 * single bounded retry is genuinely worth it.
 */
internal class RemoteLlmException(
    message: String,
    val retryable: Boolean = false,
) : IllegalStateException(message)

/**
 * The remote backend (plan Q3/Q14): any provider-compatible `/v1/chat/completions` endpoint that accepts the
 * provider-style JSON body with `tools`. URL and model come from [ProcessingSettings]; the bearer token is
 * read from [SecretStore] so it never lands in the settings file.
 *
 * [client] defaults to the bounded-deadline [Http.remoteLlm]; a short-timeout client is injected by the
 * deadline test so a stalled server can be exercised without waiting the production timeout.
 *
 * Failure policy is deliberately closed: only [RemoteLlmException] ever escapes with a message, and that
 * message contains no provider-supplied text. See [Failure] for the fixed vocabulary.
 */
internal class RemoteLlmBackend(
    private val settings: ProcessingSettings,
    private val secrets: SecretStore?,
    private val client: OkHttpClient = Http.remoteLlm,
    /**
     * Optional observation hook for the in-flight call, used by the cancellation test to prove that a real
     * request cancelled in flight surfaces as an interruption/cancellation instead of a correction warning.
     * Production passes nothing, so this adds no behavior. This is the seam a caller (or a future suspend
     * wrapper) needs to cancel a running request: OkHttp's [okhttp3.Call.cancel] makes the blocking [execute]
     * throw immediately on the calling thread.
     */
    private val onCall: ((okhttp3.Call) -> Unit)? = null,
    /**
     * Optional direct source of the bearer token. Production reads it from [secrets]; tests that cannot build
     * the Android-Keystore-backed [SecretStore] on a plain JVM inject the key here instead, which is the only
     * way to prove the Authorization header the phone actually sends. When non-null it wins over [secrets].
     */
    private val apiKey: (() -> String?)? = null,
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
        val token = apiKey?.invoke() ?: secrets?.get(SECRET_KEY)
        token?.takeIf { it.isNotBlank() }?.let { builder.header("Authorization", "Bearer $it") }

        executeCall(client.newCall(builder.build()).also { onCall?.invoke(it) }).use { response ->
            // Bound how much of a misbehaving provider we even read, so a huge or endless body cannot exhaust
            // memory. A real enrichment reply is far below this; only a broken endpoint hits the cap. okio's
            // `request(n)` waits for up to n bytes (or EOF), which bounds the read without the API-33-only
            // `InputStream.readNBytes`.
            val text = response.body?.source()?.let { source ->
                source.request(MAX_BODY_BYTES.toLong())
                source.readUtf8(minOf(source.buffer.size.toLong(), MAX_BODY_BYTES.toLong()))
            }.orEmpty()
            if (!response.isSuccessful) {
                // Status only, plus at most one allowlisted code: the provider's own `message` and any raw body
                // could quote the submitted transcript or a key and must never be surfaced.
                throw fail(Failure.http(response.code, providerCode(text)))
            }
            return decodeReply(text, label)
        }
    }

    /**
     * Run the blocking call and normalise a genuine mid-flight cancellation. OkHttp's [okhttp3.Call.cancel]
     * makes [okhttp3.Call.execute] throw an [java.io.IOException] and sets the call's cancelled flag; Kotlin
     * cooperative cancellation is a [java.util.concurrent.CancellationException]. We translate only the former
     * (gated on [okhttp3.Call.isCanceled]) so a cancelled request is treated as caller-goes-away by
     * [TranscriptEnricher] (which rethrows it) instead of being persisted as a correction warning.
     */
    private fun executeCall(call: okhttp3.Call): okhttp3.Response =
        try {
            call.execute()
        } catch (e: java.io.IOException) {
            // Only a genuinely cancelled call is a caller-goes-away signal. A read/call timeout is an ordinary
            // provider failure and must stay a failure the note reports, not a cancellation, so gate the
            // translation on OkHttp's own cancelled flag rather than on the exception type (a timeout is also an
            // InterruptedIOException).
            if (call.isCanceled()) {
                throw CancellationException("Remote LLM request cancelled").also { it.initCause(e) }
            }
            throw e
        }

    /** Throw a fixed failure with its retryability attached. */
    private fun fail(failure: Failure): RemoteLlmException =
        RemoteLlmException(failure.message, retryable = failure.retryable)

    /** Assemble the provider SSE deltas, including fragmented tool arguments, before returning a reply. */
    internal fun decodeReply(text: String, label: String): LlmReply {
        if (text.trimStart().startsWith("{")) {
            val root = runCatching { JSONObject(text) }
                .getOrElse { throw fail(Failure.INVALID_JSON) }
            // Some gateways return HTTP 200 with an error object and no choices; that is a failure, not an
            // empty successful answer, so it must not decode to a blank reply.
            if (!root.has("choices")) {
                if (root.has("error")) {
                    throw fail(Failure.http(200, providerCodeOf(root)))
                }
                throw fail(Failure.NO_CHOICES)
            }
            val choice = root.getJSONArray("choices").optJSONObject(0)
                ?: throw fail(Failure.NO_CHOICES)
            // "length" is truncation and "content_filter" is a refused completion; both are failures, and
            // treating them as a normal short answer would persist a half note as if it were complete.
            finishReason(choice.opt("finish_reason"))?.let { throw fail(it) }
            val message = choice.optJSONObject("message") ?: JSONObject()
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
        val calls = sortedMapOf<Int, CallBuffer>()
        var finished = false
        for (line in text.lineSequence()) {
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]" || data.isEmpty()) continue
            val chunk = runCatching { JSONObject(data) }
                .getOrElse { throw fail(Failure.INVALID_JSON) }
            // A stream error is fatal even after content has arrived: a partial correction must fail closed so
            // the caller keeps the original text instead of accepting half a correction.
            if (chunk.has("error")) {
                throw fail(Failure.stream(providerCodeOf(chunk)))
            }
            val choices = chunk.optJSONArray("choices") ?: continue
            for (i in 0 until choices.length()) {
                val choice = choices.optJSONObject(i) ?: continue
                if (choice.optInt("index", 0) != 0) continue
                finishReason(choice.opt("finish_reason"))?.let { throw fail(it) }
                if (choice.has("finish_reason") && choice.opt("finish_reason") is String) finished = true
                val delta = choice.optJSONObject("delta") ?: continue
                // A null content fragment is a real delta shape (role-only or tool-only chunks), not an error:
                // only a String is appended, so JSON null and a missing field are both simply skipped.
                (delta.opt("content") as? String)?.let(content::append)
                val fragments = delta.optJSONArray("tool_calls") ?: continue
                for (j in 0 until fragments.length()) {
                    mergeToolCallFragment(calls, fragments.optJSONObject(j) ?: continue)
                }
            }
        }
        // A stream that ended without any finish_reason was truncated or disconnected, even if it carried
        // content; requiring the terminator is what keeps a short note from looking finished.
        if (!finished) throw fail(Failure.INCOMPLETE)
        return LlmReply(content.toString().trim(), calls.values.map { call ->
            if (call.name.isEmpty()) throw fail(Failure.TOOL_CALL_NO_NAME)
            LlmToolCall(call.name.toString(), call.arguments.toString())
        }, label)
    }

    /** One accumulating tool call, keyed by the provider's `index` when it supplies one. */
    private class CallBuffer(val id: String?) {
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    /**
     * Merge one `tool_calls` delta fragment.
     *
     * `index` is optional across provider-compatible servers. A missing index continues the single open call
     * when exactly one is open; when two or more calls are open it is ambiguous which one the fragment belongs
     * to, so the reply fails closed rather than merging two calls' JSON into one argument string. When the
     * provider supplies `id`, fragments are keyed by id and the index is only a fallback.
     */
    private fun mergeToolCallFragment(calls: MutableMap<Int, CallBuffer>, fragment: JSONObject) {
        val id = fragment.opt("id") as? String
        val explicitIndex = if (fragment.has("index")) fragment.optInt("index") else null
        val index: Int = when {
            id != null -> calls.entries.firstOrNull { it.value.id == id }?.key ?: nextIndex(calls)
            explicitIndex != null -> explicitIndex
            calls.size == 1 -> calls.keys.first()
            calls.isEmpty() -> 0
            else -> throw fail(Failure.AMBIGUOUS_TOOL_CALL)
        }
        val function = fragment.optJSONObject("function") ?: return
        val buffer = calls.getOrPut(index) { CallBuffer(id) }
        appendName(buffer, function.opt("name") as? String)
        (function.opt("arguments") as? String)?.let(buffer.arguments::append)
    }

    /** The next call slot for an id-keyed fragment the provider sent without an index. */
    private fun nextIndex(calls: Map<Int, CallBuffer>): Int = (calls.keys.maxOrNull() ?: -1) + 1

    /**
     * Merge a tool-call name fragment.
     *
     * Fragmented streams split a name (`"run_"` then `"intent"`) and must accumulate. Some providers repeat the
     * whole name in every fragment (`"run_intent"` then `"run_intent"`), which must not double. Those two are
     * compatible for a fragment that equals the accumulated name (skip) and for one that shares no boundary
     * with it (append). A fragment that is a proper suffix of the accumulated name (`"fo"` then `"o"`) is
     * genuinely ambiguous between the two, and guessing either way can corrupt the tool name, so it fails
     * closed instead of producing `"fo"` or `"fooo"`.
     */
    private fun appendName(buffer: CallBuffer, name: String?) {
        if (name.isNullOrEmpty()) return
        val acc = buffer.name
        if (acc.isEmpty()) {
            acc.append(name)
            return
        }
        if (acc.toString() == name) return // whole-name repeat
        if (acc.length > name.length && acc.endsWith(name)) {
            throw fail(Failure.AMBIGUOUS_TOOL_NAME)
        }
        acc.append(name)
    }

    /**
     * Fixed, local failure reasons. Any provider-supplied code is allowlisted by [providerCodeOf] before it is
     * ever included, because a provider controls that field and can put private data in it. The provider's
     * free-text `message` is never used at all.
     */
    private class Failure(val message: String, val retryable: Boolean = false) {
        companion object {
            val INVALID_JSON = Failure("Remote LLM reply was not valid JSON")
            val NO_CHOICES = Failure("Remote LLM reply had no choices")
            val INCOMPLETE = Failure("Remote LLM stream ended before completion", retryable = true)
            val TOOL_CALL_NO_NAME = Failure("Remote LLM tool call has no name")
            val AMBIGUOUS_TOOL_CALL = Failure("Remote LLM tool call reassembled ambiguously")
            val AMBIGUOUS_TOOL_NAME = Failure("Remote LLM tool name reassembled ambiguously")
            val TRUNCATED = Failure("Remote LLM output was truncated")
            val CONTENT_FILTERED = Failure("Remote LLM refused to complete this content")
            val STOPPED_EARLY = Failure("Remote LLM stopped before finishing")
            val BODY_TOO_LARGE = Failure("Remote LLM reply exceeded the size limit")

            /**
             * HTTP status plus, when allowlisted, one provider code. Never any provider free text. A 4xx is a
             * client/protocol fault that will repeat exactly, so it is not retryable; a 5xx is.
             */
            fun http(status: Int, code: String?): Failure =
                Failure("Remote LLM HTTP $status${code?.let { " code $it" }.orEmpty()}", retryable = status >= 500)

            /** A mid-stream error event: same shape as an HTTP failure, but from an HTTP 200 stream. */
            fun stream(code: String?): Failure =
                Failure("Remote LLM stream error${code?.let { " code $it" }.orEmpty()}")
        }
    }

    /**
     * Extract an allowlisted code from an error object, or null. The provider controls the `code` field and can
     * put private data in it, so anything that is not a short `[A-Za-z0-9_.-]` token is rejected wholesale and
     * the failure is reported with status only. The provider's free-text `message` is never read here.
     */
    private fun providerCode(body: String): String? =
        runCatching { providerCodeOf(JSONObject(body)) }.getOrNull()

    private fun providerCodeOf(root: JSONObject): String? {
        val error = root.opt("error") ?: return null
        val raw = when (error) {
            is JSONObject -> error.opt("code") ?: error.opt("type")
            else -> null
        } ?: return null
        val text = raw.toString().trim()
        return text.takeIf { PROVIDER_CODE.matches(it) }
    }

    /**
     * Map a finish reason to a fixed local failure, or null for a normal stop. The raw reason is never echoed:
     * a provider controls it and could put private text in it. Only the two reasons the contract expects are
     * accepted; every other value maps to a fixed reason.
     */
    private fun finishReason(reason: Any?): Failure? = when (reason as? String) {
        null, "stop", "tool_calls" -> null
        "length" -> Failure.TRUNCATED
        "content_filter" -> Failure.CONTENT_FILTERED
        else -> Failure.STOPPED_EARLY
    }

    /** the provider function schema for the same single tool the on-device path offers. */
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

        /**
         * Allowlist for a provider-supplied error code. The provider controls this field and can put private
         * data in it, so only a short `[A-Za-z0-9_.-]` token is ever surfaced; anything else is dropped and the
         * failure is reported with the HTTP status alone.
         */
        private val PROVIDER_CODE = Regex("[A-Za-z0-9_.-]{1,40}")

        /** Key name in the encrypted store, written by the settings screen. */
        const val SECRET_KEY = "remoteLlmApiKey"

        /** Ceiling on how much of a reply is read; a real enrichment reply is far smaller. */
        private const val MAX_BODY_BYTES = 1 shl 20 // 1 MiB

        /**
         * A short, safe reason for a failure, for the note's user-visible enrichment warning. A
         * [RemoteLlmException] already carries a self-built message; anything else is reduced to its class name
         * plus a fixed timeout hint, so an arbitrary `Throwable.message` (which can quote the prompt or body)
         * is never surfaced.
         */
        fun describeFailure(e: Throwable): String = when (e) {
            is RemoteLlmException -> e.message ?: "Remote LLM request failed"
            is java.util.concurrent.CancellationException -> "Remote LLM request cancelled"
            // Covers SocketTimeoutException and OkHttp's cancellation IOException: a bounded-deadline failure.
            is java.io.InterruptedIOException -> "Remote LLM timed out or was cancelled"
            else -> e.javaClass.simpleName.ifBlank { "Unknown failure" }
        }

        /**
         * Safe replacement for a raw `Throwable.message` at persistence seams outside this class. The lead
         * owns `ProcessingQueueImpl`; where it currently stores `t.message ?: t.javaClass.simpleName`, call
         * this instead so a provider-controlled or prompt-quoting message cannot reach a persisted warning.
         * Only an already-sanitized [RemoteLlmException] message is passed through; everything else is reduced
         * to a fixed description. It never returns the input string verbatim.
         */
        fun safeFailureReason(t: Throwable): String =
            if (t is RemoteLlmException) t.message ?: "Remote LLM request failed"
            else describeFailure(t)
    }
}
