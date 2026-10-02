package app.notebuddy.core.store

import app.notebuddy.domain.ActionState
import app.notebuddy.domain.ActionTier
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import app.notebuddy.domain.SuggestedAction
import java.io.File
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * note.json is written by every build the phone has ever run, so the codec must keep reading the old shape.
 * The one migration that matters: `deviceMac` (a bare string) became `origin` (Device(mac) | Phone) on
 * 2026-09-27. A note written before that must still load, and a phone recording must never be mistaken for a
 * device note.
 */
class NoteCodecTest {

    private val missing = File("/nonexistent/audio.wav")

    private fun note(origin: NoteOrigin, uid: String = "u1") = Note(
        uid = uid,
        origin = origin,
        createdAt = Instant.ofEpochMilli(1_700_000_000_000),
        durationMs = 12_345,
        title = null,
        tags = emptyList(),
        status = NoteStatus.QUEUED,
        audioPath = null,
        transcript = null,
        error = null,
    )

    @Test
    fun aLegacyDeviceMacBecomesADeviceOrigin() {
        val legacy = JSONObject(
            """
            {"uid":"1790441374-15","deviceMac":"ac:27:6e:d1:ee:c8","createdAt":1700000000000,
             "durationMs":5000,"title":null,"tags":[],"status":"READY","audioPath":null,
             "transcript":null,"error":null}
            """.trimIndent(),
        )
        val decoded = NoteCodec.decode(legacy, missing)
        assertEquals(NoteOrigin.Device("ac:27:6e:d1:ee:c8"), decoded.origin)
        assertEquals(NoteStatus.READY, decoded.status)
        assertNull(decoded.summary)
        assertTrue(decoded.suggestions.isEmpty())
    }

    @Test
    fun originAndPhoneOriginRoundTrip() {
        for (origin in listOf(NoteOrigin.Device("ac:27:6e:d1:ee:c8"), NoteOrigin.Phone)) {
            val decoded = NoteCodec.decode(NoteCodec.json(note(origin)), missing)
            assertEquals(origin, decoded.origin)
        }
    }

    @Test
    fun aPhoneNoteKeepsItsPhoneOriginAcrossReload() {
        // Regression: the directory key for a phone note is "phone", so a decode that fell back to `deviceMac`
        // would read the directory name back as a MAC.
        val encoded = NoteCodec.json(note(NoteOrigin.Phone, uid = "rec-abc"))
        assertEquals("phone", NoteCodec.originKey(NoteCodec.decode(encoded, missing).origin))
    }

    @Test
    fun recordingAndSuggestingStatusesSurviveAWrite() {
        for (status in listOf(NoteStatus.RECORDING, NoteStatus.SUGGESTING)) {
            val encoded = NoteCodec.json(note(NoteOrigin.Phone).copy(status = status))
            assertEquals(status, NoteCodec.decode(encoded, missing).status)
        }
    }

    @Test
    fun summaryAndSuggestionsRoundTrip() {
        val withActions = note(NoteOrigin.Phone).copy(
            status = NoteStatus.READY,
            summary = "Dentist at 3pm",
            suggestions = listOf(
                SuggestedAction(
                    id = "a1",
                    type = ActionType.CALENDAR_EVENT,
                    arguments = mapOf("title" to "Dentist", "when" to "15:00"),
                    tier = ActionTier.CONFIRM,
                    state = ActionState.PENDING,
                    evidence = "see you at three",
                ),
            ),
        )
        val decoded = NoteCodec.decode(NoteCodec.json(withActions), missing)
        assertEquals("Dentist at 3pm", decoded.summary)
        assertEquals(1, decoded.suggestions.size)
        val a = decoded.suggestions.first()
        assertEquals(ActionType.CALENDAR_EVENT, a.type)
        assertEquals(ActionTier.CONFIRM, a.tier)
        assertEquals(ActionState.PENDING, a.state)
        assertEquals("15:00", a.arguments["when"])
        assertEquals("see you at three", a.evidence)
    }

    @Test
    fun theAudioPathIsDroppedWhenTheFileIsGone() {
        val json = NoteCodec.json(note(NoteOrigin.Phone).copy(audioPath = "/tmp/definitely-not-here.wav"))
        assertNull(NoteCodec.decode(json, missing).audioPath)
    }

