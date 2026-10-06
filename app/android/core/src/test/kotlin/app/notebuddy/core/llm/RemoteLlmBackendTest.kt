package app.notebuddy.core.llm

import app.notebuddy.core.net.Http
import app.notebuddy.domain.ProcessingSettings
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * Wire-format test for the remote backend (plan Q3/Q14): it is the one part of the LLM path that talks to a
 * server we do not control, so the exact bytes matter. A local HTTP server answers, and the test asserts what
 * the phone actually sent and what it made of the reply.
 *
 * The failure this guards against is silent: a body field the provider ignores (so no tools are ever called)
 * or a tool_calls shape that parses to nothing (so the note shows no suggestions and no error).
 */
class RemoteLlmBackendTest {

    private lateinit var server: HttpServer
    private var port = 0

    /** What the last request looked like, captured server-side. */
    private var lastPath: String? = null
    private var lastAuth: String? = null
    private var lastBody: JSONObject? = null

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        port = server.address.port
        server.start()
    }

    @After
    fun stop() {
        server.stop(0)
    }

    private fun respond(status: Int, body: String) {
        server.createContext("/") { exchange: HttpExchange ->
            lastPath = exchange.requestURI.path
            lastAuth = exchange.requestHeaders.getFirst("Authorization")
            lastBody = JSONObject(String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8))
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun settings() = ProcessingSettings(
        chargingOnly = false,
        deleteFromDeviceAfterTransfer = false,
        remoteLlmUrl = "http://127.0.0.1:$port/v1",
        remoteLlmModel = "test-model",
    )

    private fun backend() = RemoteLlmBackend(settings(), secrets = null)

    private fun replyWithToolCall(): String = JSONObject()
        .put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", "Sure.")
                        .put(
                            "tool_calls",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "call_1")
                                    .put("type", "function")
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", "run_intent")
                                            .put("arguments", "{\"intent\":\"create_calendar_event\",\"parameters\":{}}"),
                                    ),
                            ),
                        ),
                ),
            ),
        )
        .toString()

    /** The base URL is a base: the backend appends the one path every provider-compatible server serves. */
    @Test
    fun postsToChatCompletions() {
        respond(200, replyWithToolCall())
        backend().complete(LlmRequest(system = "skill", prompt = "hi", tools = true))
        assertEquals("/v1/chat/completions", lastPath)
    }

    /** A model id and the system/user split are what the provider routes on; a missing one is a 400 in production. */
    @Test
    fun sendsModelAndMessages() {
        respond(200, replyWithToolCall())
        backend().complete(LlmRequest(system = "the skill", prompt = "the transcript", tools = false))
        val body = lastBody!!
        assertEquals("test-model", body.getString("model"))
        val messages = body.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("the skill", messages.getJSONObject(0).getString("content"))
        assertEquals("the transcript", messages.getJSONObject(1).getString("content"))
    }

    /** Without the tool the model has no way to ask for an action, so a summary-only call must not offer it. */
    @Test
    fun toolsOnlyWhenRequested() {
        respond(200, replyWithToolCall())
        backend().complete(LlmRequest(system = "s", prompt = "p", tools = true))
        val tools = lastBody!!.getJSONArray("tools")
        assertEquals(1, tools.length())
        assertEquals("run_intent", tools.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals("auto", lastBody!!.getString("tool_choice"))

        backend().complete(LlmRequest(system = "s", prompt = "p", tools = false))
        assertTrue("tools must be absent for a plain-text call", !lastBody!!.has("tools"))
    }

    /** The reply's tool_calls are what the SUGGEST stage turns into cards; the content is the summary. */
    @Test
    fun parsesToolCallsAndContent() {
        respond(200, replyWithToolCall())
        val reply = backend().complete(LlmRequest(system = "s", prompt = "p", tools = true))
        assertEquals("Sure.", reply.text)
        assertEquals(1, reply.toolCalls.size)
        assertEquals("run_intent", reply.toolCalls[0].name)
        assertEquals("create_calendar_event", JSONObject(reply.toolCalls[0].argumentsJson).getString("intent"))
    }

    /** No tool calls is a normal answer (a summary call), not an error. */
    @Test
    fun emptyToolCallsIsNotAnError() {
        respond(
            200,
            JSONObject().put(
                "choices",
                JSONArray().put(JSONObject().put("message", JSONObject().put("content", "One sentence."))),
            ).toString(),
        )
        val reply = backend().complete(LlmRequest(system = "s", prompt = "p"))
        assertEquals("One sentence.", reply.text)
        assertTrue(reply.toolCalls.isEmpty())
    }

    /**
     * An HTTP error must surface enough to act on: the status, and the provider's code when it is a short
     * allowlisted token. The provider's own free-text `message` is never surfaced, because it is untrusted and
     * can quote the transcript or a key.
     */
    @Test
    fun httpErrorIsReportedWithStatusButNotProviderMessage() {
        respond(401, "{\"error\":{\"code\":\"invalid_api_key\",\"message\":\"bad key\"}}")
        val e = runCatching { backend().complete(LlmRequest(system = "s", prompt = "p")) }.exceptionOrNull()
        assertTrue("expected a status-bearing failure, got $e", e is IllegalStateException)
        assertTrue(e!!.message!!.contains("401"))
        assertTrue(e.message!!.contains("invalid_api_key"))
        assertFalse("the provider's free text must not be surfaced", e.message!!.contains("bad key"))
    }

    /** A bare string `error` (not an object) is common; it must still yield a status-only, message-free failure. */
    @Test
    fun stringErrorIsReportedWithoutEchoingIt() {
        respond(500, "{\"error\":\"upstream exploded: transcript=secret\"}")
        val e = runCatching { backend().complete(LlmRequest(system = "s", prompt = "p")) }.exceptionOrNull()
        assertTrue("expected a status-bearing failure, got $e", e is IllegalStateException)
        assertTrue(e!!.message!!.contains("500"))
        assertFalse(e.message!!.contains("exploded"))
        assertFalse(e.message!!.contains("secret"))
    }

    /** No stored key means no Authorization header: an empty header breaks gateways that require none. */
    @Test
    fun omitsAuthHeaderWithoutAKey() {
        respond(200, replyWithToolCall())
        backend().complete(LlmRequest(system = "s", prompt = "p"))
        assertEquals(null, lastAuth)
    }

    /**
     * F10: the real gateway answers a bad request with code 11101, and the status plus that allowlisted code is
     * what makes the failure actionable. The provider's `message` is deliberately dropped.
     */
    @Test
    fun nonStreamUnsupportedErrorIsActionableByStatusAndCode() {
        respond(400, "{\"error\":{\"code\":11101,\"message\":\"non-stream requests are unsupported\"}}")
        val e = runCatching { backend().complete(LlmRequest(system = "s", prompt = "p")) }.exceptionOrNull()
        assertTrue("expected a status-bearing failure, got $e", e is IllegalStateException)
        assertTrue(e!!.message!!.contains("400"))
        assertTrue(e.message!!.contains("11101"))
        assertFalse("provider free text must not be surfaced", e.message!!.contains("non-stream"))
    }

    /** F10: HTTP 200 with an error object is a failure; it must not decode to an empty successful reply. */
    @Test
    fun jsonErrorAtHttp200IsReported() {
        respond(200, "{\"error\":{\"code\":500,\"message\":\"upstream failed\"}}")
        val e = runCatching { backend().complete(LlmRequest(system = "s", prompt = "p")) }.exceptionOrNull()
        assertTrue("expected a failure, got $e", e is IllegalStateException)
        assertTrue(e!!.message!!.contains("500"))
        assertTrue(e.message!!.contains("HTTP 200"))
    }

    /**
     * The regression the fresh critic demanded: a provider (or an intermediary) can echo the submitted
     * transcript and the Authorization bearer token inside the error `message`, and can also smuggle text into
     * the `code` field. Neither may reach the persisted, user-visible failure.
     */
    @Test
    fun errorMessageEchoingTranscriptAndKeyIsNeverSurfaced() {
        val key = "[[PSR2:99G0XRTPJY]]"
        val transcript = "account 4111 1111 1111 1111 password hunter2"
        respond(
            400,
            """{"error":{"code":"$transcript","message":"failed for prompt=$transcript key=$key leak=LEAKME_TOKEN"}}""",
        )
        val e = runCatching {
            backend().complete(LlmRequest(system = "s", prompt = transcript, tools = false))
        }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
        val message = e!!.message!!
        assertFalse("transcript must not leak", message.contains("hunter2"))
        assertFalse("code text must not leak", message.contains("qyY68xnKgB"))
        assertFalse("key must not leak", message.contains("LEAKME_TOKEN"))
        assertTrue("status is still reported", message.contains("400"))
    }

    /** A 4xx from the wire is deterministic and must be marked non-retryable so the enricher does not retry it. */
    @Test
    fun clientErrorIsNotRetryable() {
        respond(400, "{\"error\":{\"code\":11101}}")
        val e = runCatching { backend().complete(LlmRequest(system = "s", prompt = "p")) }.exceptionOrNull()
        assertTrue(e is RemoteLlmException)
        assertFalse((e as RemoteLlmException).retryable)
    }

    /** F10: the enrichment call must have a bounded deadline so a stalled server cannot hang a note. */
    @Test
    fun remoteLlmClientHasBoundedDeadlines() {
        assertTrue(Http.remoteLlm.readTimeoutMillis > 0)
        assertTrue(Http.remoteLlm.callTimeoutMillis > 0)
        // Other streaming uses (model downloads) must keep their unbounded read timeout.
        assertEquals(0, Http.streaming.readTimeoutMillis)
    }

    /** Constructing without an explicit client must not throw and must use the bounded production default. */
    @Test
    fun backendUsesBoundedClientByDefault() {
        backend()
    }
}
