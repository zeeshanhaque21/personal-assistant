package app.notebuddy.core.llm

import app.notebuddy.domain.ProcessingSettings
import org.junit.Assert.*
import org.junit.Test

class RemoteLlmStreamingTest {
    private val backend = RemoteLlmBackend(ProcessingSettings(chargingOnly = false, deleteFromDeviceAfterTransfer = false), null)
    private fun chunk(delta: String, finish: String = "null") =
        "data: {\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":$finish}]}\n\n"

    @Test fun assemblesContentAndIgnoresUsageAndDone() {
        val stream = ": keepalive\n\n" + chunk("{\"content\":\"Hello \"}") +
            chunk("{\"content\":\"世界\"}") + chunk("{}", "\"stop\"") +
            "data: {\"choices\":[],\"usage\":{}}\n\ndata: [DONE]\n\n"
        val reply = backend.decodeReply(stream, "test")
        assertEquals("Hello 世界", reply.text)
        assertTrue(reply.toolCalls.isEmpty())
    }

    @Test fun assemblesFragmentedToolArgumentsInIndexOrder() {
        val stream = chunk("""{"tool_calls":[{"index":0,"function":{"name":"run_intent","arguments":"{\"intent\":"}}]}""") +
            chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"\"test\"}"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        val reply = backend.decodeReply(stream, "test")
        assertEquals("run_intent", reply.toolCalls.single().name)
        assertEquals("{\"intent\":\"test\"}", reply.toolCalls.single().argumentsJson)
    }

    @Test fun truncatedAndDisconnectedResponsesFailClosed() {
        for (stream in listOf(chunk("{\"content\":\"partial\"}") + "data: [DONE]\n",
            chunk("{}", "\"length\""), "data: {\"error\":{\"message\":\"failed\"}}\n")) {
            assertThrows(IllegalStateException::class.java) { backend.decodeReply(stream, "test") }
        }
    }

    @Test fun compatibleJsonResponseStillWorks() {
        val reply = backend.decodeReply("""{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}""", "test")
        assertEquals("ok", reply.text)
    }

    /** F10: a provider that omits `index` on every fragment of the one open call must still assemble it. */
    @Test fun missingToolCallIndexContinuesTheSingleOpenCall() {
        val stream = chunk("""{"tool_calls":[{"function":{"name":"run_intent","arguments":"{\"intent\":"}}]}""") +
            chunk("""{"tool_calls":[{"function":{"arguments":"\"test\"}"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        val reply = backend.decodeReply(stream, "test")
        assertEquals("run_intent", reply.toolCalls.single().name)
        assertEquals("{\"intent\":\"test\"}", reply.toolCalls.single().argumentsJson)
    }

    /**
     * F10: with no `index` and no `id`, a fragment cannot be attributed once two calls are open. Silently
     * continuing "the last call" would splice the second call's JSON into the first call's argument string, so
     * this must fail closed instead.
     */
    @Test fun missingIndexWithTwoOpenCallsFailsClosed() {
        val stream = chunk("""{"tool_calls":[{"index":0,"function":{"name":"run_intent","arguments":"{}"}}]}""") +
            chunk("""{"tool_calls":[{"index":1,"function":{"name":"run_intent","arguments":"{}"}}]}""") +
            chunk("""{"tool_calls":[{"function":{"arguments":"{}"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        assertThrows(IllegalStateException::class.java) { backend.decodeReply(stream, "test") }
    }

    /** F10: when the provider supplies `id`, fragments key on it, so two calls interleave without ambiguity. */
    @Test fun idKeyedFragmentsInterleaveWithoutIndex() {
        val stream = chunk("""{"tool_calls":[{"id":"a","function":{"name":"run_intent","arguments":"{}"}}]}""") +
            chunk("""{"tool_calls":[{"id":"b","function":{"name":"run_intent","arguments":"{}"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        val reply = backend.decodeReply(stream, "test")
        assertEquals(2, reply.toolCalls.size)
    }

    /** A provider that repeats the whole function name in each fragment must not produce a doubled name. */
    @Test fun repeatedWholeFunctionNameIsNotDuplicated() {
        val stream = chunk("""{"tool_calls":[{"index":0,"function":{"name":"run_intent","arguments":"{\"intent\":"}}]}""") +
            chunk("""{"tool_calls":[{"index":0,"function":{"name":"run_intent","arguments":"\"test\"}"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        val reply = backend.decodeReply(stream, "test")
        assertEquals("run_intent", reply.toolCalls.single().name)
    }

    /** Genuine fragmentation mid-name must accumulate: "run_" then "intent" is one call named "run_intent". */
    @Test fun fragmentedFunctionNameAccumulates() {
        val stream = chunk("""{"tool_calls":[{"index":0,"function":{"name":"run_","arguments":"{}"}}]}""") +
            chunk("""{"tool_calls":[{"index":0,"function":{"name":"intent"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        val reply = backend.decodeReply(stream, "test")
        assertEquals("run_intent", reply.toolCalls.single().name)
    }

    /**
     * `"fo"` then `"o"` is genuinely ambiguous: it is either two fragments of `"foo"` or a `"fo"` fragment
     * followed by a repeat fragment. The old `endsWith` rule skipped it and silently produced `"fo"`; guessing
     * either way can corrupt the tool name, so it must fail closed instead of trusting a boundary heuristic.
     */
    @Test fun ambiguousNameSuffixFailsClosedInsteadOfCorrupting() {
        val stream = chunk("""{"tool_calls":[{"index":0,"function":{"name":"fo","arguments":"{}"}}]}""") +
            chunk("""{"tool_calls":[{"index":0,"function":{"name":"o"}}]}""") +
            chunk("{}", "\"tool_calls\"")
        assertThrows(IllegalStateException::class.java) { backend.decodeReply(stream, "test") }
    }

    /** F10: HTTP 200 carrying an error object instead of choices is a failure, not an empty reply. */
    @Test fun jsonErrorAtHttp200FailsClosed() {
        val e = assertThrows(IllegalStateException::class.java) {
            backend.decodeReply("""{"error":{"code":11101,"message":"non-stream requests are unsupported"}}""", "test")
        }
        assertTrue(e.message!!.contains("11101"))
        assertTrue(e.message!!.contains("HTTP 200"))
    }

    /** F10: a content-filter refusal is a failure reported with a fixed local reason, never the raw value. */
    @Test fun contentFilterFinishReasonFailsClosedWithoutEchoingReason() {
        val e = assertThrows(IllegalStateException::class.java) {
            backend.decodeReply(chunk("{\"content\":\"partial\"}", "\"content_filter\""), "test")
        }
        assertTrue(e.message!!.contains("refused"))
        assertFalse(e.message!!.contains("content_filter"))
    }

    /** F10: an unknown finish_reason must fail closed, and the provider's raw string must not be echoed. */
    @Test fun unknownFinishReasonFailsClosedWithoutEchoingReason() {
        val e = assertThrows(IllegalStateException::class.java) {
            backend.decodeReply(chunk("{\"content\":\"partial\"}", "\"totally-made-up\""), "test")
        }
        assertTrue(e.message!!.contains("stopped"))
        assertFalse(e.message!!.contains("totally-made-up"))
    }

    /** F10: content that arrived before a mid-stream error must be discarded, never returned as a reply. */
    @Test fun partialContentThenErrorFailsClosed() {
        val stream = chunk("{\"content\":\"half a sentence\"}") +
            "data: {\"error\":{\"code\":500,\"message\":\"upstream failed\"}}\n\n"
        val e = assertThrows(IllegalStateException::class.java) { backend.decodeReply(stream, "test") }
        assertTrue(e.message!!.contains("500"))
    }

    /**
     * The provider's own `message` is untrusted free text. A provider (or an intermediary) can echo the
     * submitted transcript and the Authorization bearer token back inside it; that text must never reach a
     * message that the queue persists and shows. The `code` field likewise must be allowlisted, so an injected
     * code carrying private text is dropped.
     */
    @Test fun providerEchoInMessageAndCodeIsNeverSurfaced() {
        val secret = "sk-live-DEADBEEFCAFE0123456789"
        val transcript = "my banking password is hunter2 and I live at 12 Elm Street"
        val body = """{"error":{"code":"$secret $transcript","message":"$transcript token=$secret"}}"""
        val e = assertThrows(IllegalStateException::class.java) { backend.decodeReply(body, "test") }
        val message = e.message!!
        assertFalse("must not echo transcript: $message", message.contains("hunter2"))
        assertFalse("must not echo address: $message", message.contains("Elm Street"))
        assertFalse("must not echo secret: $message", message.contains("NTlRENHG7X"))
        // It still reports a usable cause: HTTP status with no leaked code, since the code was not allowlisted.
        assertTrue(message.contains("HTTP 200"))
    }

    /** A 4xx is deterministic and must be marked non-retryable; a 5xx is the only retryable HTTP failure. */
    @Test fun httpStatusDrivesRetryability() {
        val bad = assertThrows(RemoteLlmException::class.java) {
            backend.decodeReply("""{"error":{"code":11101}}""", "test")
        }
        assertFalse(bad.retryable)
    }

    /** A malformed SSE chunk is a protocol failure, reported without echoing the chunk. */
    @Test fun malformedStreamChunkFailsClosedWithoutEchoingIt() {
        val e = assertThrows(IllegalStateException::class.java) {
            backend.decodeReply("data: {not json}\n\n", "test")
        }
        assertTrue(e.message!!.contains("not valid JSON"))
        assertFalse(e.message!!.contains("not json"))
    }
}
