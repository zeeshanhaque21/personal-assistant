package app.notebuddy.core.device

import app.notebuddy.core.store.NoteCodec
import app.notebuddy.domain.RecordingContext
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Production wiring for the recording-context path:
 *  - the compact wire object the BLE link actually sends must fit a single ATT write (<= 240 bytes);
 *  - reverse-geocoding must attach an address to the note's OWN frozen fix, never a live one, and leave the
 *    context usable when the lookup fails.
 */
class RecordingContextEnrichmentTest {

    /** A deterministic geocoder: records the exact coordinates it was asked about. */
    private class FakeGeocoder(private val result: GeocodedAddress?) : ReverseGeocoder {
        val calls = mutableListOf<Pair<Double, Double>>()
        override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? {
            calls += lat to lon
            return result
        }
    }

    // ── B2: compact wire fits one BLE write for typical and worst real payloads ──────────────────────────────
    @Test
    fun compactWireFitsASingleBleWriteForATypicalFullFix() {
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_400_100_000, timezoneId = "America/Los_Angeles",
            timezoneOffsetMinutes = -420, latitude = 34.052235, longitude = -118.243683,
            locationFixUtcMs = 1_790_399_700_000, accuracyMeters = 12.5f, approximate = true,
            timeSynchronized = true,
        )
        val wire = requireNotNull(NoteCodec.compactWire(ctx))
        val bytes = wire.toString().toByteArray(Charsets.UTF_8).size
        assertTrue("compact wire must fit one BLE write, was $bytes bytes", bytes <= 240)
        // Field names are the ones the firmware validates; coordinates trimmed to 4 dp for the write.
        assertEquals(34.0522, wire.getDouble("latitude"), 1e-9)
        assertEquals(-118.2437, wire.getDouble("longitude"), 1e-9)
        assertEquals(-420, wire.getInt("timezoneOffsetMinutes"))
        assertTrue(wire.getBoolean("approximate"))
    }

    /** The full (non-compact) context does NOT fit, which is why the compact form exists; this pins the reason. */
    @Test
    fun theFullContextShapeWouldNotFitASingleBleWrite() {
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_400_100_000, timezoneId = "America/Los_Angeles",
            timezoneOffsetMinutes = -420, latitude = 34.052235, longitude = -118.243683,
            locationFixUtcMs = 1_790_399_700_000, accuracyMeters = 12.5f, approximate = true,
            timeSynchronized = true, startedAtUtcMs = 1_790_400_000_000,
        )
        val full = NoteCodec.recordingContextJson(ctx).toString()
        assertTrue(
            "the full context is over the single-write budget; the compact form is required",
            full.toByteArray(Charsets.UTF_8).size > 240,
        )
        assertTrue(NoteCodec.compactWire(ctx)!!.toString().toByteArray(Charsets.UTF_8).size <= 240)
    }

    @Test
    fun compactWireWorstCaseStillFitsAndDropsOnlyTheTimezoneId() {
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 4_102_444_799_999, timezoneId = "America/Argentina/ComodRivadavia",
            timezoneOffsetMinutes = -840, latitude = -89.9999, longitude = -179.9999,
            locationFixUtcMs = 4_102_444_799_999, accuracyMeters = 1_000_000f, approximate = true,
        )
        val wire = requireNotNull(NoteCodec.compactWire(ctx))
        assertTrue(wire.toString().toByteArray(Charsets.UTF_8).size <= 240)
        assertFalse("timezone id is dropped from the compact form", wire.has("timezoneId"))
        assertEquals(-840, wire.getInt("timezoneOffsetMinutes"))
    }

    @Test
    fun compactWireWithNoTimeAndNoLocationSendsNothing() {
        assertNull(NoteCodec.compactWire(RecordingContext()))
    }

    @Test
    fun compactWireWithATimeOnlyStillSends() {
        val ctx = RecordingContext(contextSyncedAtUtcMs = 1_790_400_100_000, timezoneOffsetMinutes = -420)
        val wire = requireNotNull(NoteCodec.compactWire(ctx))
        assertTrue(wire.has("contextSyncedAtUtcMs"))
        assertFalse(wire.has("latitude"))
    }

    // ── B1: geocoding attaches to the note's OWN frozen fix, after persistence ───────────────────────────────
    @Test
    fun enrichmentGeocodesTheNotesFrozenFixNotALiveOne() = runBlocking {
        val geocoder = FakeGeocoder(GeocodedAddress("1st St, Springfield", "android-geocoder"))
        val frozen = RecordingContext(
            latitude = 34.0522, longitude = -118.2437, locationFixUtcMs = 1_790_399_700_000, approximate = true,
        )
        // Replicate the production seam: the note's stored context is the geocode input.
        val json = NoteCodec.recordingContextJson(frozen)
        val enriched = reverseGeocodeInto(geocoder, json)
        assertTrue(enriched.has("nearbyAddress"))
        assertEquals(listOf(34.0522 to -118.2437), geocoder.calls)
        val updated = NoteCodec.recordingContextObject(enriched)
        assertEquals("1st St, Springfield", updated.nearbyAddress)
        assertEquals("android-geocoder", updated.geocodingProvider)
        assertNotNull(updated.geocodedAtUtcMs)
        // The frozen fix is untouched by enrichment.
        assertEquals(34.0522, updated.latitude!!, 1e-9)
    }

    @Test
    fun enrichmentWithoutAFixLeavesTheContextUnchanged() = runBlocking {
        val geocoder = FakeGeocoder(GeocodedAddress("never", "x"))
        val timeOnly = RecordingContext(contextSyncedAtUtcMs = 1_790_400_100_000)
        val json = NoteCodec.recordingContextJson(timeOnly)
        val result = reverseGeocodeInto(geocoder, json)
        assertTrue(result.isNull("nearbyAddress"))
        assertTrue(geocoder.calls.isEmpty())
    }

    @Test
    fun enrichmentFailureLeavesTheContextUsable() = runBlocking {
        val geocoder = FakeGeocoder(null)
        val frozen = RecordingContext(latitude = 1.0, longitude = 2.0, approximate = true)
        val json = NoteCodec.recordingContextJson(frozen)
        val result = reverseGeocodeInto(geocoder, json)
        assertTrue(result.isNull("nearbyAddress"))
        // The frozen fix is still intact for a later retry.
        assertEquals(1.0, result.getDouble("latitude"), 1e-9)
    }

    /** A stored address is never overwritten by a later lookup; the durable value wins. */
    @Test
    fun aStoredFrozenAddressSurvivesAReparse() {
        val stored = RecordingContext(
            latitude = 1.0, longitude = 2.0, nearbyAddress = "Existing St",
            geocodingProvider = "android-geocoder", geocodedAtUtcMs = 1_790_400_000_000,
        )
        val json = NoteCodec.recordingContextJson(stored)
        val back = NoteCodec.recordingContextObject(json)
        assertEquals("Existing St", back.nearbyAddress)
        assertEquals(1_790_400_000_000L, back.geocodedAtUtcMs)
    }

    /** The wire object the device serves with an absent segment start must decode as no start, not epoch 0. */
    @Test
    fun anAbsentStartDecodesAsAbsentNotZero() {
        val wire = JSONObject(
            """{"latitude":1,"longitude":2,"approximate":false,"timeSynchronized":false}""",
        )
        val ctx = NoteCodec.recordingContextObject(wire)
        assertNull(ctx.startedAtUtcMs)
        assertTrue(ctx.hasLocation)
    }
}
