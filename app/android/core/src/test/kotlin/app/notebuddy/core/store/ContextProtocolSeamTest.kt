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

    @Test fun explicitClearSurvivesTheProductionDecodeAndCompactEncode() {
        val decoded = NoteCodec.recordingContextObject(JSONObject("""{"contextVersion":1,"clearLocation":true}"""))
        val wire = requireNotNull(NoteCodec.compactWire(decoded))
        assertTrue(wire.getBoolean("clearLocation"))
        assertFalse(wire.has("latitude"))
        assertTrue(NoteCodec.recordingContextJson(decoded).getBoolean("clearLocation"))
    }

    @Test fun aLegacyContextIsNotRestampedAsCurrentByAStorageRoundTrip() {
        val decoded = NoteCodec.recordingContextObject(JSONObject("""{"latitude":1,"longitude":2}"""))
        assertEquals(0, NoteCodec.recordingContextJson(decoded).getInt("contextVersion"))
        assertEquals(0, requireNotNull(NoteCodec.compactWire(decoded)).getInt("contextVersion"))
    }

    @Test fun anExplicitUntrustedClockSurvivesCompactEncoding() {
        val decoded = NoteCodec.recordingContextObject(JSONObject("""{"contextVersion":1,"contextSyncedAtUtcMs":1790000000000,"timeSynchronized":false}"""))
        assertFalse(requireNotNull(NoteCodec.compactWire(decoded)).getBoolean("timeSynchronized"))
    }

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

    /** A compact wire context also carries the version, and the FULL BLE envelope stays within the ATT budget. */
    @Test
    fun theCompactWireCarriesTheVersionAndFitsTheBleEnvelope() {
        val wire = requireNotNull(NoteCodec.compactWire(ctx()))
        assertEquals(NoteCodec.CONTEXT_VERSION, wire.getInt("contextVersion"))
        // The real write is `{"op":"context", ...payload..., "id":<int>}`, not the bare payload, and the id can be
        // any Int. Reserve the worst case (Int.MAX_VALUE) so a long payload plus op plus a large id still fits.
        val envelope = JSONObject(JSONObject(wire.toString()).put("op", "context").toString())
            .put("id", Int.MAX_VALUE)
        assertTrue(
            "the full op+id envelope must fit the 244-byte ATT write budget",
            envelope.toString().toByteArray(StandardCharsets.UTF_8).size <= 244,
        )
    }

    /** A legacy object with no version still decodes (interpreted as version 0). */
    @Test
    fun aLegacyObjectWithNoVersionStillDecodes() {
        val legacy = JSONObject("""{"latitude":1.0,"longitude":2.0}""")
        assertTrue(NoteCodec.acceptedContextVersion(legacy))
        assertEquals(1.0, NoteCodec.recordingContextObject(legacy).latitude!!, 0.0)
    }

    /**
     * The provider contract: an unknown-location-provenance flag must decode as APPROXIMATE, never exact. A
     * missing, null, non-boolean, or coerced value cannot assert precision, so the safe default is `true`. Only a
     * real JSON boolean `false` may claim an exact fix. This runs the actual decode path that a device payload
     * and the post-persist geocode both funnel through.
     */
    @Test
    fun anUnknownApproximateFlagDecodesAsApproximateNeverExact() {
        assertTrue(
            "a missing flag must default approximate",
            NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0}""")).approximate,
        )
        assertTrue(
            "a null flag must default approximate",
            NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0,"approximate":null}""")).approximate,
        )
        assertTrue(
            "a string flag must not be coerced into an exact fix",
            NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0,"approximate":"true"}""")).approximate,
        )
        assertTrue(
            "a numeric flag must not be coerced into an exact fix",
            NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0,"approximate":0}""")).approximate,
        )
        assertFalse(
            "only an explicit JSON false may claim an exact fix",
            NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0,"approximate":false}""")).approximate,
        )
        assertTrue(
            "an explicit true stays approximate",
            NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0,"approximate":true}""")).approximate,
        )
    }

    /**
     * Round-trip through the geocode path: a stored context with no `approximate` field re-encodes advertising
     * the schema version, and re-decodes as approximate. This is the encode/decode the geocode backfill uses.
     */
    @Test
    fun theGeocodeRoundTripPreservesApproximateDefault() {
        val decoded = NoteCodec.recordingContextObject(JSONObject("""{"latitude":1.0,"longitude":2.0}"""))
        assertTrue("a legacy object is treated as approximate", decoded.approximate)
        val reEncoded = NoteCodec.recordingContextJson(decoded)
        assertEquals(0, reEncoded.getInt("contextVersion"))
        assertTrue(NoteCodec.recordingContextObject(reEncoded).approximate)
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

    /**
     * A 64-bit JSON integer must never wrap through `toInt()` into an accepted small version. 4294967296 would
     * become 0 and 4294967297 would become 1 under a naive `Long.toInt()`, both of which are valid versions and
     * would launder a forged object into a trusted one. Every out-of-Int-range value is rejected.
     */
    @Test
    fun anOutOfIntRangeVersionIsRejectedNotWrapped() {
        for (raw in listOf(2147483648L, 4294967296L, 4294967297L, 9223372036854775807L)) {
            assertFalse(
                "contextVersion=$raw must be rejected, not wrapped into an accepted version",
                NoteCodec.acceptedContextVersion(JSONObject("""{"contextVersion":$raw,"latitude":1}""")),
            )
        }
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
     * A clock-only context (a device with no fix yet) must NOT be sent as a clear: an implicit revocation would
     * wipe a valid stored fix the device already holds. No coordinates and no `clearLocation` are written.
     */
    @Test
    fun aLocationlessContextDoesNotInventAClear() {
        val wire = requireNotNull(NoteCodec.compactWire(ctx(lat = null, lon = null, accuracy = null)))
        assertFalse("a clock-only update must not fabricate a revocation", wire.has("clearLocation"))
        assertFalse("no coordinates are sent without a fix", wire.has("latitude"))
    }

    /** A context with a real fix is NOT flagged as a clear. */
    @Test
    fun aContextWithAFixIsNotFlaggedAsAClear() {
        val wire = requireNotNull(NoteCodec.compactWire(ctx()))
        assertFalse(wire.has("clearLocation") && wire.getBoolean("clearLocation"))
    }

    /**
     * The worst realistic envelope still fits: a maximal accuracy, the longest plausible timezone offset, a
     * far-out fix and a huge id. This is the reviewer's BLE falsifier (item 6) turned into a tracked regression.
     */
    @Test
    fun theWorstCaseBleEnvelopeStillFits() {
        val worst = RecordingContext(
            contextSyncedAtUtcMs = 4_102_444_799_999,
            timezoneOffsetMinutes = -840,
            latitude = -89.9999,
            longitude = -179.9999,
            locationFixUtcMs = 4_102_444_799_999,
            accuracyMeters = 1_000_000f,
            approximate = true,
        )
        val wire = requireNotNull(NoteCodec.compactWire(worst))
        val envelope = JSONObject(JSONObject(wire.toString()).put("op", "context").toString())
            .put("id", Int.MAX_VALUE)
        val bytes = envelope.toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue("worst-case envelope was $bytes bytes; must fit 244", bytes <= 244)
    }
}
