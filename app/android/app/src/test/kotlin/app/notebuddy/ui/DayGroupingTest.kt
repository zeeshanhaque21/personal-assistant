package app.notebuddy.ui

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class DayGroupingTest {
    private data class Item(val id: String, val at: Instant)

    private fun at(zone: ZoneId, iso: String) = LocalDateTime.parse(iso).atZone(zone).toInstant()

    private fun group(zone: ZoneId, vararg items: Item) =
        Format.groupByDay(items.toList(), zone) { it.at }.map { (date, list) -> date to list.map { it.id } }

    @Test
    fun midnightBoundarySplitsDays() {
        val z = ZoneId.of("America/Los_Angeles")
        val result = group(
            z,
            Item("late", at(z, "2026-09-25T23:59:59")),
            Item("early", at(z, "2026-09-26T00:00:00")),
        )
        assertEquals(
            listOf(LocalDate.of(2026, 9, 26) to listOf("early"), LocalDate.of(2026, 9, 25) to listOf("late")),
            result,
        )
    }

    @Test
    fun unsetDeviceClockGroupsAsUnknownAfterRealDays() {
        val z = ZoneId.of("America/Los_Angeles")
        val result = group(
            z,
            Item("epoch", Instant.EPOCH),
            Item("real", at(z, "2026-09-26T03:00:00")),
        )
        assertEquals(
            listOf(LocalDate.of(2026, 9, 26) to listOf("real"), Format.UNKNOWN_DAY to listOf("epoch")),
            result,
        )
        assertEquals("Date unknown", Format.dayLabel(Format.UNKNOWN_DAY))
        assertEquals("Time unknown", Format.time(Instant.EPOCH))
    }

    @Test
    fun usesLocalDateNotUtc() {
        // 20:00 in Los Angeles is already the next day in UTC; it must still group under the local day.
        val z = ZoneId.of("America/Los_Angeles")
        val result = group(z, Item("evening", at(z, "2026-09-25T20:00:00")))
        assertEquals(listOf(LocalDate.of(2026, 9, 25) to listOf("evening")), result)
    }

    @Test
    fun nonLocalZoneWithHalfHourOffset() {
        // 2026-09-25T19:00Z is 00:30 on the 26th in Kolkata (UTC+5:30).
        val kolkata = ZoneId.of("Asia/Kolkata")
        val i = Item("n", Instant.parse("2026-09-25T19:00:00Z"))
        assertEquals(listOf(LocalDate.of(2026, 9, 26) to listOf("n")), group(kolkata, i))
        assertEquals(listOf(LocalDate.of(2026, 9, 25) to listOf("n")), group(ZoneId.of("UTC"), i))
    }

    @Test
    fun dstFallBackRepeatedHourStaysOnOneDay() {
        // 2026-11-01: 01:30 happens twice in New York; both instants are the same calendar day.
        val z = ZoneId.of("America/New_York")
        val first = Instant.parse("2026-11-01T05:30:00Z") // 01:30 EDT
        val second = Instant.parse("2026-11-01T06:30:00Z") // 01:30 EST
        val midnight = at(z, "2026-11-01T00:00:00")
        val beforeMidnight = at(z, "2026-10-31T23:59:00")
        val result = group(z, Item("b", second), Item("a", first), Item("m", midnight), Item("prev", beforeMidnight))
        assertEquals(
            listOf(LocalDate.of(2026, 11, 1) to listOf("b", "a", "m"), LocalDate.of(2026, 10, 31) to listOf("prev")),
            result,
        )
    }

    @Test
    fun dstSpringForwardDay() {
        // 2026-03-08: 02:00 to 03:00 is skipped in New York; the day is 23 hours long.
        val z = ZoneId.of("America/New_York")
        val result = group(
            z,
            Item("start", at(z, "2026-03-08T00:00:00")),
            Item("end", at(z, "2026-03-08T23:59:59")),
            Item("next", at(z, "2026-03-09T00:00:00")),
        )
        assertEquals(
            listOf(LocalDate.of(2026, 3, 9) to listOf("next"), LocalDate.of(2026, 3, 8) to listOf("start", "end")),
            result,
        )
    }

    @Test
    fun dayLabelsAreRelativeToGivenToday() {
        val today = LocalDate.of(2026, 9, 26)
        assertEquals("Today", Format.dayLabel(today, today))
        assertEquals("Yesterday", Format.dayLabel(today.minusDays(1), today))
        assertEquals("Today", Format.dayLabel(today.plusDays(1), today.plusDays(1)))
    }
}
