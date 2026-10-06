package app.notebuddy.core.llm

import app.notebuddy.core.net.Http
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end enrichment over a local HTTP fixture: a real [RemoteLlmBackend] (real OkHttp) pointed at a local
 * server that answers the exact SSE shape the configured provider emits, driven through the full
 * [TranscriptEnricher.enrich] correction plus description flow.
 *
 * The parser unit tests pin individual wire shapes; this test pins the seam the real Pixel hit - the full
 * request prompt, the streamed reply, the returned correction/description contracts and, crucially, that a
 * provider failure produces a sanitized actionable warning while the original transcript survives. It does not
 * claim a live provider result; it proves the client contract against a fixture.
 *
 * The fixture enforces the wire contract the backend is supposed to speak: the path, the streaming flag, the
 * Authorization header, and that plain-text enrichment calls carry no tools. A server that does not see those
 * fails the request, so a regression in the request shape surfaces here rather than on the phone.
 */
class RemoteLlmEnrichmentIntegrationTest {

    private lateinit var server: HttpServer
    private var port = 0
    private val requests = mutableListOf<String>()
    private val hits = AtomicInteger(0)

    /** A fake key recorded so the fixture can assert the Bearer header without holding a real secret. */
    private val fakeKey = "test-key-not-a-secret"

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

    private fun transcript(text: String = "We need teh report by 15:00.") = Transcript(
        text = text,
        words = listOf(Word("teh", 100, 200, 0)),
        segments = listOf(SpeakerSegment(0, 0, 1000, text)),
        speakers = listOf(Speaker(0, "Speaker 1")),
        asrModel = "test", diarizationModel = "test", processingMs = 1,
    )

    private fun settings() = ProcessingSettings(
        chargingOnly = false,
        deleteFromDeviceAfterTransfer = false,
        remoteLlmUrl = "http://127.0.0.1:$port/v1",
        remoteLlmModel = "wbuddy/deepseek-v4.1-flash",
    )

    private fun backend(
        client: okhttp3.OkHttpClient = Http.remoteLlm,
        onCall: ((okhttp3.Call) -> Unit)? = null,
        withKey: Boolean = false,
    ) = RemoteLlmBackend(
        settings(),
        secrets = null,
        client = client,
        onCall = onCall,
        apiKey = if (withKey) ({ fakeKey }) else null,
    )

