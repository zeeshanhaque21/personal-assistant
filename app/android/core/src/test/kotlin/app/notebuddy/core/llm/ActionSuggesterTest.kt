package app.notebuddy.core.llm

import app.notebuddy.domain.ActionTier
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CPU-only tests for the two halves of the SUGGEST reduce/map that decide what a user actually sees: where a
 * long transcript is cut, and which repeated tool calls collapse into one card.
 *
 * No device and no model: a 3-hour recording is hundreds of turns and the model answers per window, so the
 * failures that reach the user are a window that cuts a sentence in half and a card that appears five times.
 */
class ActionSuggesterTest {

    private fun turn(speakerId: Int, startMs: Long, endMs: Long, text: String) =
        SpeakerSegment(speakerId, startMs, endMs, text)

    private fun transcript(vararg segments: SpeakerSegment): Transcript {
        val words = segments.map { Word(it.text, it.startMs, it.endMs, it.speakerId) }
        return Transcript(
            text = segments.joinToString(" ") { it.text },
            words = words,
            segments = segments.toList(),
            speakers = emptyList(),
            asrModel = "test",
            diarizationModel = "test",
            processingMs = 0,
        )
    }

    /** A short note is one window, which is the common case and must not be fragmented. */
    @Test
    fun shortTranscriptIsOneWindow() {
        val t = transcript(
            turn(0, 0, 4_000, "Morning."),
            turn(1, 4_000, 9_000, "Morning. Let us meet next Tuesday at three."),
        )
        val windows = ActionSuggester.windows(t)
        assertEquals(1, windows.size)
        assertEquals(0L, windows.single().startMs)
        assertEquals(9_000L, windows.single().endMs)
        assertTrue(windows.single().text.contains("next Tuesday at three"))
    }

    /**
     * 10 minutes is the plan's window (Q5). The cut lands on a speaker turn, not on the clock: the window
     * closes at the last turn that still fits, so a turn is never split across two windows.
     */
    @Test
    fun longTranscriptCutsAtSpeakerTurn() {
        val minute = 60_000L
        val t = transcript(
            turn(0, 0, 9 * minute, "Speaker one for nine minutes."),
            // Ends past the 10-minute mark: it starts the next window instead of being cut in half.
            turn(1, 9 * minute, 11 * minute, "Speaker two crosses the boundary."),
            turn(0, 11 * minute, 12 * minute, "Speaker one closes."),
        )
        val windows = ActionSuggester.windows(t)
        assertEquals(2, windows.size)
        assertEquals(0L, windows[0].startMs)
        assertEquals(9 * minute, windows[0].endMs)
        assertTrue(windows[0].text.contains("Speaker one for nine minutes."))
        assertEquals(9 * minute, windows[1].startMs)
        assertEquals(12 * minute, windows[1].endMs)
        assertTrue(windows[1].text.contains("crosses the boundary"))
        assertTrue(windows[1].text.contains("Speaker one closes"))
        // Every turn appears exactly once across the windows, and never in two.
        val joined = windows.joinToString(" ") { it.text }
        assertEquals(1, joined.split("Speaker one for nine minutes.").size - 1)
        assertEquals(1, joined.split("crosses the boundary").size - 1)
        assertEquals(1, joined.split("Speaker one closes").size - 1)
    }

    /** A transcript with words but no diarization falls back to one window over the whole text. */
    @Test
    fun wordsWithoutSegmentsStillWindows() {
        val t = Transcript(
            text = "no speaker labels here",
            words = listOf(Word("no", 0, 100, null), Word("speaker", 100, 200, null)),
            segments = emptyList(),
            speakers = emptyList(),
            asrModel = "test",
            diarizationModel = "none",
            processingMs = 0,
        )
        val windows = ActionSuggester.windows(t)
        assertEquals(1, windows.size)
        assertEquals(200L, windows.single().endMs)
    }

