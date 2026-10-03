package app.notebuddy.core.actions

import app.notebuddy.core.llm.ActionSuggester
import app.notebuddy.domain.*
import java.time.Instant
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * F3 + F4 regression proof for the date-safety repair.
 *
 * F4: an offset-bearing stamp parsed by the runner must yield the recording-zone instant, not a default-zone
 * one, so a travelled device still fires at the intended time.
 * F3: a reminder whose date is already past must be refused at the scheduling seam - the pure decision the
 * runner calls before it ever reaches [android.app.AlarmManager]. Proving it here needs no AlarmManager.
 */
class DateSafetyRegressionTest {
    private val savedDefault: TimeZone = TimeZone.getDefault()

    @Before fun saveDefault() { TimeZone.setDefault(savedDefault) }
    @After fun restoreDefault() { TimeZone.setDefault(savedDefault) }

    private val format = ActionRunnerImpl.reminderFormat()

    /**
     * F4: the same stamped string resolves to the same instant whatever the device default zone is now. The
     * value is the 17:00 UTC that 10:00 America/Los_Angeles on 2026-09-21 denotes.
     */
    @Test fun runnerReadsOffsetStampAsTheSameInstantInEveryDeviceZone() {
        val now = Instant.parse("2026-09-20T00:00:00Z").toEpochMilli()
        listOf("America/Los_Angeles", "UTC", "Asia/Tokyo", "Europe/Berlin").forEach { device ->
            TimeZone.setDefault(TimeZone.getTimeZone(device))
            val at = ActionRunnerImpl.parseReminderInstant("2026-09-21T10:00:00-07:00", format, now)
            assertEquals(
                "device zone $device must resolve the offset stamp to the recording-zone instant",
                Instant.parse("2026-09-21T17:00:00Z").toEpochMilli(),
                at,
            )
        }
    }

