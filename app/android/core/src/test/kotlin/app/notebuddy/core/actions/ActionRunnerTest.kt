package app.notebuddy.core.actions

import app.notebuddy.core.llm.ActionSuggester
import app.notebuddy.core.llm.DeviceAction
import app.notebuddy.domain.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * CPU-only tests for the two pure decisions in the intent runner: what time an action means, and that the
 * type the suggester stored still maps to an intent that can run it.
 *
 * The failure these guard against reaches the user as a dead card: the suggester writes an [ActionType], the
 * runner looks it up in a second table, and a rename in one table without the other compiles and then does
 * nothing when tapped.
 */
class ActionRunnerTest {

    private val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    @Test
    fun everySuggesterTypeMapsToAnIntent() {
        // Each intent the suggester can emit must round-trip: intent -> type -> intent.
        listOf(
            DeviceAction.CREATE_CALENDAR_EVENT,
            DeviceAction.SEND_EMAIL,
            DeviceAction.SEND_SMS,
            DeviceAction.ADD_CONTACT,
            DeviceAction.SET_ALARM,
            DeviceAction.SHOW_MAP,
            DeviceAction.SHARE_TEXT,
            DeviceAction.SCHEDULE_NOTIFICATION,
        ).forEach { action ->
            val type = ActionSuggester.typeOf(action)
            assertEquals("$action does not round-trip through $type", action, ActionRunnerImpl.deviceActionFor(type))
        }
    }

    /** The informational intents need no target app, so the runner deliberately returns null for them. */
    @Test
    fun summarizeTypeHasNoIntent() {
        assertNull(ActionRunnerImpl.deviceActionFor(ActionType.SUMMARIZE))
    }

    /** The skill asks for `yyyy-MM-dd'T'HH:mm:ss`; that is the format the calendar extras need. */
    @Test
    fun parsesTheSkillFormat() {
        val parsed = ActionRunnerImpl.parseTimestamp("2026-09-29T15:00:00", format)
        assertNotNull(parsed)
        assertEquals(parsed, SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).parse("2026-09-29T15:00:00")?.time)
    }

    /**
     * Models drift off the requested format. A near miss must still produce a time, because the alternative is
     * a calendar event silently scheduled an hour from now instead of next Tuesday at three.
     */
    @Test
    fun parsesNearMissFormats() {
        val expected = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).parse("2026-09-29T15:00:00")!!.time
        listOf(
            "2026-09-29 15:00:00",
            "2026-09-29T15:00",
            "2026-09-29 15:00",
        ).forEach { text ->
            assertEquals("failed on $text", expected, ActionRunnerImpl.parseTimestamp(text, format))
        }
        // A date alone is midnight, which is a real instant the calendar can open on.
        val dateOnly = ActionRunnerImpl.parseTimestamp("2026-09-29", format)
        assertNotNull(dateOnly)
        assertEquals("2026-09-29T00:00:00", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(dateOnly!!))
    }

    /** Garbage yields null so the caller can substitute its default rather than throwing on a tap. */
    @Test
    fun unparseableTimeIsNull() {
        assertNull(ActionRunnerImpl.parseTimestamp("", format))
        assertNull(ActionRunnerImpl.parseTimestamp("next Tuesday at three", format))
    }
}