    /** Same meeting asked for in two windows = one card; two different meetings = two cards. */
    @Test
    fun mergeDedupesSameIntentAndPrimary() {
        val calls = listOf(
            ActionSuggester.RawCall("create_calendar_event", mapOf("title" to "Sync", "begin_time" to "2026-09-29T15:00:00")),
            ActionSuggester.RawCall("create_calendar_event", mapOf("title" to "sync", "begin_time" to "2026-09-29T15:00:00")),
            ActionSuggester.RawCall("create_calendar_event", mapOf("title" to "Dentist", "begin_time" to "2026-10-02T09:00:00")),
            ActionSuggester.RawCall("send_email", mapOf("extra_email" to "sam@example.com")),
        )
        val merged = ActionSuggester.merge("note-1", calls)
        assertEquals(3, merged.size)
        assertEquals(listOf("Sync", "Dentist"), merged.filter { it.type == ActionType.CALENDAR_EVENT }.map { it.arguments["title"] })
        assertEquals(ActionType.EMAIL_DRAFT, merged.last().type)
    }

    /**
     * The id is a function of the note and the dedupe key only, so re-running SUGGEST rebuilds the same cards
     * and the DONE/DISMISSED state the user set survives (the UI matches on id).
     */
    @Test
    fun mergeIdsAreStableAndNoteScoped() {
        val call = ActionSuggester.RawCall("set_alarm", mapOf("hour" to "7", "minutes" to "30"))
        val first = ActionSuggester.merge("note-1", listOf(call)).single().id
        val again = ActionSuggester.merge("note-1", listOf(call)).single().id
        val otherNote = ActionSuggester.merge("note-2", listOf(call)).single().id
        assertEquals(first, again)
        assertNotEquals(first, otherNote)
    }

    /** Unknown intents and unparseable calls are dropped rather than shipped as an empty card. */
    @Test
    fun mergeDropsUnknownIntents() {
        val merged = ActionSuggester.merge(
            "note-1",
            listOf(
                ActionSuggester.RawCall("delete_everything", mapOf("x" to "y")),
                ActionSuggester.RawCall("share_text", mapOf("text" to "the budget")),
            ),
        )
        assertEquals(1, merged.size)
        assertEquals(ActionType.SHARE, merged.single().type)
    }

    /** Q16 tiers: only the alarm executes silently; prefilled screens need the tap that the tier names. */
    @Test
    fun tiersFollowQ16() {
        assertEquals(ActionTier.CONFIRM_SILENT, ActionSuggester.tierOf(DeviceAction.SET_ALARM))
        assertEquals(ActionTier.CONFIRM, ActionSuggester.tierOf(DeviceAction.CREATE_CALENDAR_EVENT))
        assertEquals(ActionTier.CONFIRM, ActionSuggester.tierOf(DeviceAction.SEND_EMAIL))
        assertEquals(ActionTier.CONFIRM, ActionSuggester.tierOf(DeviceAction.SEND_SMS))
        assertEquals(ActionTier.CONFIRM, ActionSuggester.tierOf(DeviceAction.ADD_CONTACT))
        assertEquals(ActionTier.CONFIRM, ActionSuggester.tierOf(DeviceAction.SHOW_MAP))
        assertEquals(ActionTier.CONFIRM, ActionSuggester.tierOf(DeviceAction.SHARE_TEXT))
    }

    /** The domain type is what the UI draws its icon and button from, so each intent maps to one. */
    @Test
    fun typesMapEveryIntent() {
        assertEquals(ActionType.CALENDAR_EVENT, ActionSuggester.typeOf(DeviceAction.CREATE_CALENDAR_EVENT))
        assertEquals(ActionType.EMAIL_DRAFT, ActionSuggester.typeOf(DeviceAction.SEND_EMAIL))
        assertEquals(ActionType.SMS_DRAFT, ActionSuggester.typeOf(DeviceAction.SEND_SMS))
        assertEquals(ActionType.CONTACT, ActionSuggester.typeOf(DeviceAction.ADD_CONTACT))
        assertEquals(ActionType.ALARM_TIMER, ActionSuggester.typeOf(DeviceAction.SET_ALARM))
        assertEquals(ActionType.MAPS, ActionSuggester.typeOf(DeviceAction.SHOW_MAP))
        assertEquals(ActionType.SHARE, ActionSuggester.typeOf(DeviceAction.SHARE_TEXT))
        assertEquals(ActionType.REMINDER, ActionSuggester.typeOf(DeviceAction.SCHEDULE_NOTIFICATION))
    }