    /** A legacy offset-less stamp is still read in the device zone, the pre-existing contract. */
    @Test fun legacyOffsetlessStampIsReadInTheDeviceZone() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        val now = Instant.parse("2026-09-20T00:00:00Z").toEpochMilli()
        val at = ActionRunnerImpl.parseReminderInstant("2026-09-21T10:00:00", format, now)
        assertEquals(Instant.parse("2026-09-21T17:00:00Z").toEpochMilli(), at)
    }

    /** F3: a past date is refused before scheduling, with an actionable message, never fired at once. */
    @Test fun pastReminderIsRefusedNotScheduled() {
        val now = Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            ActionRunnerImpl.parseReminderInstant("2026-09-21T10:00:00-07:00", format, now)
        }
        assertTrue("message must tell the user what to do", thrown.message!!.contains("past"))
    }

    /** A future date is returned untouched, so an explicitly confirmed valid reminder still works. */
    @Test fun futureReminderIsScheduledAtItsInstant() {
        val now = Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()
        val at = ActionRunnerImpl.parseReminderInstant("2026-10-03T10:00:00-07:00", format, now)
        assertEquals(Instant.parse("2026-10-03T17:00:00Z").toEpochMilli(), at)
    }

    /**
     * A blank time is the model giving no date at all, so the documented one-hour default is kept. A non-blank
     * value that does not strictly parse is an explicit-but-invalid input, not a missing one, so it is refused
     * rather than turned into a silent now+1h alarm (critic D2/D6).
     */
    @Test fun absentTimeKeepsTheOneHourDefault() {
        val now = Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()
        assertEquals(now + ActionRunnerImpl.DEFAULT_EVENT_MS, ActionRunnerImpl.parseReminderInstant("", format, now))
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            ActionRunnerImpl.parseReminderInstant("next Tuesday at three", format, now)
        }
        assertTrue("garbage must refuse, not schedule", thrown.message!!.contains("re-suggest"))
    }

    /**
     * End-to-end of the suggester-to-runner handoff, all Android-free: the suggester stamps an offset and the
     * runner reads back the exact instant; and the suggester's own past flag is present for a past date.
     */
    @Test fun suggesterStampRoundTripsThroughTheRunnerInstant() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val note = Note("n", NoteOrigin.Phone, Instant.parse("2026-10-02T00:00:00Z"), 0L, null, emptyList(),
            NoteStatus.READY, null, null, null,
            recordingContext = RecordingContext(
                startedAtUtcMs = Instant.parse("2026-09-20T14:30:00Z").toEpochMilli(),
                timezoneId = "America/Los_Angeles", timeSynchronized = true,
            ))
        val grounded = ActionSuggester.groundDates(note.recordingContext!!.startedAtUtcMs!!,
            TimeZone.getTimeZone("America/Los_Angeles"), "Meet tomorrow at ten", listOf(
                ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-10-03T10:00:00")),
            )).single().params.getValue("begin_time")
        assertEquals("2026-09-21T10:00:00-07:00", grounded)
        val before = Instant.parse("2026-09-21T00:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-09-21T17:00:00Z").toEpochMilli(),
            ActionRunnerImpl.parseReminderInstant(grounded, format, before))
        // And once that moment has passed, the same string is refused.
        val after = Instant.parse("2026-09-22T00:00:00Z").toEpochMilli()
        assertThrows(IllegalArgumentException::class.java) {
            ActionRunnerImpl.parseReminderInstant(grounded, format, after)
        }
    }

    /**
     * Critic D1/D2: the shared strict parser accepts the shapes the on-device model actually emits, and returns
     * Invalid for an out-of-range field or a trailing token rather than rolling it forward.
     */
    @Test fun strictParserAcceptsRealShapesAndRejectsRolledOnes() {
        // Accepted shapes resolve to an instant, not null.
        assertNotNull(StrictDate.parse("2026-10-03 10:00:00"))
        assertNotNull(StrictDate.parse("2026-10-03"))
        assertNotNull(StrictDate.parse("2026-10-03T10:00"))
        assertNotNull(StrictDate.parse("2026-10-03T10:00:00"))
        assertNotNull(StrictDate.parse("2026-10-03T10:00:00Z"))
        assertNotNull(StrictDate.parse("2026-10-03T10:00:00-07:00"))
        assertNotNull(StrictDate.parse("2026-10-03T10:00:00-0700"))
        assertNotNull(StrictDate.parse("2026-10-03T10:00:00.000-08:00"))
        // Invalid shapes are refused, never silently rolled.
        assertEquals(StrictDate.Result.Invalid, StrictDate.parse("2026-02-31T10:00:00"))
        assertEquals(StrictDate.Result.Invalid, StrictDate.parse("2026-10-03T25:61:00"))
        assertEquals(StrictDate.Result.Invalid, StrictDate.parse("2026-10-03T10:00:00banana"))
        assertEquals(StrictDate.Result.Invalid, StrictDate.parse(""))
        assertEquals(StrictDate.Result.Invalid, StrictDate.parse(null))
    }

    /** An explicit offset is authoritative and must not be re-read in the device zone. */
    @Test fun explicitOffsetWinsOverTheDeviceZone() {
        val r = StrictDate.parse("2026-10-03T10:00:00-07:00")
        assertTrue(r is StrictDate.Result.Instant)
        val la = Instant.parse("2026-10-03T17:00:00Z").toEpochMilli()
        assertEquals(la, (r as StrictDate.Result.Instant).millis)
        assertTrue(StrictDate.hasExplicitOffset("2026-10-03T10:00:00-07:00"))
        assertTrue(StrictDate.hasExplicitOffset("2026-10-03T10:00:00Z"))
        assertTrue(!StrictDate.hasExplicitOffset("2026-10-03T10:00:00"))
    }

    /**
     * Critic D4: a wall time inside a spring-forward gap does not exist in the recording zone and must resolve
     * to null (kept uncertain), and a fall-back overlap is reported as ambiguous rather than silently picking an
     * occurrence.
     */
    @Test fun dstGapIsRejectedAndOverlapIsAmbiguous() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        // 2026-03-08 02:30 local does not exist (the clock jumps 02:00 -> 03:00).
        val gap = StrictDate.Result.Wall(2026, 2, 8, 2, 30, 0)
        assertEquals(StrictDate.ZoneProblem.NONEXISTENT, StrictDate.zoneProblem(gap, la))
        assertNull(StrictDate.resolve(gap, la))
        // 2026-11-01 01:30 local happens twice (the clock falls back 02:00 -> 01:00).
        val overlap = StrictDate.Result.Wall(2026, 10, 1, 1, 30, 0)
        assertEquals(StrictDate.ZoneProblem.AMBIGUOUS, StrictDate.zoneProblem(overlap, la))
        assertNull(StrictDate.resolve(overlap, la))
        // A normal time still resolves.
        val normal = StrictDate.Result.Wall(2026, 9, 3, 10, 0, 0)
        assertEquals(StrictDate.ZoneProblem.NONE, StrictDate.zoneProblem(normal, la))
        assertNotNull(StrictDate.resolve(normal, la))
    }

    /**
     * An invalid begin must not be grounded: the suggester leaves the model's own string so the date flag keeps
     * it uncertain, rather than stamping a rolled-forward instant (critic D2).
     */
    @Test fun suggesterLeavesAnInvalidBeginUnstamped() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val now = Instant.parse("2026-09-27T17:00:00Z").toEpochMilli()
        listOf("2026-02-31T10:00:00", "2026-10-03T25:61:00", "2026-10-03T10:00:00banana").forEach { bad ->
            val out: String? = ActionSuggester.groundDates(now, la, "meet tomorrow", listOf(
                ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to bad)),
            )).single().params["begin_time"]
            assertEquals("invalid input must be left as-is, not stamped", bad, out)
        }
    }

    /** A travelling device must read an already-correct grounded day as the same instant (critic F4 travel). */
    @Test fun alreadyCorrectGroundedDaySurvivesTravel() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val now = Instant.parse("2026-09-27T17:00:00Z").toEpochMilli() // Sun 27 Sep LA morning
        val grounded: String = ActionSuggester.groundDates(now, la, "meet at ten tomorrow", listOf(
            ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-09-28T10:00:00")),
        )).single().params.getValue("begin_time")
        assertEquals("2026-09-28T10:00:00-07:00", grounded)
        val before = Instant.parse("2026-09-27T00:00:00Z").toEpochMilli()
        listOf("America/Los_Angeles", "UTC", "Asia/Tokyo").forEach { device ->
            TimeZone.setDefault(TimeZone.getTimeZone(device))
            assertEquals(
                "device zone $device must read the LA 10:00 as the same instant",
                Instant.parse("2026-09-28T17:00:00Z").toEpochMilli(),
                ActionRunnerImpl.parseReminderInstant(grounded, format, before),
            )
        }
        TimeZone.setDefault(la)
    }

    /**
     * Critic D3: an overnight pairing (23:00 -> 01:00 next day) keeps a positive span when the transcript's
     * relative day shifts both endpoints by the same calendar-day delta.
     */
    @Test fun overnightEndKeepsItsOwnNextDayOnShift() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val now = Instant.parse("2026-09-27T17:00:00Z").toEpochMilli() // Sun 27 Sep LA
        val fixed = ActionSuggester.groundDates(now, la, "standup tomorrow night", listOf(
            ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-09-27T23:00:00", "end_time" to "2026-09-28T01:00:00")),
        )).single()
        assertEquals("2026-09-28T23:00:00-07:00", fixed.params.getValue("begin_time"))
        assertEquals("2026-09-29T01:00:00-07:00", fixed.params.getValue("end_time"))
    }

    /**
     * Critic B1: the shift delta must be applied to BOTH endpoints whether or not either carries an explicit
     * offset, so an explicit begin and end on a wrong day keep their true span instead of splitting into a
     * bogus multi-day gap.
     */
    @Test fun explicitBeginAndEndShiftByTheSameDelta() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val now = Instant.parse("2026-09-20T17:00:00Z").toEpochMilli() // Sun 20 Sep LA
        listOf(
            Triple("2026-10-03T10:00:00-07:00", "2026-10-03T11:30:00-07:00", 90L),
            Triple("2026-10-03T23:00:00-07:00", "2026-10-04T01:00:00-07:00", 120L),
            Triple("2026-10-03T10:00:00", "2026-10-03T11:30:00-07:00", 90L),
            Triple("2026-10-03T10:00:00-07:00", "2026-10-03T11:30:00", 90L),
        ).forEach { (b, e, want) ->
            val fixed = ActionSuggester.groundDates(now, la, "let's meet tomorrow", listOf(
                ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to b, "end_time" to e)),
            )).single()
            val begin = java.time.OffsetDateTime.parse(fixed.params.getValue("begin_time"))
            val end = java.time.OffsetDateTime.parse(fixed.params.getValue("end_time"))
            assertEquals("span for $b -> $e must stay $want min", want, java.time.Duration.between(begin, end).toMinutes())
        }
    }

    /**
     * Critic B2: the calendar prefill refuses an explicit invalid begin or end and an end not after the begin,
     * while a blank value keeps the documented default.
     */
    @Test fun calendarRangeRefusesInvalidAndKeepsBlankDefault() {
        val fmt = ActionRunnerImpl.reminderFormat()
        val now = Instant.parse("2026-10-03T00:00:00Z").toEpochMilli()
        assertThrows(IllegalArgumentException::class.java) {
            ActionRunnerImpl.calendarRange("garbage", "2026-10-03T11:00:00", now, fmt)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionRunnerImpl.calendarRange("2026-10-03T10:00:00", "garbage", now, fmt)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionRunnerImpl.calendarRange("2026-10-03T10:00:00", "2026-10-03T09:00:00", now, fmt)
        }
        val (b, e) = ActionRunnerImpl.calendarRange("", "2026-10-03T11:00:00-07:00", now, fmt)
        assertEquals(now, b)
        assertEquals(Instant.parse("2026-10-03T18:00:00Z").toEpochMilli(), e)
    }

    /** Critic B3: a shift that lands on a DST gap or overlap leaves the value raw, not a guessed instant. */
    @Test fun shiftOntoDstGapOrOverlapStaysRaw() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val gap = ActionSuggester.groundDates(
            Instant.parse("2027-03-13T17:00:00Z").toEpochMilli(), la, "meet tomorrow",
            listOf(ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2027-03-20T02:30:00"))),
        ).single()
        assertEquals("a gap target must stay raw", "2027-03-20T02:30:00", gap.params.getValue("begin_time"))
        val overlap = ActionSuggester.groundDates(
            Instant.parse("2026-10-31T17:00:00Z").toEpochMilli(), la, "meet tomorrow",
            listOf(ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "2026-11-07T01:30:00"))),
        ).single()
        assertEquals("an overlap target must stay raw", "2026-11-07T01:30:00", overlap.params.getValue("begin_time"))
    }

    /** Critic B4: a time-only begin is anchored to the recording day, not the day the note was processed. */
    @Test fun timeOnlyBeginAnchorsToTheRecordingDay() {
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val recorded = Instant.parse("2026-09-20T17:00:00Z").toEpochMilli() // 20 Sep LA, processed later
        val fixed = ActionSuggester.groundDates(recorded, la, "see you at the cafe",
            listOf(ActionSuggester.RawCall("create_calendar_event", mapOf("begin_time" to "10:00")))).single()
        assertEquals("2026-09-20T10:00:00-07:00", fixed.params.getValue("begin_time"))
    }

    /** Critic B5: named zones, a two-digit year and a loose fraction are refused, never a guessed instant. */
    @Test fun namedZonesAndLooseShapesAreRefused() {
        listOf(
            "2026-10-03T10:00:00 PST", "2026-10-03T10:00:00CST",
            "2026-10-03T10:00:00IST", "2026-10-03T10:00:00BST",
            "26-10-03T10:00:00", "2026-10-03T10:00:00.5",
        ).forEach { bad ->
            assertEquals("$bad must be Invalid", StrictDate.Result.Invalid, StrictDate.parse(bad))
        }
        // The approved numeric shapes still parse.
        assertTrue(StrictDate.parse("2026-10-03T10:00:00Z") is StrictDate.Result.Instant)
        assertTrue(StrictDate.parse("2026-10-03T10:00:00-07:00") is StrictDate.Result.Instant)
        assertTrue(StrictDate.parse("2026-10-03T10:00:00-0700") is StrictDate.Result.Instant)
        assertTrue(StrictDate.parse("2026-10-03T10:00:00.123-07:00") is StrictDate.Result.Instant)
    }

    /**
     * Critic B3: when a nonzero shift cannot place an endpoint in the recording zone (a DST gap or overlap), the
     * whole pairing stays as the model wrote it and the card still warns. The production chain is exercised, not
     * just [ActionSuggester.groundDates], so the uncertainty reaches the action the UI reads.
     */
    private fun laNote(recMillis: Long) = Note("n", NoteOrigin.Phone, Instant.ofEpochMilli(recMillis), 1000L,
        null, emptyList(), NoteStatus.READY, null, null, null,
        recordingContext = RecordingContext(startedAtUtcMs = recMillis, timezoneId = "America/Los_Angeles",
            timeSynchronized = true))

    private fun flagged(text: String, begin: String, end: String?, recIso: String, flagIso: String): SuggestedAction {
        val params = mutableMapOf("title" to "T", "begin_time" to begin)
        if (end != null) params["end_time"] = end
        val rec = Instant.parse(recIso).toEpochMilli()
        val la = TimeZone.getTimeZone("America/Los_Angeles")
        val grounded = ActionSuggester.groundDates(rec, la, text, listOf(ActionSuggester.RawCall("create_calendar_event", params)))
        val merged = ActionSuggester.merge("n", grounded)
        return ActionSuggester.flagActionDates(laNote(rec), merged, Instant.parse(flagIso).toEpochMilli()).single()
    }

    @Test fun shiftOntoDstGapOrOverlapKeepsRawPairAndWarns() {
        // Spring gap day 2027-03-14 (02:00 -> 03:00); fall overlap day 2026-11-01 (01:00 twice).
        val gap = flagged("Meet tomorrow", "2027-03-20T02:30:00", null, "2027-03-13T17:00:00Z", "2027-03-13T17:00:00Z")
        assertEquals("2027-03-20T02:30:00", gap.arguments.getValue("begin_time"))
        assertTrue(gap.evidence!!.contains("uncertain"))
        val overlap = flagged("Meet tomorrow", "2026-11-07T01:30:00", null, "2026-10-31T17:00:00Z", "2026-10-31T17:00:00Z")
        assertEquals("2026-11-07T01:30:00", overlap.arguments.getValue("begin_time"))
        assertTrue(overlap.evidence!!.contains("uncertain"))
        // An explicit-offset begin that shifts onto the gap also keeps raw and warns.
        val explicit = flagged("Meet tomorrow", "2027-03-13T02:30:00-08:00", null, "2027-03-13T17:00:00Z", "2027-03-13T17:00:00Z")
        assertEquals("2027-03-13T02:30:00-08:00", explicit.arguments.getValue("begin_time"))
        assertTrue(explicit.evidence!!.contains("uncertain"))
    }

    @Test fun mixedEndpointOntoGapStaysAtomicAndWarnsWithNoBogusSpan() {
        // Begin fine, END onto the gap: both must stay on the model's own day (no single-endpoint shift), and the
        // warning must be present so the card never opens a six-day span.
        val endGap = flagged("Meet tomorrow", "2027-03-20T01:00:00", "2027-03-20T02:30:00", "2027-03-13T17:00:00Z", "2027-03-01T00:00:00Z")
        assertEquals("2027-03-20T01:00:00", endGap.arguments.getValue("begin_time"))
        assertEquals("2027-03-20T02:30:00", endGap.arguments.getValue("end_time"))
        assertTrue(endGap.evidence!!.contains("uncertain"))
        // Begin onto the gap, end fine: same atomic rule.
        val beginGap = flagged("Meet tomorrow", "2027-03-20T02:30:00", "2027-03-20T03:30:00", "2027-03-13T17:00:00Z", "2027-03-01T00:00:00Z")
        assertEquals("2027-03-20T02:30:00", beginGap.arguments.getValue("begin_time"))
        assertEquals("2027-03-20T03:30:00", beginGap.arguments.getValue("end_time"))
        assertTrue(beginGap.evidence!!.contains("uncertain"))
    }

    @Test fun aBlankOptionalEndDoesNotAbandonTheGroundedStart() {
        for (end in listOf("", "   ")) {
            val action = flagged("Meet tomorrow at ten", "2026-10-03T10:00:00", end,
                "2026-09-20T17:00:00Z", "2026-09-20T15:00:00Z")
            assertEquals("2026-09-21T10:00:00-07:00", action.arguments.getValue("begin_time"))
            assertEquals(end, action.arguments.getValue("end_time"))
            assertNull(action.evidence)
        }
    }

    /** A normal shift still stamps the named day with the recording-zone offset and leaves no uncertainty. */
    @Test fun aValidShiftIsStillStampedAndSilent() {
        val old = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            val a = flagged("Meet tomorrow", "2026-10-03T10:00:00", "2026-10-03T11:00:00", "2026-09-20T17:00:00Z", "2026-09-20T15:00:00Z")
            assertEquals("2026-09-21T10:00:00-07:00", a.arguments.getValue("begin_time"))
            assertEquals("2026-09-21T11:00:00-07:00", a.arguments.getValue("end_time"))
            assertNull(a.evidence)
        } finally {
            TimeZone.setDefault(old)
        }
    }
}
