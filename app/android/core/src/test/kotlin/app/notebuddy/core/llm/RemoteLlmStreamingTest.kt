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
}
