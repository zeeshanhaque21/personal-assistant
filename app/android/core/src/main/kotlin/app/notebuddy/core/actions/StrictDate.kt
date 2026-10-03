package app.notebuddy.core.actions

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The one strict parser every date consumer shares: the suggester's grounding, the runner's scheduling guard
 * and the card's date line. Three lenient `SimpleDateFormat` call sites had already begun to drift, and
 * leniency was the real defect - `2026-02-31`, `25:61` and `...banana` all parsed to a silently wrong instant
 * instead of being refused. This parser is strict (`isLenient = false`), requires full-string consumption
 * (a trailing `banana` is a miss) and reports whether the text carried its own offset.
 *
 * Android-free, so it is proved on the JVM. No new dependency: `SimpleDateFormat` for the textual shapes and
 * `java.time.zone` only to reject a wall time that does not exist in the recording zone (a DST gap).
 */
internal object StrictDate {

    /**
     * A parse outcome. [Instant] means an explicit offset was present, so the instant is authoritative and the
     * wall clock should be shown in the zone it names - never re-read elsewhere. [Wall] means no offset was
     * present, so the fields are wall-clock in the caller's recording zone. [Invalid] means the text did not
     * match a supported shape or a field was out of range, so the caller must keep its uncertainty and must not
     * invent an instant.
     */
    sealed interface Result {
        data class Instant(val millis: Long) : Result

        /**
         * Wall-clock fields, to be interpreted in a zone the caller supplies via [resolve]. [timeOnly] marks a
         * value that named a clock time and no date; its day must come from the recording anchor, never the
         * real clock, or a note processed the next day lands on the wrong day.
         */
        data class Wall(
            val year: Int?,
            val month: Int?,
            val day: Int?,
            val hour: Int,
            val minute: Int,
            val second: Int,
            val timeOnly: Boolean = false,
        ) : Result

        object Invalid : Result
    }

    /**
     * The grammar the on-device model is allowed to emit, checked before any formatter runs so a named zone
     * (`PST`, `CST`, `IST`, `BST`) or a loose year/fraction can never reach `SimpleDateFormat`. Abbreviations
     * are ambiguous (the JVM and Android resolve `IST` differently) and would be a silently guessed instant, so
     * only a numeric ISO offset or `Z` is a zone. The year must be four digits, the fraction exactly three.
     */
    private val SHAPE = Regex(
        "^\\d{4}-\\d{2}-\\d{2}([T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d{3})?)?)?(Z|[+-]\\d{2}:?\\d{2})?$",
    )

    /** A bare clock time, the one shape that names no date and therefore needs the recording anchor. */
    private val TIME_ONLY = Regex("^\\d{2}:\\d{2}(:\\d{2})?$")

