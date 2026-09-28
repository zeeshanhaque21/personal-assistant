package app.notebuddy.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * The calendar table the skill prints (plan Q26 "relative dates"). The pinned Gemma 4 E2B gets "next Tuesday"
 * wrong when the prompt carries only today's date - it answers with a date in the past - and right when the
 * next days are printed for it. This test pins the table itself: the weekday printed next to each date, the
 * day the list starts, and that a "next <weekday>" lookup has somewhere to land.
 */
class ActionSkillCalendarTest {

    private val utc = TimeZone.getTimeZone("UTC")

    /** 2026-09-27T10:30:00Z is a Sunday, the anchor the device proof and the bench both ran against. */
    private val sunday = 1790505000000L

    @Test
    fun `starts today and names each weekday correctly`() {
        val lines = ActionSkill.calendar(sunday, utc).lines()
        assertEquals(11, lines.size)
        assertEquals("- Sunday 2026-09-27", lines.first())
        assertEquals("- Tuesday 2026-09-29", lines[2])
        assertEquals("- Friday 2026-10-02", lines[5])
        assertEquals("- Wednesday 2026-10-07", lines.last())
    }

    @Test
    fun `every printed date falls on the weekday it is labelled with`() {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = utc }
        val name = java.text.SimpleDateFormat("EEEE", java.util.Locale.US).apply { timeZone = utc }
        for (line in ActionSkill.calendar(sunday, utc).lines()) {
            val (weekday, date) = line.removePrefix("- ").split(' ')
            assertEquals("line $line", weekday, name.format(format.parse(date)))
        }
    }

    @Test
    fun `a next weekday lookup lands in the future`() {
        val lines = ActionSkill.calendar(sunday, utc).lines()
        // "next Monday" when today is Sunday: the first Monday after today, i.e. tomorrow, not today.
        val monday = lines.drop(1).first { it.startsWith("- Monday") }
        assertEquals("- Monday 2026-09-28", monday)
        assertTrue("table must not start in the past", lines.first().endsWith("2026-09-27"))
    }
}
