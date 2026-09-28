package app.notebuddy.core

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.notebuddy.core.device.DeviceHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Validation B: the phone's transfer code against `tools/mock_device.py`, the HTTP half of the device spec.
 *
 * Run with the mock server up on the Mac's LAN address:
 *   ./gradlew :core:connectedDebugAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.mock_host=<mac-ip>:8099 \
 *     -Pandroid.testInstrumentationRunnerArguments.mock_token=<64 hex>
 *
 * Covers: list pending, download + WAV verify, ack, resume from a partial, and that a truncated
 * download is rejected AND not acked.
 */
class MockDeviceTransportTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()

    private val host: String get() = requireNotNull(args.getString("mock_host")) { "mock_host not set" }
    private val token: String get() = requireNotNull(args.getString("mock_token")) { "mock_token not set" }

    private fun workDir(name: String): File =
        File(ctx.cacheDir, "mock/$name").apply { deleteRecursively(); mkdirs() }

    @Test
    fun listDownloadAckAndResume() {
        val http = DeviceHttp(token)
        val info = http.info(host)
        Log.i(TAG, "info: name=${info.name} pending=${info.pending} notes=${info.noteCount}")
        assertTrue("expected at least one pending note", info.pending >= 1)

        val pending = http.listNotes(host, pendingOnly = true)
        assertTrue("no pending notes from mock", pending.isNotEmpty())
        val first = pending.first()
        Log.i(TAG, "pending ${pending.size}: first uid=${first.uid} bytes=${first.bytes}")
        assertTrue("mock note has no bytes", first.bytes > 44)

        // Full download + verify + ack.
        val dir = workDir("full")
        val target = File(dir, "audio.wav")
        http.download(host, first.uid, first.bytes, target)
        assertEquals("downloaded size mismatch", first.bytes, target.length())
        Log.i(TAG, "verified ${first.uid} sha256 ${http.digest(target).take(16)}...")
        http.ack(host, first.uid, null)

        // It must be gone from the pending list now.
        val after = http.listNotes(host, pendingOnly = true)
        assertFalse("acked note still pending", after.any { it.uid == first.uid })

        // Resume: a partial of 4096 bytes continues with Range and still verifies.
        if (pending.size >= 2) {
            val second = pending[1]
            val rdir = workDir("resume")
            val rtarget = File(rdir, "audio.wav")
            val partial = File(rdir, "audio.wav.part")
            target.readBytes().copyOf(4096).let { partial.writeBytes(it) }
            http.download(host, second.uid, second.bytes, rtarget)
            assertEquals("resumed size mismatch", second.bytes, rtarget.length())

            // A clean full download of the same note must hash identically.
            val fdir = workDir("resume-ref")
            val fref = File(fdir, "audio.wav")
            http.download(host, second.uid, second.bytes, fref)
            assertEquals("resumed content differs from full download", http.digest(fref), http.digest(rtarget))
            http.ack(host, second.uid, null)
            Log.i(TAG, "resumed ${second.uid} from 4096 bytes, verified")
        } else {
            Log.w(TAG, "mock exposed one note: resume path skipped")
        }
    }

    @Test
    fun truncatedDownloadRejectedAndNotAcked() {
        val http = DeviceHttp(token)
        val pending = http.listNotes(host, pendingOnly = true)
        // The mock's --truncate-note 2 truncates the last note (uid suffix "-3"); its audio is half length.
        val target = pending.firstOrNull { it.uid.endsWith("-3") }
            ?: error("truncated note 1790400002-3 not pending: $pending")
        val dir = workDir("trunc")
        val file = File(dir, "audio.wav")
        val failure = runCatching { http.download(host, target.uid, target.bytes, file) }
        assertTrue("truncated download must fail, got: $failure", failure.isFailure)
        Log.i(TAG, "truncated download rejected: ${failure.exceptionOrNull()?.message}")
        assertFalse("partial must not be promoted to the final file", file.isFile)

        // And it must still be pending, i.e. no ack happened.
        val after = http.listNotes(host, pendingOnly = true)
        assertTrue("truncated note must stay pending (no ack)", after.any { it.uid == target.uid })
    }

    private companion object {
        const val TAG = "NoteBuddyMock"
    }
}
