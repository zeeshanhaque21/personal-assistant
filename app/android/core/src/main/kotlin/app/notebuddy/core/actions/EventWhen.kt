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
 * Anything that does not parse returns null so the caller shows the raw string.
 */
fun eventWhen(begin: String?, end: String?): String? {
    val from = parseIso(begin) ?: return null
    val zone = TimeZone.getDefault()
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

// Offset-bearing first (`2026-09-21T10:00:00-07:00`, what the suggester now stamps, carrying the recording
// zone so a travelled device still shows the intended local clock), then the legacy offset-less shape.
private fun parseIso(text: String?): Date? = text
    ?.takeIf { it.isNotBlank() }
    ?.let { value ->
        listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss").firstNotNullOfOrNull { pattern ->
            runCatching { SimpleDateFormat(pattern, Locale.US).parse(value) }.getOrNull()
        }
    }
