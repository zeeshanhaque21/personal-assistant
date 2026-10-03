package app.notebuddy.core.store

import app.notebuddy.domain.RecordingContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * INDEPENDENT REPRODUCTION for the reviewer's protocol-seam finding (item 8) and the repository lock finding
 * (item 3, exercised through [NoteCodec] plus the shared decode path).
 *
 * The wire carries a schema version and an explicit location revocation. A receiver must reject a version it
 * does not understand rather than decode it with today's field meanings, and a revoked fix must not be
 * resurrected from a stale coordinate in the same payload. A legacy object with no version still decodes.
 */
class ContextProtocolSeamTest {

    private fun ctx(
        lat: Double? = 34.0522,
        lon: Double? = -118.2437,
        syncedAt: Long? = 1_790_000_000_000L,
        accuracy: Float? = 12.5f,
    ) = RecordingContext(
        contextSyncedAtUtcMs = syncedAt,
        latitude = lat,
        longitude = lon,
        locationFixUtcMs = if (lat != null) 1_790_000_000_000L else null,
        accuracyMeters = accuracy,
        approximate = true,
    )

    /** The persisted/wire object always advertises the current schema version. */
    @Test
    fun aPersistedContextAdvertisesTheCurrentVersion() {
        val wire = NoteCodec.recordingContextJson(ctx())
        assertEquals(NoteCodec.CONTEXT_VERSION, wire.getInt("contextVersion"))
    }

    /** A compact wire context also carries the version, and the BLE envelope stays within the ATT budget. */
    @Test
    fun theCompactWireCarriesTheVersionAndFitsTheBleEnvelope() {
        val wire = requireNotNull(NoteCodec.compactWire(ctx()))
        assertEquals(NoteCodec.CONTEXT_VERSION, wire.getInt("contextVersion"))
        assertTrue("the v1 context payload must fit under the 240-byte ATT write budget",
            wire.toString().toByteArray(StandardCharsets.UTF_8).size <= 240)
    }

    /** A legacy object with no version still decodes (interpreted as version 0). */
    @Test
    fun aLegacyObjectWithNoVersionStillDecodes() {
        val legacy = JSONObject("""{"latitude":1.0,"longitude":2.0}""")
        assertTrue(NoteCodec.acceptedContextVersion(legacy))
        assertEquals(1.0, NoteCodec.recordingContextObject(legacy).latitude!!, 0.0)
    }

    /** A future version is rejected rather than decoded with today's meanings. */
    @Test
    fun aFutureVersionIsRejected() {
        val future = JSONObject("""{"contextVersion":${NoteCodec.CONTEXT_VERSION + 1},"latitude":1.0}""")
        assertFalse(NoteCodec.acceptedContextVersion(future))
    }

    /** A non-integer or negative version is rejected. */
    @Test
    fun aNonIntegerOrNegativeVersionIsRejected() {
        assertFalse(NoteCodec.acceptedContextVersion(JSONObject("""{"contextVersion":"1","latitude":1}""")))
        assertFalse(NoteCodec.acceptedContextVersion(JSONObject("""{"contextVersion":-1,"latitude":1}""")))
        assertFalse(NoteCodec.acceptedContextVersion(JSONObject("""{"contextVersion":1.5,"latitude":1}""")))
    }

    /** The stored-note decode path refuses a future version wholesale instead of decoding it. */
    @Test
    fun theStoredDecodeRefusesAFutureVersion() {
        val note = JSONObject().put(
            "recordingContext",
            JSONObject("""{"contextVersion":${NoteCodec.CONTEXT_VERSION + 1},"latitude":1.0}"""),
        )
        assertNull(NoteCodec.recordingContextFrom(note))
    }

    /** The stored decode accepts the current and legacy versions. */
    @Test
    fun theStoredDecodeAcceptsCurrentAndLegacyVersions() {
        val current = JSONObject().put(
            "recordingContext",
            JSONObject("""{"contextVersion":${NoteCodec.CONTEXT_VERSION},"latitude":1.0}"""),
        )
        val legacy = JSONObject().put("recordingContext", JSONObject("""{"latitude":1.0}"""))
        assertEquals(1.0, NoteCodec.recordingContextFrom(current)!!.latitude!!, 0.0)
        assertEquals(1.0, NoteCodec.recordingContextFrom(legacy)!!.latitude!!, 0.0)
    }

    /**
     * A context with a clock but no location is sent as an explicit revocation, so a receiver overwrites a
     * previous fix rather than treating a stale coordinate as current.
     */
    @Test
    fun aLocationlessContextIsSentAsAnExplicitClear() {
        val wire = requireNotNull(NoteCodec.compactWire(ctx(lat = null, lon = null, accuracy = null)))
        assertTrue("a clock-only update must be flagged as an intentional clear", wire.getBoolean("clearLocation"))
        assertFalse("no coordinates are sent with a clear", wire.has("latitude"))
    }

    /** A context with a real fix is NOT flagged as a clear. */
    @Test
    fun aContextWithAFixIsNotFlaggedAsAClear() {
        val wire = requireNotNull(NoteCodec.compactWire(ctx()))
        assertFalse(wire.has("clearLocation") && wire.getBoolean("clearLocation"))
    }
}
