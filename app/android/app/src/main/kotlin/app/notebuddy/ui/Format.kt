package app.notebuddy.ui

import app.notebuddy.domain.Note
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

object Format {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    private val weekday = DateTimeFormatter.ofPattern("EEEE", Locale.getDefault())
    private val monthDay = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault())
    private val fullDate = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault())

    /** Group key for notes recorded before the device clock was set; sorts after every real day. */
    val UNKNOWN_DAY: LocalDate = LocalDate.MIN

    /** The device reports created = 0 (1970) when its clock was never set; it rejects anything before late 2023. */
    fun isKnown(instant: Instant): Boolean = instant.epochSecond >= 1_700_000_000L

    fun localDate(instant: Instant, zone: ZoneId = this.zone): LocalDate = instant.atZone(zone).toLocalDate()

    /**
     * Notes grouped by the calendar day they were recorded on in [zone], newest day first, keeping
     * the input order within a day. Uses the local wall-clock date, never UTC. Notes with an unknown
     * date form a single [UNKNOWN_DAY] group at the end.
     */
    fun <T> groupByDay(items: List<T>, zone: ZoneId = this.zone, instantOf: (T) -> Instant): List<Pair<LocalDate, List<T>>> =
        items.groupBy { instantOf(it).let { at -> if (isKnown(at)) localDate(at, zone) else UNKNOWN_DAY } }
            .toList().sortedByDescending { it.first }

    fun dayLabel(date: LocalDate, today: LocalDate = LocalDate.now(zone)): String {
        if (date == UNKNOWN_DAY) return "Date unknown"
        val days = ChronoUnit.DAYS.between(date, today)
        return when {
            days == 0L -> "Today"
            days == 1L -> "Yesterday"
            days in 2..6 -> weekday.format(date)
            else -> monthDay.format(date)
        }
    }

    fun time(instant: Instant): String = if (isKnown(instant)) time.format(instant.atZone(zone)) else "Time unknown"

    fun fullDate(instant: Instant): String {
        if (!isKnown(instant)) return "Date unknown"
        val date = localDate(instant)
        val today = LocalDate.now(zone)
        val prefix = when (ChronoUnit.DAYS.between(date, today)) {
            0L -> "Today"
            1L -> "Yesterday"
            else -> fullDate.format(date)
        }
        return "$prefix at ${time(instant)}"
    }

    /** 0:07, 2:14, 1:02:09 */
    fun duration(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** Spoken form for TalkBack: "2 minutes 14 seconds". */
    fun durationSpoken(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val m = total / 60
        val s = total % 60
        return buildList {
            if (m > 0) add("$m minute${if (m == 1L) "" else "s"}")
            if (s > 0 || m == 0L) add("$s second${if (s == 1L) "" else "s"}")
        }.joinToString(" ")
    }

    fun ago(instant: Instant?, now: Instant = Instant.now()): String {
        if (instant == null) return "Never"
        val d = Duration.between(instant, now)
        return when {
            d.seconds < 45 -> "Just now"
            d.toMinutes() < 60 -> "${d.toMinutes().coerceAtLeast(1)} min ago"
            d.toHours() < 24 -> "${d.toHours()} h ago"
            else -> "${d.toDays()} d ago"
        }
    }

    fun bytes(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 1_000_000 -> "%d MB".format((bytes / 1e6).toLong())
        bytes >= 1_000 -> "%d KB".format((bytes / 1e3).toLong())
        else -> "$bytes B"
    }

    fun megabytes(mb: Int): String = if (mb >= 1000) "%.1f GB".format(mb / 1000.0) else "$mb MB"
}

/** User title, else the first words of the transcript, else a time-based fallback. */
fun Note.displayTitle(): String {
    title?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    val text = transcript?.text?.trim().orEmpty()
    if (text.isNotEmpty()) {
        val words = text.split(Regex("\\s+"))
        val head = words.take(7).joinToString(" ").trimEnd(',', '.', ';', ':')
        return if (words.size > 7) "$head..." else head
    }
    return if (Format.isKnown(createdAt)) "Voice note at ${Format.time(createdAt)}" else "Voice note"
}

fun Note.snippet(): String? = transcript?.text?.trim()?.takeIf { it.isNotEmpty() }