    /**
     * Q19: a reminder is the in-app notification *and* a calendar event. The pairing is derived in the
     * reduce, so the model still emits one call - which is what the frozen eval scores.
     */
    @Test
    fun reminderYieldsNotificationAndCalendarEvent() {
        val merged = ActionSuggester.merge(
            "note-1",
            listOf(ActionSuggester.RawCall("schedule_notification", mapOf("title" to "Call the bank", "begin_time" to "2026-09-29T09:00:00"))),
        )
        assertEquals(2, merged.size)
        assertEquals(ActionType.REMINDER, merged[0].type)
        assertEquals(ActionType.CALENDAR_EVENT, merged[1].type)
        assertEquals("Call the bank", merged[1].arguments["title"])
        assertEquals(ActionTier.CONFIRM, merged[1].tier)
    }

    /** The derived card must not collide with a calendar event the model asked for itself. */
    @Test
    fun derivedCalendarEventDoesNotDuplicateARealOne() {
        val merged = ActionSuggester.merge(
            "note-1",
            listOf(
                ActionSuggester.RawCall("create_calendar_event", mapOf("title" to "Call the bank")),
                ActionSuggester.RawCall("schedule_notification", mapOf("title" to "Call the bank")),
            ),
        )
        assertEquals(2, merged.size)
        assertEquals(listOf(ActionType.CALENDAR_EVENT, ActionType.REMINDER), merged.map { it.type })
    }

    /**
     * A transcript that asks for two things must yield two cards. The on-device proof produced only the
     * calendar card for "meet next Tuesday ... and email Sam the budget draft": the skill said "at most one
     * phone action", so the model dropped the email. Two calls in, two cards out.
     */
    @Test
    fun meetingAndEmailYieldTwoCards() {
        val merged = ActionSuggester.merge(
            "note-1",
            listOf(
                ActionSuggester.RawCall(
                    "create_calendar_event",
                    mapOf("title" to "Budget review", "begin_time" to "2026-09-29T15:00:00", "end_time" to "2026-09-29T16:00:00", "location" to "small meeting room"),
                ),
                ActionSuggester.RawCall(
                    "send_email",
                    mapOf("extra_email" to "sam@example.com", "extra_subject" to "Budget draft", "extra_text" to "Sending the budget draft before Tuesday."),
                ),
            ),
        )
        assertEquals(2, merged.size)
        assertEquals(listOf(ActionType.CALENDAR_EVENT, ActionType.EMAIL_DRAFT), merged.map { it.type })
        assertEquals("small meeting room", merged[0].arguments["location"])
    }

    /**
     * The sweep only asks about a type the words hint at, and only for a window that already produced a call.
     * Both guards exist to stop a leading question from inventing cards: the on-device model says "yes" to
     * "does this ask for a reminder?" on a transcript that never mentions one.
     */
    @Test
    fun sweepIsGatedByHintWords() {
        val words = "Let's put the budget review on the calendar and email Sam the draft."
        assertTrue(ActionSuggester.mentions(words, DeviceAction.SEND_EMAIL))
        assertTrue(ActionSuggester.mentions(words, DeviceAction.CREATE_CALENDAR_EVENT))
        assertTrue(!ActionSuggester.mentions(words, DeviceAction.SET_ALARM))
        assertTrue(!ActionSuggester.mentions(words, DeviceAction.ADD_CONTACT))
        assertTrue(ActionSuggester.mentions("wake me at 6", DeviceAction.SET_ALARM))
        assertTrue(!ActionSuggester.mentions("", DeviceAction.SEND_EMAIL))
    }

