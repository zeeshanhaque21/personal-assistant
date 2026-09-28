package app.notebuddy.core.actions

import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The card's date line. It reaches the user as the only description of when an event lands, and the failure
 * mode it guards is silent: the raw ISO string the model emits (`2026-09-29T15:00:00`) is still readable, so
 * nothing crashes and nobody notices the card is showing machine output.
 */
class EventWhenTest {

    private lateinit var zone: TimeZone

    @Before fun pinZone() {
        zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
    }

    @After fun restoreZone() = TimeZone.setDefault(zone)

    @Test fun oneMeridiemWhenBothEndsShareIt() {
        assertEquals("Tue 29 Sep, 3:00-4:00 PM", eventWhen("2026-09-29T15:00:00", "2026-09-29T16:00:00"))
    }

    /** A range crossing noon cannot collapse: `11:30-1:00 PM` would read as an 11:30 PM start. */
    @Test fun bothMeridiemsWhenTheRangeCrossesNoon() {
        assertEquals("Tue 29 Sep, 11:30 AM-1:00 PM", eventWhen("2026-09-29T11:30:00", "2026-09-29T13:00:00"))
    }

    /** A reminder has no end time, so it prints a single clock value. */
    @Test fun startOnlyWhenThereIsNoEnd() {
        assertEquals("Tue 29 Sep, 3:00 PM", eventWhen("2026-09-29T15:00:00", null))
    }

    /** Anything the model writes that is not the requested format falls back to the raw string, not a crash. */
    @Test fun unparseableTimesAreNull() {
        assertNull(eventWhen("next Tuesday at three", "2026-09-29T16:00:00"))
        assertNull(eventWhen("", null))
        assertNull(eventWhen(null, null))
    }
}
