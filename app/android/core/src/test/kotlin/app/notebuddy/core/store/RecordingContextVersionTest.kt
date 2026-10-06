package app.notebuddy.core.store

import app.notebuddy.domain.RecordingContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Version semantics for the recording context.
 *
 * The context shape is versioned so a newer phone cannot make an older device (or an older stored note)
 * silently drop fields it does not understand. Absence is legacy, never "version 0 of an understood v1
 * shape". A version above what this build knows must be rejected whole rather than half-applied.
 *
 * These are pure domain-policy assertions (RecordingContext.isVersionAccepted / isLegacy); they do not
 * reach the wire codec, which lives in NoteStore and is owned by the persistence worker.
 */
class RecordingContextVersionTest {

    @Test
    fun absentVersionIsLegacyAndAccepted() {
        val ctx = NoteCodec.recordingContextObject(org.json.JSONObject("""{"startedAtUtcMs":1790400000000}"""))
        assertEquals("absent wire version stays legacy", 0, ctx.contextVersion)
        assertTrue("a legacy context is accepted", RecordingContext.isVersionAccepted(ctx.contextVersion))
        assertTrue("version zero is legacy", ctx.isLegacy)
    }

    @Test
    fun currentVersionIsAccepted() {
        val ctx = RecordingContext(contextVersion = RecordingContext.CURRENT_VERSION)
        assertTrue(RecordingContext.isVersionAccepted(ctx.contextVersion))
        assertFalse("an explicit version is not legacy", ctx.isLegacy)
    }

    @Test
    fun futureVersionIsRejectedWhole() {
        assertFalse(RecordingContext.isVersionAccepted(RecordingContext.CURRENT_VERSION + 1))
        assertFalse(RecordingContext.isVersionAccepted(255))
    }

    @Test
    fun legacyZeroIsAcceptedButNegativeIsRejected() {
        // Zero is the legacy on-disk shape (a note written before versioning) and is accepted.
        assertTrue("legacy 0 is understood", RecordingContext.isVersionAccepted(0))
        // A negative version is not a real version; it can only be corruption, and accepting it would
        // let a nonsense value masquerade as legacy.
        assertFalse("negative is not a version", RecordingContext.isVersionAccepted(-1))
        assertFalse(RecordingContext.isVersionAccepted(Int.MIN_VALUE))
    }

    @Test
    fun versionDoesNotChangeLocationSemantics() {
        // A versioned context still treats a missing coordinate as absent, not (0,0).
        val ctx = RecordingContext(contextVersion = 1, latitude = 34.0)
        assertFalse("a lone latitude is not a fix", ctx.hasLocation)
    }
}
