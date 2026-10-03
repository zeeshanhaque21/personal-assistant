package app.notebuddy.core.device

import app.notebuddy.core.store.ReceivedLedger
import app.notebuddy.core.util.writeTextAtomic
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class NoteTransferTest {
    @get:Rule val folder = TemporaryFolder(File("build/two-mode-tests").apply { mkdirs() })

    /** Real HTTP -> verified WAV -> durable note -> receipt -> lost ACK -> restart/retry. */
    @Test fun durableReceiptRetriesAckWithoutDuplicateAudioOrNotes() = runBlocking {
        val root = folder.newFolder()
        val audio = wav()
        var downloads = 0
        var acknowledgements = 0
        var deletions = 0
        var saves = 0
        var canSave = false
        var transferred = false
        var deleted = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/notes") { exchange ->
            var code = 200
            val body = when {
                exchange.requestHeaders.getFirst("Authorization") != "Bearer test-token" -> {
                    code = 401; byteArrayOf()
                }
                exchange.requestMethod == "DELETE" -> {
                    deletions++
                    if (!transferred) code = 409 else { deleted = true; code = 204 }
                    byteArrayOf()
                }
                exchange.requestURI.path.endsWith("/audio") -> { downloads++; audio }
                exchange.requestURI.path.endsWith("/ack") -> {
                    acknowledgements++
                    val persisted = File(root, "notes/aa_1-1/audio.wav")
                    if (!persisted.isFile || !File(root, "notes/aa_1-1/note.json").isFile) code = 500
                    else if (acknowledgements == 1) code = 500
                    else { transferred = true; code = 204 }
                    byteArrayOf()
                }
                else -> if (deleted) "[]".toByteArray() else """[{"uid":"1-1","num":1,"created":1,"duration_ms":1000,"bytes":${audio.size},"transferred":$transferred},{"uid":"1-1","bytes":${audio.size},"transferred":$transferred}]""".toByteArray()
            }
            exchange.sendResponseHeaders(code, if (code == 204) -1 else body.size.toLong())
            exchange.responseBody.use { if (body.isNotEmpty()) it.write(body) }
            exchange.close()
        }
        server.start()
        try {
            val host = "127.0.0.1:${server.address.port}"
            val http = DeviceHttp("test-token")
            suspend fun transfer(ledger: ReceivedLedger) = receiveCompletedNotes(
                http, host, "aa", File(root, "notes"), ledger,
                onNoteTransferred = { note, _ ->
                    assertArrayEquals(audio, File(requireNotNull(note.audioPath)).readBytes())
                    if (!canSave) throw IOException("local note persistence failed")
                    writeTextAtomic(File(File(requireNotNull(note.audioPath)).parentFile, "note.json"), """{"uid":"${note.uid}"}""")
                    saves++
                },
                deleteAfterTransfer = { true },
            )
            val ledgerDir = File(root, "receipts")
            fun ledger() = ReceivedLedger(ledgerDir, File(root, "notes"))
            try { transfer(ledger()); fail("Local persistence failure must not ACK") }
            catch (_: IOException) { }
            assertFalse(ledger().has("aa", "1-1"))
            assertEquals(0, acknowledgements)
            canSave = true
            try { transfer(ledger()); fail("Lost ACK must fail the session") }
            catch (_: IOException) { }
            assertTrue(ledger().has("aa", "1-1"))
            assertEquals(0, deletions)
            assertEquals(listOf("1-1"), File(ledgerDir, "aa.txt").readLines())
            assertEquals(0, transfer(ledger()))
            assertEquals(0, transfer(ledger()))
            assertEquals(1, downloads)
            assertEquals(1, saves)
            assertEquals(2, acknowledgements)
            assertEquals(1, deletions)
            assertArrayEquals(audio, File(root, "notes/aa_1-1/audio.wav").readBytes())
        } finally { server.stop(0) }
    }

    @Test fun resumeProducesTheOriginalWavAndRejectsWrongRanges() {
        val root = folder.newFolder()
        val target = File(root, "audio.wav")
        val partial = File(root, "audio.wav.part")
        val audio = wav()
        partial.writeBytes(audio.copyOf(800))
        var badRange = true
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/notes/1-1/audio") { exchange ->
            assertEquals("bytes=800-", exchange.requestHeaders.getFirst("Range"))
            val offset = if (badRange) 801 else 800
            exchange.responseHeaders.set("Content-Range", "bytes $offset-${audio.lastIndex}/${audio.size}")
            exchange.sendResponseHeaders(206, (audio.size - 800).toLong())
            exchange.responseBody.use { it.write(audio, 800, audio.size - 800) }
            exchange.close()
        }
        server.start()
        try {
            val host = "127.0.0.1:${server.address.port}"
            val http = DeviceHttp("test-token")
            try { http.download(host, "1-1", audio.size.toLong(), target); fail("Wrong range must be rejected") }
            catch (_: IOException) { }
            assertEquals(800L, partial.length())
            badRange = false
            http.download(host, "1-1", audio.size.toLong(), target)
            assertArrayEquals(audio, target.readBytes())
            assertFalse(partial.exists())
        } finally { server.stop(0) }
    }

    private fun wav(): ByteArray = ByteBuffer.allocate(44 + 32000).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(1); putInt(16000); putInt(32000); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(32000)
        repeat(16000) { putShort((sin(it * 2 * Math.PI * 440 / 16000) * 8000).toInt().toShort()) }
    }.array()
}
