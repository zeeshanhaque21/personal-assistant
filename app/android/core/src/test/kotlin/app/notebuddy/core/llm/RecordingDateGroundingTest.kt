package app.notebuddy.core.llm

import app.notebuddy.domain.*
import java.time.Instant
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class RecordingDateGroundingTest {
    private val start = Instant.parse("2026-09-20T14:30:00Z")
    private val savedDefault: TimeZone = TimeZone.getDefault()

    @Before fun saveDefault() {
        // Some cases change the device default; restore it so later tests in the run are unaffected.
        TimeZone.setDefault(savedDefault)
    }

    @After fun restoreDefault() {
        TimeZone.setDefault(savedDefault)
    }

    private fun note(ctx: RecordingContext? = RecordingContext(
        startedAtUtcMs = start.toEpochMilli(), timezoneId = "America/Los_Angeles", timeSynchronized = true,
    )) = Note("date-test", NoteOrigin.Phone, Instant.parse("2026-10-02T14:30:00Z"),
        1000L, null, emptyList(), NoteStatus.READY, null, null, null, recordingContext = ctx)

    /**
     * F4: "tomorrow at ten" must ground to 10:00 in the RECORDING zone whatever the device default is now, and
     * the stamp must carry the offset so the instant survives a later device zone change. The old test asserted
     * only `startsWith("2026-09-21")`, which could not see the 03:00/18:00 corruption the critic reproduced.
     */
    @Test fun delayedProcessingGroundsTomorrowAtRecordingHourInEveryDeviceZone() {
        val anchor = ActionSuggester.recordingDateAnchor(note())
        assertEquals(start.toEpochMilli(), anchor.millis)
        assertEquals("America/Los_Angeles", anchor.zone.id)
        assertFalse(anchor.uncertain)
        listOf("America/Los_Angeles", "UTC", "Asia/Tokyo").forEach { device ->
            TimeZone.setDefault(TimeZone.getTimeZone(device))
            val calls = ActionSuggester.groundDates(anchor.millis, anchor.zone, "Meet tomorrow at ten", listOf(
                ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-10-03T10:00:00-07:00")),
            ))
            assertEquals(
                "device zone $device must still ground to the recording-zone wall clock",
                "2026-09-21T10:00:00-07:00",
                calls.single().params.getValue("begin_time"),
            )
        }
    }

    /** The stamp records the recording-zone offset, so the exact instant is recoverable off-device. */
    @Test fun groundedStampCarriesTheRecordingZoneOffset() {
        val anchor = ActionSuggester.recordingDateAnchor(note())
        val stamped = ActionSuggester.groundDates(anchor.millis, anchor.zone, "Meet tomorrow at ten", listOf(
            ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-10-03T10:00:00")),
        )).single().params.getValue("begin_time")
        // 10:00 America/Los_Angeles on 2026-09-21 is 17:00 UTC.
        assertEquals(Instant.parse("2026-09-21T17:00:00Z"), Instant.parse(stamped))
    }

    @Test fun legacyAndUntrustedTimesAreFlaggedNotPretendedPrecise() {
        assertEquals(note().createdAt.toEpochMilli(), ActionSuggester.recordingDateAnchor(note(null)).millis)
        assertTrue(ActionSuggester.recordingDateAnchor(note(null)).uncertain)
        val ctx = RecordingContext(timezoneOffsetMinutes = -420)
        val anchor = ActionSuggester.recordingDateAnchor(note(ctx))
        assertEquals(-420 * 60 * 1000, anchor.zone.rawOffset)
        assertTrue(anchor.uncertain)
    }

    @Test fun pastOrUncertainActionIsFlaggedWithoutChangingItsPendingStateOrDate() {
        val action = SuggestedAction("a", ActionType.CALENDAR_EVENT,
            mapOf("begin_time" to "2026-09-21T10:00:00-07:00"), ActionTier.CONFIRM, ActionState.PENDING, null)
        val flagged = ActionSuggester.flagActionDates(note(null), listOf(action), Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()).single()
        assertTrue(flagged.evidence!!.contains("uncertain"))
        assertTrue(flagged.evidence!!.contains("past"))
        assertEquals(action.arguments, flagged.arguments)
        assertEquals(ActionState.PENDING, flagged.state)
    }

    /**
     * F4 for the past check: the zone-consistent parse means a nearby-but-past time is still past, and a time
     * that only looks past in a shifted device zone is not. A default-zone parse skewed this comparison.
     */
    @Test fun pastFlagUsesTheRecordingZoneNotTheDeviceZone() {
        val action = SuggestedAction("a", ActionType.CALENDAR_EVENT,
            mapOf("begin_time" to "2026-09-21T10:00:00-07:00"), ActionTier.CONFIRM, ActionState.PENDING, null)
        // 2026-09-21T00:00:00Z is 2026-09-20T17:00 in Los Angeles, so the event is still in the future there.
        val flagged = ActionSuggester.flagActionDates(note(), listOf(action), Instant.parse("2026-09-21T00:00:00Z").toEpochMilli()).single()
        assertFalse("not yet past in the recording zone", flagged.evidence?.contains("past") ?: false)
    }

    /** A confirmed future date must stay unflaggeable: the guard only fires on past or uncertain. */
    @Test fun futureTrustworthyActionIsNotFlagged() {
        val action = SuggestedAction("a", ActionType.CALENDAR_EVENT,
            mapOf("begin_time" to "2027-01-01T10:00:00-08:00"), ActionTier.CONFIRM, ActionState.PENDING, null)
        val flagged = ActionSuggester.flagActionDates(note(), listOf(action), Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()).single()
        assertNull(flagged.evidence)
    }

    /**
     * Critic B2: a present but invalid end, or one not after the begin, must warn even when the begin is fine,
     * otherwise the calendar prefill would open a zero or negative span. A blank end is not a warning.
     */
    @Test fun invalidOrNegativeEndIsFlaggedWhileBlankEndIsNot() {
        val now = Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()
        val invalid = SuggestedAction("a", ActionType.CALENDAR_EVENT,
            mapOf("begin_time" to "2027-01-01T10:00:00-08:00", "end_time" to "garbage"), ActionTier.CONFIRM, ActionState.PENDING, null)
        assertTrue(ActionSuggester.flagActionDates(note(), listOf(invalid), now).single().evidence!!.contains("End time"))
        val negative = SuggestedAction("a", ActionType.CALENDAR_EVENT,
            mapOf("begin_time" to "2027-01-01T10:00:00-08:00", "end_time" to "2027-01-01T09:00:00-08:00"), ActionTier.CONFIRM, ActionState.PENDING, null)
        assertTrue(ActionSuggester.flagActionDates(note(), listOf(negative), now).single().evidence!!.contains("End time"))
        val blankEnd = SuggestedAction("a", ActionType.CALENDAR_EVENT,
            mapOf("begin_time" to "2027-01-01T10:00:00-08:00", "end_time" to ""), ActionTier.CONFIRM, ActionState.PENDING, null)
        assertNull(ActionSuggester.flagActionDates(note(), listOf(blankEnd), now).single().evidence)
    }
}