    @Test
    fun correctedAndOriginalTranscriptsAndEditOwnershipSurviveReload() {
        val original = note(NoteOrigin.Phone).copy(
            title = "My own title", titleIsUserEdited = true, enrichmentError = "Offline",
            transcript = app.notebuddy.domain.Transcript(
                text = "The report", words = emptyList(),
                segments = listOf(app.notebuddy.domain.SpeakerSegment(0, 100, 200, "The report", "Teh report")),
                speakers = emptyList(), asrModel = "test", diarizationModel = "test", processingMs = 1,
                rawText = "Teh report",
            ),
        )
        val decoded = NoteCodec.decode(NoteCodec.json(original), missing)
        assertEquals(original, decoded)
    }

    @Test
    fun legacyTitlesAreProtectedUntilTheUserClearsThem() {
        val legacy = NoteCodec.json(note(NoteOrigin.Phone).copy(title = "User title"))
        legacy.remove("titleIsUserEdited")
        assertTrue(NoteCodec.decode(legacy, missing).titleIsUserEdited)
    }

    @Test
    fun aLegacyNoteHasNoRecordingContext() {
        val legacy = JSONObject(
            """
            {"uid":"1790441374-15","deviceMac":"ac:27:6e:d1:ee:c8","createdAt":1700000000000,
             "durationMs":5000,"title":null,"tags":[],"status":"READY","audioPath":null,
             "transcript":null,"error":null}
            """.trimIndent(),
        )
        assertNull(NoteCodec.decode(legacy, missing).recordingContext)
    }

    @Test
    fun aFullRecordingContextRoundTrips() {
        val ctx = RecordingContext(
            startedAtUtcMs = 1_790_400_000_000,
            contextSyncedAtUtcMs = 1_790_400_100_000,
            timezoneId = "America/Los_Angeles",
            timezoneOffsetMinutes = -420,
            latitude = 34.052235,
            longitude = -118.243683,
            locationFixUtcMs = 1_790_399_700_000,
            accuracyMeters = 12.5f,
            approximate = true,
            timeSynchronized = true,
            nearbyAddress = "1st St, Los Angeles, CA",
            geocodingProvider = "android-geocoder",
            geocodedAtUtcMs = 1_790_400_101_000,
        )
        val decoded = NoteCodec.decode(NoteCodec.json(note(NoteOrigin.Phone).copy(recordingContext = ctx)), missing)
        assertEquals(ctx, decoded.recordingContext)
    }

    @Test
    fun timeOnlyAndStaleAndZeroLocationSurviveAsDistinct() {
        // Time-only context: no location, so hasLocation is false and nothing is invented as (0,0).
        val timeOnly = RecordingContext(startedAtUtcMs = 1_790_400_000_000, timezoneId = "UTC")
        val decodedTime = NoteCodec.decode(
            NoteCodec.json(note(NoteOrigin.Phone).copy(recordingContext = timeOnly)), missing,
        ).recordingContext!!
        assertEquals(false, decodedTime.hasLocation)
        assertNull(decodedTime.latitude)
        assertNull(decodedTime.longitude)

        // A real (0,0) fix is zero, not absence.
        val zero = RecordingContext(latitude = 0.0, longitude = 0.0, locationFixUtcMs = 1_790_399_700_000)
        val decodedZero = NoteCodec.decode(
            NoteCodec.json(note(NoteOrigin.Phone).copy(recordingContext = zero)), missing,
        ).recordingContext!!
        assertTrue(decodedZero.hasLocation)
        assertEquals(0.0, decodedZero.latitude!!, 0.0)

        // Stale is a function of an old fix time, not of the value.
        assertTrue(zero.isStale(1_790_399_700_000 + RecordingContext.STALE_FIX_MS))
        assertEquals(false, zero.isStale(1_790_399_700_000 + 60_000))
    }

    @Test
    fun approximateAndAccuracyArePreservedButNeverInvented() {
        val approxOnly = RecordingContext(latitude = 1.0, longitude = 2.0, approximate = true)
        val decoded = NoteCodec.decode(
            NoteCodec.json(note(NoteOrigin.Phone).copy(recordingContext = approxOnly)), missing,
        ).recordingContext!!
        assertTrue(decoded.approximate)
        assertNull(decoded.accuracyMeters)
        assertNull(decoded.nearbyAddress)
    }
}
