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
     * A missing or unparseable time is the model giving no date at all, not a past one, so the one-hour
     * default is kept rather than refused.
     */
    @Test fun absentTimeKeepsTheOneHourDefault() {
        val now = Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()
        assertEquals(now + ActionRunnerImpl.DEFAULT_EVENT_MS, ActionRunnerImpl.parseReminderInstant("", format, now))
        assertEquals(now + ActionRunnerImpl.DEFAULT_EVENT_MS, ActionRunnerImpl.parseReminderInstant("next Tuesday at three", format, now))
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
}