    /**
     * The measured bug: with the identical transcript and prompt, the pinned Gemma 4 E2B resolved "next
     * Tuesday" to 2026-09-29 once and to 2026-09-30 (a Wednesday) the next run. The date is snapped to the
     * weekday the transcript named, so the card is right regardless of which one the model picked.
     */
    @Test
    fun wrongWeekdayIsSnappedToTheNamedDay() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L // Sun 2026-09-27 18:22:24 PDT
        val text = "Let's put the budget review on the calendar for next Tuesday at 3pm with Priya."
        val call = ActionSuggester.RawCall(
            "create_calendar_event",
            mapOf("title" to "Budget Review", "begin_time" to "2026-09-30T15:00:00", "end_time" to "2026-09-30T16:00:00"),
        )
        val fixed = ActionSuggester.groundDates(now, zone, text, listOf(call)).single()
        assertEquals("2026-09-29T15:00:00-07:00", fixed.params["begin_time"])
        assertEquals("2026-09-29T16:00:00-07:00", fixed.params["end_time"])
        assertEquals("Budget Review", fixed.params["title"])
    }

    /**
     * A date the model already got right keeps its instant but is re-stamped with its recording-zone offset,
     * so a travelled device reads back the same clock time (F4 residual). A transcript with no relative day
     * changes nothing about the day and likewise only gains the offset. The old name said "untouched", which
     * described the pre-repair pass-through; the value is now deliberately touched (re-stamped) to carry the
     * offset, so the name says so.
     */
    @Test
    fun correctDateAndWeekdaylessTranscriptAreRestampedWithTheRecordingZoneOffset() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L
        val right = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-09-29T15:00:00"))
        assertEquals(
            "2026-09-29T15:00:00-07:00",
            ActionSuggester.groundDates(now, zone, "next Tuesday at 3pm", listOf(right)).single().params["begin_time"],
        )
        val other = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-12-01T09:00:00"))
        assertEquals(
            "2026-12-01T09:00:00-08:00",
            ActionSuggester.groundDates(now, zone, "let's meet at nine on the first of December", listOf(other)).single().params["begin_time"],
        )
    }

    /**
     * "next Tuesday" said on a Tuesday is the Tuesday a week away, not today: the phrase names one day,
     * so a model that answered today is wrong and is moved forward.
     */
    @Test
    fun nextWeekdayOnThatSameWeekdayIsSevenDaysOut() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val tuesday = 1_790_697_600_000L // Tue 2026-09-29 09:00 PDT
        val call = ActionSuggester.RawCall(
            "create_calendar_event",
            mapOf("title" to "Budget Review", "begin_time" to "2026-09-29T15:00:00", "end_time" to "2026-09-29T16:00:00"),
        )
        val fixed = ActionSuggester.groundDates(tuesday, zone, "let's do next Tuesday at 3pm", listOf(call)).single()
        assertEquals("2026-10-06T15:00:00-07:00", fixed.params["begin_time"])
        assertEquals("2026-10-06T16:00:00-07:00", fixed.params["end_time"])
    }

    /** "this Friday" is the coming Friday, the table's first matching line. */
    @Test
    fun thisWeekdayResolvesToTheComingOne() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L // Sun 2026-09-27
        val call = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-09-28T14:00:00"))
        val fixed = ActionSuggester.groundDates(now, zone, "standup this Friday at 2pm", listOf(call)).single()
        assertEquals("2026-10-02T14:00:00-07:00", fixed.params["begin_time"])
    }

    /** "tomorrow" is one specific date, so a model that answered any other day is corrected. */
    @Test
    fun tomorrowGroundsToTheNextDay() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L // Sun 2026-09-27
        val call = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-09-28T09:00:00"))
        assertEquals(
            "2026-09-28T09:00:00-07:00",
            ActionSuggester.groundDates(now, zone, "let's meet at nine tomorrow morning", listOf(call)).single().params["begin_time"],
        )
        val wrong = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-12-01T09:00:00"))
        assertEquals(
            "2026-09-28T09:00:00-07:00",
            ActionSuggester.groundDates(now, zone, "let's meet at nine tomorrow morning", listOf(wrong)).single().params["begin_time"],
        )
    }

    /** The reminder action is grounded the same way the calendar one is. */
    @Test
    fun remindersAreGroundedToo() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L // Sun 2026-09-27
        val call = ActionSuggester.RawCall("schedule_notification", mapOf("title" to "Call the bank", "begin_time" to "2026-09-28T08:00:00"))
        assertEquals(
            "2026-09-30T08:00:00-07:00",
            ActionSuggester.groundDates(now, zone, "remind me Wednesday morning", listOf(call)).single().params["begin_time"],
        )
    }

    /** Non-calendar calls carry no date and must pass through the grounding untouched. */
    @Test
    fun groundingOnlyTouchesDatedActions() {
        val zone = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val mail = ActionSuggester.RawCall("send_email", mapOf("extra_email" to "sam@example.com"))
        assertEquals(listOf(mail), ActionSuggester.groundDates(1_790_558_545_000L, zone, "email Sam on Tuesday", listOf(mail)))
    }

    /**
     * F4 residual, the failure the lead's 345-test run caught first: a day the model already got right ("nine
     * tomorrow") was returned offset-less, so the runner read it back in whatever zone the device sat in after
     * travel and fired at the wrong instant. The grounded value must carry the recording-zone offset, and the
     * runner must resolve it to the same instant in every device default zone.
     */
    @Test
    fun aCorrectRelativeDateStampsTheRecordingZoneOffsetAndSurvivesTravel() {
        val la = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L // Sun 2026-09-27 in LA
        val call = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-09-28T10:00:00"))
        val grounded = requireNotNull(ActionSuggester.groundDates(now, la, "meet at ten tomorrow", listOf(call)).single().params["begin_time"])
        assertEquals("2026-09-28T10:00:00-07:00", grounded)
        val runnerFormat = app.notebuddy.core.actions.ActionRunnerImpl.reminderFormat()
        val before = java.time.Instant.parse("2026-09-27T00:00:00Z").toEpochMilli()
        val originalZone = java.util.TimeZone.getDefault()
        try {
            listOf("America/Los_Angeles", "UTC", "Asia/Tokyo").forEach { device ->
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(device))
                val at = app.notebuddy.core.actions.ActionRunnerImpl.parseReminderInstant(grounded, runnerFormat, before)
                assertEquals(
                    "device zone $device must read the LA 10:00 as the same instant",
                    java.time.Instant.parse("2026-09-28T17:00:00Z").toEpochMilli(),
                    at,
                )
            }
        } finally {
            java.util.TimeZone.setDefault(originalZone)
        }
    }

    /**
     * The same travel guarantee for a transcript that names no relative day: the model's own explicit date must
     * still gain the recording-zone offset, because the runner cannot otherwise know which zone it meant.
     */
    @Test
    fun anExplicitDateWithNoRelativeDayAlsoStampsTheRecordingZoneOffset() {
        val la = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L
        val call = ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-12-01T09:00:00"))
        val grounded = ActionSuggester.groundDates(now, la, "meet Priya on the first of December", listOf(call)).single().params["begin_time"]
        assertEquals("2026-12-01T09:00:00-08:00", grounded)
    }

    /**
     * An already-offset begin and end that straddle the autumn DST boundary keep their exact instants and their
     * duration: re-stamping an explicit-offset value must preserve the instant, never shift it.
     */
    @Test
    fun explicitOffsetStraddlingDstKeepsItsDuration() {
        val la = java.util.TimeZone.getTimeZone("America/Los_Angeles")
        val now = 1_790_558_545_000L
        val call = ActionSuggester.RawCall(
            "create_calendar_event",
            mapOf("begin_time" to "2026-11-01T00:30:00-07:00", "end_time" to "2026-11-01T02:30:00-08:00"),
        )
        val fixed = ActionSuggester.groundDates(now, la, "meet at seven on the said day", listOf(call)).single()
        assertEquals("2026-11-01T00:30:00-07:00", fixed.params["begin_time"])
        assertEquals("2026-11-01T02:30:00-08:00", fixed.params["end_time"])
    }

    /** A blank reply is no summary; the first speaker turn is shown instead of an empty section. */
    @Test
    fun blankReplyFallsBackToTheFirstTurn() {
        assertEquals(null, ActionSuggester.cleanSummary(null))
        assertEquals(null, ActionSuggester.cleanSummary("   \n\n  "))
        assertEquals("Budget review with Priya next Tuesday.", ActionSuggester.cleanSummary("\"Budget review with Priya next Tuesday.\""))
        assertEquals(
            "Speaker 1: Budget review with Priya next Tuesday.",
            ActionSuggester.firstLineSummary("Speaker 1: Budget review with Priya next Tuesday.\nSpeaker 2: Sounds good."),
        )
    }
}