    /** Two SSE content deltas that fragment the same reply, then stop and DONE: the real streaming shape. */
    private fun fragmentedSse(content: String): String {
        val cut = content.length / 2
        val first = JSONObject.quote(content.substring(0, cut))
        val second = JSONObject.quote(content.substring(cut))
        return "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":$first},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":$second},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n"
    }

    /** Reply by inspecting the user prompt: a correction array, or the description reduction. */
    private fun replyFor(prompt: String): String {
        if (prompt.trimStart().startsWith("[")) {
            val input = JSONArray(prompt)
            val corrections = JSONArray()
            for (i in 0 until input.length()) {
                val row = input.getJSONObject(i)
                corrections.put(
                    JSONObject().put("id", row.getInt("id"))
                        .put("text", row.getString("text").replace("teh", "the")),
                )
            }
            return JSONObject().put("corrections", corrections).put("summary", "Report due at 15:00").toString()
        }
        return """{"title":"Report deadline","tags":["work","planning"],"summary":"Prepare the report by 15:00."}"""
    }

    /**
     * Install an SSE fixture that rejects any request which does not match the expected contract: path
     * `/v1/chat/completions`, `stream:true`, a Bearer `fakeKey`, a two-message system+user body, and, for the
     * plain-text enrichment calls this test drives, no `tools` field. A mismatch answers 421 so the test fails
     * loudly instead of silently succeeding on a wrong request.
     */
    private fun fixture() {
        server.createContext("/") { exchange: HttpExchange ->
            val contractError = contractViolation(exchange)
            if (contractError != null) {
                val bytes = contractError.toByteArray(StandardCharsets.UTF_8)
                exchange.sendResponseHeaders(421, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            hits.incrementAndGet()
            val prompt = userPrompt(exchange)
            synchronized(requests) { requests += prompt }
            val bytes = fragmentedSse(replyFor(prompt)).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    /** Null when the request matches the contract, else a human-readable description of the first violation. */
    private fun contractViolation(exchange: HttpExchange): String? {
        if (exchange.requestURI.path != "/v1/chat/completions") return "path was ${exchange.requestURI.path}"
        val auth = exchange.requestHeaders.getFirst("Authorization")
        if (auth != "Bearer $fakeKey") return "auth was $auth"
        val body = JSONObject(String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8))
        if (!body.optBoolean("stream")) return "stream was not true"
        if (body.has("tools")) return "enrichment call must not offer tools"
        val messages = body.optJSONArray("messages") ?: return "no messages"
        if (messages.length() != 2) return "expected system+user, got ${messages.length()}"
        if (messages.getJSONObject(0).optString("role") != "system") return "first message not system"
        val system = messages.getJSONObject(0).optString("content")
        if (!system.contains("Correct transcription") && !system.contains("Create a content-based title")) {
            return "system prompt did not match the enrichment contract"
        }
        if (messages.getJSONObject(1).optString("role") != "user") return "second message not user"
        return null
    }

    private fun userPrompt(exchange: HttpExchange): String {
        val body = JSONObject(String(exchange.requestBody.readBytes(), StandardCharsets.UTF_8))
        return body.getJSONArray("messages").getJSONObject(1).getString("content")
    }

    @Test
    fun fullCorrectionAndDescriptionContractSucceeds() {
        fixture()
        val result = TranscriptEnricher.enrich(backend(withKey = true), transcript())

        // The two content deltas must have been reassembled by the production streaming path.
        assertEquals("We need the report by 15:00.", result.transcript.text)
        assertEquals("Report deadline", result.title)
        assertEquals(listOf("work", "planning"), result.tags)
        assertEquals("Prepare the report by 15:00.", result.summary)
        assertTrue("a clean run must not warn: ${result.warnings}", result.warnings.isEmpty())
        // Both prompts actually reached the server, in order: correction first, description second.
        assertEquals(2, requests.size)
        assertTrue(requests[0].startsWith("["))
        assertTrue(requests[1].contains("\"previous\""))
    }

    /** The transcript that reached the provider is the raw text, and the reply is applied to it. */
    @Test
    fun correctionPromptCarriesTheRawTurns() {
        fixture()
        TranscriptEnricher.enrich(backend(withKey = true), transcript("teh plan is simple"))
        assertTrue(requests[0].contains("teh plan is simple"))
    }

    /**
     * F10: a deterministic 400 must surface as an actionable, sanitized warning, keep the original text, and
     * stop after one attempt per stage: a deterministic failure is not retried, so the server sees exactly two
     * requests (one correction, one description), never four.
     */
    @Test
    fun http400Code11101FailsClosedWithAnActionableWarningAndNoRetry() {
        server.createContext("/") { exchange: HttpExchange ->
            hits.incrementAndGet()
            val bytes = "{\"error\":{\"code\":11101,\"message\":\"non-stream requests are unsupported\"}}"
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(400, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val original = transcript()
        val result = TranscriptEnricher.enrich(backend(withKey = true), original)

        assertEquals(original.text, result.transcript.text)
        assertNull(result.title)
        assertTrue(result.warnings.isNotEmpty())
        val warning = result.warnings.joinToString(" ")
        assertTrue("warning must name the status: $warning", warning.contains("400"))
        assertTrue("warning must name the provider code: $warning", warning.contains("11101"))
        assertTrue("warning must state the original was kept: $warning", warning.contains("original text retained"))
        assertFalse("provider free text must not be surfaced", warning.contains("non-stream"))
        assertFalse("transcript must never leak into the warning", warning.contains(original.text))
        // A deterministic failure is never retried, so the server sees exactly one request per distinct stage:
        // one correction request and one description request, total two, never four.
        assertEquals(
            "one request per distinct stage and no retry, expected 2 got $hits",
            2,
            hits.get(),
        )
    }

    /** F10: HTTP 200 with an error object must fail closed, not decode to an empty reply. */
    @Test
    fun jsonErrorAtHttp200FailsClosedWithReason() {
        server.createContext("/") { exchange: HttpExchange ->
            hits.incrementAndGet()
            val bytes = "{\"error\":{\"code\":500,\"message\":\"upstream failed\"}}".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val original = transcript()
        val result = TranscriptEnricher.enrich(backend(withKey = true), original)

        assertEquals(original.text, result.transcript.text)
        val warning = result.warnings.joinToString(" ")
        assertTrue(warning.contains("500"))
        assertFalse("provider free text must not be surfaced", warning.contains("upstream failed"))
        assertFalse(warning.contains(original.text))
    }

    /** F10: a stalled server must not hang the note; the bounded client deadline fails the call. */
    @Test
    fun stalledServerHitsTheBoundedDeadline() {
        server.createContext("/") { exchange: HttpExchange ->
            // Send headers so OkHttp receives a response, then never write a body: the read timeout must fire.
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            Thread.sleep(5_000)
        }
        val shortClient = Http.remoteLlm.newBuilder()
            .readTimeout(400, TimeUnit.MILLISECONDS)
            .callTimeout(2, TimeUnit.SECONDS)
            .build()
        val original = transcript()
        val started = System.currentTimeMillis()
        val result = TranscriptEnricher.enrich(backend(shortClient, withKey = true), original)
        val elapsed = System.currentTimeMillis() - started

        assertTrue("must fail within the bounded deadline, took ${elapsed}ms", elapsed < 4_000)
        assertEquals(original.text, result.transcript.text)
        assertTrue("deadline failure must be reported: ${result.warnings}", result.warnings.isNotEmpty())
    }

    /**
     * A caller that cancels the in-flight request must see [CancellationException] (or the note must not be
     * marked enriched). This drives the real production remote call: the `onCall` seam hands the test the live
     * [okhttp3.Call], which is cancelled from another thread while the server stalls. The blocking client
     * translates OkHttp's cancellation IOException, so enrichment must propagate a cancellation rather than
     * record a warning that would mark a note enriched with unchanged text.
     *
     * Limitation: [LlmBackend.complete] is synchronous, so this cooperates via OkHttp's own call cancellation,
     * which is the production-usable mechanism available today; a coroutine-aware suspend seam would need an
     * interface change and is reported as a follow-up, not claimed fixed here.
     */
    @Test
    fun cancellationOfTheRealInFlightRequestPropagates() {
        val arrived = CountDownLatch(1)
        server.createContext("/") { exchange: HttpExchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            arrived.countDown()
            Thread.sleep(5_000) // hold the connection open until the test cancels it
        }
        val captured = java.util.concurrent.atomic.AtomicReference<okhttp3.Call>()
        val canceller = Thread {
            arrived.await(5, TimeUnit.SECONDS)
            captured.get()?.cancel()
        }.apply { isDaemon = true; start() }

        val thrown = try {
            TranscriptEnricher.enrich(
                backend(client = Http.remoteLlm, onCall = { captured.set(it) }, withKey = true),
                transcript(),
            )
            null
        } catch (e: Throwable) {
            e
        } finally {
            canceller.interrupt()
        }

        assertNotNull("a cancelled in-flight request must not return a normal result", thrown)
        assertTrue(
            "cancellation must surface as CancellationException, was $thrown",
            thrown is CancellationException,
        )
    }

    /**
     * F10: a transient transport failure marked retryable is retried exactly once per stage, and the bounded
     * total is what keeps a broken provider from burning the whole note/work budget.
     */
    @Test
    fun transientFailureIsRetriedOncePerStage() {
        // A 503 is retryable; the enricher retries it exactly once per stage.
        server.createContext("/") { exchange: HttpExchange ->
            hits.incrementAndGet()
            val bytes = "{\"error\":{\"code\":\"unavailable\"}}".toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(503, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val result = TranscriptEnricher.enrich(backend(withKey = true), transcript())
        assertTrue(result.warnings.isNotEmpty())
        // Correction stage retries once (2 requests) and description stage once (2 requests) = 4 total.
        assertEquals("retryable failures retry exactly once per stage", 4, hits.get())
    }

    /** With no key source the backend must send no Authorization header; the fixture rejects one if present. */
    @Test
    fun noKeyMeansNoAuthorizationHeader() {
        server.createContext("/") { exchange: HttpExchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            if (auth != null) {
                val bytes = "unexpected Authorization header".toByteArray(StandardCharsets.UTF_8)
                exchange.sendResponseHeaders(421, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            val bytes = fragmentedSse("no-header-ok").toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        // A plain complete with no key source must not add an Authorization header and must still decode.
        val reply = backend().complete(LlmRequest(system = "s", prompt = "p"))
        assertEquals("no-header-ok", reply.text)
    }
}