    /**
     * The fixed zone a text carrying an explicit offset names, or null for an offset-less or invalid text. The
     * display layer uses this so a stamp is shown in the zone it was recorded in rather than the device zone.
     */
    fun explicitZone(text: String?): java.util.TimeZone? {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return null
        // Same structural gate as parse, so a named zone never yields a fake fixed offset.
        if (!SHAPE.matches(value)) return null
        for (pattern in PATTERNS) {
            if (!pattern.hasOffset) continue
            val format = SimpleDateFormat(pattern.pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val position = ParsePosition(0)
            if (format.parse(value, position) == null || position.index != value.length) continue
            // The offset the text itself named, read off the character span the format consumed.
            val offset = runCatching {
                val t = java.time.format.DateTimeFormatter.ofPattern(pattern.pattern, Locale.US)
                    .parse(value).query(java.time.temporal.TemporalQueries.offset())
                TimeZone.getTimeZone(java.time.ZoneOffset.of(t?.id ?: "Z"))
            }.getOrNull()
            return offset
        }
        return null
    }

    /** Why a wall time could not be placed in a zone, so the caller can word its warning. */
    enum class ZoneProblem { NONE, NONEXISTENT, AMBIGUOUS }

    /**
     * The accepted shapes, most specific first. `XXX` is a colon offset (`-07:00`) and `Z` a literal `Z`; the
     * compact `-0700` and fractional `.SSS` forms the on-device models actually emit are listed explicitly. A
     * date-only and a time-only shape are included because the model emits both.
     */
    private val PATTERNS: List<Pattern> = listOf(
        Pattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", hasOffset = true),
        Pattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ", hasOffset = true),
        Pattern("yyyy-MM-dd'T'HH:mm:ssXXX", hasOffset = true),
        Pattern("yyyy-MM-dd'T'HH:mm:ssZ", hasOffset = true),
        Pattern("yyyy-MM-dd'T'HH:mm:ss.SSS", hasOffset = false),
        Pattern("yyyy-MM-dd'T'HH:mm:ss", hasOffset = false),
        Pattern("yyyy-MM-dd'T'HH:mm", hasOffset = false),
        Pattern("yyyy-MM-dd HH:mm:ss", hasOffset = false),
        Pattern("yyyy-MM-dd HH:mm", hasOffset = false),
        Pattern("yyyy-MM-dd", hasOffset = false, dateOnly = true),
        Pattern("HH:mm:ss", hasOffset = false, timeOnly = true),
        Pattern("HH:mm", hasOffset = false, timeOnly = true),
    )

    /**
     * Strict parse. A trailing token, an out-of-range field (`2026-02-31`, `25:61`) or an unknown shape all
     * yield [Result.Invalid]; nothing is silently rolled forward.
     */
    fun parse(text: String?): Result {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return Result.Invalid
        // Structural gate first: named zones, two-digit years and loose fractions are refused here, before a
        // formatter can accept them leniently.
        val timeOnly = TIME_ONLY.matches(value)
        if (!timeOnly && !SHAPE.matches(value)) return Result.Invalid
        for (pattern in PATTERNS) {
            val format = SimpleDateFormat(pattern.pattern, Locale.US).apply {
                isLenient = false
                // An offset in the text is honoured by the format; an offset-less shape falls back to UTC here
                // and the caller re-interprets the wall fields in the recording zone.
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val position = ParsePosition(0)
            val parsed: Date = format.parse(value, position) ?: continue
            // Full consumption is the strictness that rejects `...banana`.
            if (position.index != value.length) continue
            if (pattern.hasOffset) return Result.Instant(parsed.time)
            val utc = java.time.Instant.ofEpochMilli(parsed.time).atZone(ZoneOffset.UTC)
            return Result.Wall(
                year = if (pattern.timeOnly) null else utc.year,
                month = if (pattern.timeOnly) null else utc.monthValue - 1,
                day = if (pattern.timeOnly) null else utc.dayOfMonth,
                hour = utc.hour,
                minute = utc.minute,
                second = utc.second,
                timeOnly = pattern.timeOnly,
            )
        }
        return Result.Invalid
    }

    /**
     * The zone issue a [Result.Wall] would hit in [zone]: NONEXISTENT for a wall time inside a DST gap (the
     * clock never shows it), AMBIGUOUS for one inside a fall-back overlap (it shows twice). The caller surfaces
     * either as uncertainty rather than guessing an offset. A date-only value is never ambiguous because
     * midnight is taken from the day itself.
     */
    fun zoneProblem(wall: Result.Wall, zone: TimeZone, onDateMillis: Long? = null): ZoneProblem {
        val zoneId = zone.toZoneId()
        val rules = zoneId.rules
        val date = if (wall.year != null && wall.month != null && wall.day != null) {
            LocalDate.of(wall.year, wall.month + 1, wall.day)
        } else {
            java.time.Instant.ofEpochMilli(onDateMillis ?: System.currentTimeMillis()).atZone(zoneId).toLocalDate()
        }
        val time = LocalTime.of(wall.hour, wall.minute, wall.second.coerceIn(0, 59))
        val local = LocalDateTime.of(date, time)
        return when {
            rules.getValidOffsets(local).size == 1 -> ZoneProblem.NONE
            rules.getValidOffsets(local).isEmpty() -> ZoneProblem.NONEXISTENT
            else -> ZoneProblem.AMBIGUOUS
        }
    }

    /**
     * Turn a [Result.Wall] into an instant in [zone]. A date-only value lands at midnight; a time-only value
     * lands on [onDateMillis]'s calendar day, defaulting to today when none is given. Returns null for a wall
     * time that does not exist in the zone (DST gap) or is ambiguous (fall-back overlap); the caller treats
     * both as uncertain rather than letting a silent roll stand.
     */
    fun resolve(wall: Result.Wall, zone: TimeZone, onDateMillis: Long? = null): Long? {
        val zoneId = zone.toZoneId()
        val date = if (wall.year != null && wall.month != null && wall.day != null) {
            runCatching { LocalDate.of(wall.year, wall.month + 1, wall.day) }.getOrNull() ?: return null
        } else {
            java.time.Instant.ofEpochMilli(onDateMillis ?: System.currentTimeMillis()).atZone(zoneId).toLocalDate()
        }
        val local = LocalDateTime.of(date, LocalTime.of(wall.hour, wall.minute, wall.second.coerceIn(0, 59)))
        val offsets = zoneId.rules.getValidOffsets(local)
        if (offsets.size != 1) return null
        return local.toInstant(offsets[0]).toEpochMilli()
    }

    /** True when [text] carries its own explicit offset, so its instant must not be re-read in another zone. */
    fun hasExplicitOffset(text: String?): Boolean = parse(text) is Result.Instant

    /**
     * Whole calendar days from the day of [fromMillis] to the day of [toMillis], both read in [zone]. Used to
     * compute one shift delta from the begin and then apply that same delta to the end, so an overnight pairing
     * keeps its own next-day relationship. Local-calendar arithmetic, not a fixed 86_400_000 ms step, so a DST
     * change mid-span does not skew the count.
     */
    fun daysBetween(fromMillis: Long, toMillis: Long, zone: TimeZone): Int {
        val zoneId = zone.toZoneId()
        val from = java.time.Instant.ofEpochMilli(fromMillis).atZone(zoneId).toLocalDate()
        val to = java.time.Instant.ofEpochMilli(toMillis).atZone(zoneId).toLocalDate()
        return java.time.temporal.ChronoUnit.DAYS.between(from, to).toInt()
    }

    /**
     * [millis] moved by [days] calendar days in [zone], keeping its wall-clock time of day. Returns null when the
     * target wall time does not exist (a spring-forward gap) or is ambiguous (a fall-back overlap); the caller
     * then leaves the value raw so the existing uncertain flag fires instead of a guessed instant.
     */
    fun addDays(millis: Long, days: Int, zone: TimeZone): Long? {
        val zoneId = zone.toZoneId()
        // Local-date arithmetic so the wall-clock TIME is preserved exactly. A ZonedDateTime would keep the
        // instant and silently turn a target inside a spring-forward gap from 02:30 into 03:30; working on the
        // LocalDateTime leaves 02:30 in place so getValidOffsets can report the gap.
        val local = java.time.Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDateTime()
            .plusDays(days.toLong())
        val offsets = zoneId.rules.getValidOffsets(local)
        if (offsets.size != 1) return null
        return local.toInstant(offsets[0]).toEpochMilli()
    }

    /**
     * The zone issue a millis value's wall time would have on a different calendar day, so a shift can refuse a
     * target that is a DST gap or overlap. Returns NONEXISTENT/AMBIGUOUS/NONE for the same clock time on the day
     * [days] away.
     */
    fun zoneProblemAfterDays(millis: Long, days: Int, zone: TimeZone): ZoneProblem {
        val zoneId = zone.toZoneId()
        val local = java.time.Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDateTime().plusDays(days.toLong())
        return when (zoneId.rules.getValidOffsets(local).size) {
            1 -> ZoneProblem.NONE
            0 -> ZoneProblem.NONEXISTENT
            else -> ZoneProblem.AMBIGUOUS
        }
    }

    private data class Pattern(
        val pattern: String,
        val hasOffset: Boolean,
        val dateOnly: Boolean = false,
        val timeOnly: Boolean = false,
    )
}
