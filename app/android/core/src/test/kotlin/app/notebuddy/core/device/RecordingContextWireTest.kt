package app.notebuddy.core.device

import app.notebuddy.core.store.NoteCodec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device wire context object (GET /api/v1/notes `context`, POST /api/v1/context body) is mapped into the
 * domain type the same way everywhere. These cases pin absence vs stale vs zero and the JSON safety rules.
 */
class RecordingContextWireTest {

    @Test
    fun aFullDeviceContextMapsEveryPresentField() {
        val wire = JSONObject(
            """
            {"startedAtUtcMs":1790400000000,"contextSyncedAtUtcMs":1790400100000,
             "timezoneId":"America/Los_Angeles","timezoneOffsetMinutes":-420,
             "latitude":34.052235,"longitude":-118.243683,"locationFixUtcMs":1790399700000,
             "accuracyMeters":12.5,"approximate":true,"timeSynchronized":true}
            """.trimIndent(),
        )
        val ctx = NoteCodec.recordingContextObject(wire)
        assertEquals(1_790_400_000_000L, ctx.startedAtUtcMs)
        assertEquals(-420, ctx.timezoneOffsetMinutes)
        assertEquals(34.052235, ctx.latitude!!, 1e-9)
        assertEquals(-118.243683, ctx.longitude!!, 1e-9)
        assertEquals(12.5f, ctx.accuracyMeters!!, 1e-4f)
        assertTrue(ctx.approximate)
        assertTrue(ctx.timeSynchronized)
        assertTrue(ctx.hasLocation)
    }

    @Test
    fun aTimeOnlyDeviceContextHasNoLocationAndInventsNoZero() {
        val ctx = NoteCodec.recordingContextObject(
            JSONObject("""{"startedAtUtcMs":1790400000000,"timezoneId":"UTC","timeSynchronized":true}"""),
        )
        assertFalse(ctx.hasLocation)
        assertNull(ctx.latitude)
        assertNull(ctx.longitude)
        assertEquals(0, ctx.startedAtUtcMs?.let { 0 } ?: 1)
    }

    @Test
    fun aZeroCoordinateIsARealFixNotAbsence() {
        val ctx = NoteCodec.recordingContextObject(
            JSONObject("""{"latitude":0,"longitude":0,"locationFixUtcMs":1790399700000,"approximate":false}"""),
        )
        assertTrue(ctx.hasLocation)
        assertEquals(0.0, ctx.latitude!!, 0.0)
        assertEquals(0.0, ctx.longitude!!, 0.0)
        assertFalse(ctx.approximate)
    }

    @Test
    fun aStaleFixIsDetectedByAgeNotByValue() {
        val fixMs = 1_790_399_700_000L
        val ctx = NoteCodec.recordingContextObject(
            JSONObject("""{"latitude":1,"longitude":2,"locationFixUtcMs":$fixMs}"""),
        )
        assertFalse(ctx.isStale(fixMs + 60_000))
        assertTrue(ctx.isStale(fixMs + app.notebuddy.domain.RecordingContext.STALE_FIX_MS))
    }

    @Test
    fun jsonNullFieldsAreAbsentNotZero() {
        val ctx = NoteCodec.recordingContextObject(
            JSONObject(
                """{"startedAtUtcMs":null,"latitude":null,"longitude":null,"accuracyMeters":null,"timezoneOffsetMinutes":null}""",
            ),
        )
        assertNull(ctx.startedAtUtcMs)
        assertNull(ctx.accuracyMeters)
        assertNull(ctx.timezoneOffsetMinutes)
        assertFalse(ctx.hasLocation)
    }

    @Test
    fun aNearbyAddressIsCarriedThroughWithItsProvider() {
        val ctx = NoteCodec.recordingContextObject(
            JSONObject(
                """{"latitude":1,"longitude":2,"nearbyAddress":"1st St","geocodingProvider":"android-geocoder","geocodedAtUtcMs":1790400000000}""",
            ),
        )
        assertEquals("1st St", ctx.nearbyAddress)
        assertEquals("android-geocoder", ctx.geocodingProvider)
    }
}
