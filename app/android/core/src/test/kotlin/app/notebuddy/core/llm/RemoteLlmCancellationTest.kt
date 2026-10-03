package app.notebuddy.core.llm

import app.notebuddy.domain.ProcessingSettings
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RemoteLlmCancellationTest {
    @Test fun parentCancellationAbortsAnInFlightStreamingResponse() {
        ServerSocket(0).use { server ->
            server.soTimeout = 5_000
            val started = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val parent = Job()
            try {
                val provider = pool.submit(Callable {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader()
                        var length = 0
                        while (true) {
                            val line = input.readLine() ?: error("request ended early")
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                        }
                        repeat(length) { check(input.read() != -1) }
                        val output = socket.getOutputStream()
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 999999\r\n\r\ndata: ".toByteArray())
                        output.flush()
                        started.countDown()
                        input.read()
                    }
                })
                val backend = RemoteLlmBackend(ProcessingSettings(chargingOnly = false, deleteFromDeviceAfterTransfer = false, remoteLlmUrl = "http://127.0.0.1:${server.localPort}/v1"), null)
                val request = pool.submit(Callable {
                    try { backend.complete(LlmRequest("system", "private transcript"), parent); false }
                    catch (e: CancellationException) { true }
                })
                assertTrue("real HTTP stream must start", started.await(5, TimeUnit.SECONDS))
                parent.cancel()
                assertTrue("cancellation must propagate, not become a retry", request.get(5, TimeUnit.SECONDS))
                assertEquals("cancel closes the actual socket", -1, provider.get(5, TimeUnit.SECONDS))
            } finally {
                parent.cancel()
                pool.shutdownNow()
            }
        }
    }

    @Test fun cancelledBeforeRequestDoesNotOpenAConnection() {
        val parent = Job().also { it.cancel() }
        val backend = RemoteLlmBackend(ProcessingSettings(chargingOnly = false, deleteFromDeviceAfterTransfer = false, remoteLlmUrl = "http://127.0.0.1:1/v1"), null)
        try { backend.complete(LlmRequest("system", "private"), parent); fail("cancelled job must throw") }
        catch (_: CancellationException) { }
    }

    @Test fun failureDescriptionsNeverPersistProviderText() {
        assertEquals("Transcript enrichment unavailable", RemoteLlmBackend.describeFailure(
            IllegalStateException("private transcript and bearer token")))
    }

    @Test fun jsonContentNullIsNotTheWordNullAndUnknownFinishReasonsAreRejected() {
        val backend = RemoteLlmBackend(ProcessingSettings(chargingOnly = false, deleteFromDeviceAfterTransfer = false), null)
        val reply = backend.decodeReply("""{"choices":[{"finish_reason":"stop","message":{"content":null}}]}""", "test")
        assertEquals("", reply.text)
        try {
            backend.decodeReply("""{"choices":[{"finish_reason":"private echoed reason","message":{"content":"x"}}]}""", "test")
            fail("unknown termination must be rejected")
        } catch (e: IllegalStateException) { assertFalse(e.message!!.contains("private")) }
    }
}
