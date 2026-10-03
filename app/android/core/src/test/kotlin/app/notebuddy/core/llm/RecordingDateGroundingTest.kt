package app.notebuddy.core.llm

import app.notebuddy.domain.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class RecordingDateGroundingTest {
    private val start = Instant.parse("2026-09-20T14:30:00Z")
    private fun note(ctx: RecordingContext? = RecordingContext(
        startedAtUtcMs = start.toEpochMilli(), timezoneId = "America/Los_Angeles", timeSynchronized = true,
    )) = Note("date-test", NoteOrigin.Phone, Instant.parse("2026-10-02T14:30:00Z"),
        1000L, null, emptyList(), NoteStatus.READY, null, null, null, recordingContext = ctx)

    @Test fun delayedProcessingGroundsTomorrowAtRecordingDateAndTimezone() {
        val anchor = ActionSuggester.recordingDateAnchor(note())
        assertEquals(start.toEpochMilli(), anchor.millis)
        assertEquals("America/Los_Angeles", anchor.zone.id)
        assertFalse(anchor.uncertain)
        val calls = ActionSuggester.groundDates(anchor.millis, anchor.zone, "Meet tomorrow at ten", listOf(
            ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-10-03T10:00:00-07:00")),
        ))
        assertTrue(calls.single().params.getValue("begin_time").startsWith("2026-09-21"))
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
}
