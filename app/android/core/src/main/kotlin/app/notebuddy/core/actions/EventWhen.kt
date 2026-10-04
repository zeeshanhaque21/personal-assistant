package app.notebuddy.core.actions

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * A human date line for a suggested event, e.g. `Tue 29 Sep, 3:00-4:00 PM`. Shared by the suggestion card and
 * the suggestion notification so both read the same.
 *
 * The model emits ISO (`2026-09-29T15:00:00`), which is right for the intent but reads as machine output.
 * The meridiem is printed once when both ends share it, and on each end when the range crosses noon.
 *
 * A value carrying its own offset (`2026-09-21T10:00:00-07:00`, what the suggester stamps) names the zone it
 * was recorded in, so it is shown in THAT zone and does not drift when the device travels. A legacy
 * offset-less value has no zone of its own and is shown in the device's current zone. Anything that does not
 * parse returns null so the caller shows the raw string.
 */
fun eventWhen(begin: String?, end: String?): String? {
    val from = parseIso(begin) ?: return null
    val zone = StrictDate.explicitZone(begin) ?: TimeZone.getDefault()
    val day = SimpleDateFormat("EEE d MMM", Locale.US).apply { timeZone = zone }
    val clock = SimpleDateFormat("h:mm", Locale.US).apply { timeZone = zone }
    val ampm = SimpleDateFormat("a", Locale.US).apply { timeZone = zone }
    val fromMeridiem = ampm.format(from)
    val to = parseIso(end) ?: return "${day.format(from)}, ${clock.format(from)} $fromMeridiem"
    val toMeridiem = ampm.format(to)
    val span = if (fromMeridiem == toMeridiem) {
        "${clock.format(from)}-${clock.format(to)} $toMeridiem"
    } else {
        "${clock.format(from)} $fromMeridiem-${clock.format(to)} $toMeridiem"
    }
    return "${day.format(from)}, $span"
}

// The shared strict parser, so an invalid value is a miss and the caller shows the raw string rather than a
// rolled date. An offset-bearing stamp yields its own instant; an offset-less one is placed in the device zone.
private fun parseIso(text: String?): Date? = when (val r = StrictDate.parse(text)) {
    is StrictDate.Result.Instant -> Date(r.millis)
    is StrictDate.Result.Wall -> StrictDate.resolve(r, TimeZone.getDefault())?.let(::Date)
    StrictDate.Result.Invalid -> null
}
