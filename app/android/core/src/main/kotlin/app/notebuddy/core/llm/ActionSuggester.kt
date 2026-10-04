package app.notebuddy.core.llm

import android.content.Context
import android.util.Log
import app.notebuddy.core.actions.StrictDate
import app.notebuddy.domain.ActionState
import app.notebuddy.domain.ActionTier
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.Note
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.SuggestedAction
import app.notebuddy.domain.Transcript
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/**
 * The SUGGEST stage (plan Q2/Q3/Q5): map over ~10-minute transcript windows, then reduce.
 *
 * Map: each window is one prompt carrying the same date-grounding skill the bench uses, so the model
 * resolves "next Tuesday" against the recording's date. Reduce: a summary call, plus dedupe of the tool calls
 * the windows produced. Windows split at speaker turns so a sentence is never cut in half.
 */
internal class ActionSuggester(
    private val context: Context,
    private val settings: () -> ProcessingSettings,
    private val secrets: app.notebuddy.core.secret.SecretStore?,
    /** Approved-review hints for the correction pass, scoped to the note's confirmed people. */
    private val correctionHints: () -> String? = { null },
    private val onProgress: (doneMs: Long, totalMs: Long) -> Unit = { _, _ -> },
) {

    /** Summary text plus the actions the transcript asks for. */
    data class Result(
        val summary: String?, val suggestions: List<SuggestedAction>, val backend: String,
        val enrichment: TranscriptEnricher.Result? = null,
    )

    fun suggest(note: Note, forceRemote: Boolean, cancellation: kotlinx.coroutines.Job? = null): Result {
        val transcript = note.transcript
            ?: return Result(null, emptyList(), "skipped: no transcript")
        val settings = settings()
        val backend = LlmBackends.forSettings(context, settings, secrets, forceRemote)
        return backend.use { delegate ->
            val llm = object : LlmBackend {
                override val label get() = delegate.label
                override fun complete(request: LlmRequest) = delegate.complete(request, cancellation)
            }
            val enrichment = TranscriptEnricher.enrich(llm, transcript, correctionHints())
            val windows = windows(enrichment.transcript)
            val calls = mutableListOf<RawCall>()
            // Note-level, not window-level: once an intent has been found anywhere the sweep stops asking
            // about it, so a long recording does not pay for the same question in every window.
            val asked = mutableSetOf<String>()
            // One clock reading for the whole note: the skill's calendar table and the date grounding below
            // must agree, and a 3-hour recording must not straddle midnight between two windows.
            val anchor = recordingDateAnchor(note)
            val now = anchor.millis
            val zone = anchor.zone
            val skill = ActionSkill.render(context, now, zone)
            windows.forEachIndexed { index, window ->
                onProgress(window.startMs, transcript.words.lastOrNull()?.endMs ?: window.endMs)
                val reply = runCatching { llm.complete(windowRequest(llm, skill, window.text)) }
                    .onFailure {
                        if (it is java.util.concurrent.CancellationException) throw it
                        Log.w(TAG, "window ${index + 1}/${windows.size} failed")
                    }
                    .getOrNull() ?: return@forEachIndexed
                val found = parseCalls(reply)
                calls += groundDates(now, zone, window.text, found + sweep(llm, skill, window.text, found, asked))
            }
            Result(enrichment.summary, flagActionDates(note, merge(note.uid, calls)), llm.label, enrichment)
        }
    }

    private fun windowRequest(llm: LlmBackend, skill: String, text: String) = LlmRequest(
        system = skill,
        prompt = text,
        tools = true,
        maxOutputTokens = 512,
    )

    /**
     * Second pass, one narrow question per action type that the window has not produced yet (plan Q5's map
     * step, shaped around a measured limit rather than an assumption).
     *
     * Why it exists: LiteRT-LM's conversation returns the tool calls of a single turn, and the pinned
     * gemma-4-E2B emits exactly one per turn on this device - a transcript asking for a meeting and an email
     * produces the meeting and nothing else. A narrow prompt naming one intent does get that intent out
     * (measured: `send_email` on the first ask, with the recipient). Each question costs one decode of the
     * window, so it is asked only while a new call actually appears and only for types not already found.
     */
    private fun sweep(
        llm: LlmBackend,
        skill: String,
        text: String,
        found: List<RawCall>,
        asked: MutableSet<String>,
    ): List<RawCall> {
        // Measured: the model emits exactly one call whenever a window holds any action, so a window that
        // produced none in the first pass holds none at all. Sweeping those anyway would multiply the cost of
        // every quiet window by the sweep length for nothing.
        if (found.isEmpty()) return emptyList()
        // A long recording is many windows and every sweep question is a full decode of that window, so the
        // budget is spent where the first pass already proved there is something to find.
        val budget = MAX_SWEEP_PER_WINDOW
        var spent = 0
        val out = mutableListOf<RawCall>()
        val seen = (found.map { it.intent } + asked).toMutableSet()
        for (action in SWEEP_ACTIONS) {
            if (spent >= budget) break
            if (action.action in seen) continue
            // Only ask about a type the words actually hint at. A 2B model answers "yes" to a leading
            // question ("does this ask for a reminder?") more readily than it volunteers the action, so an
            // ungated sweep invents cards for things the transcript never mentioned. The hint list is also
            // what keeps the second pass cheap: a note that mentions no such word pays nothing for it.
            if (!mentions(text, action)) continue
            spent++
            asked += action.action
            val reply = runCatching { llm.complete(sweepRequest(skill, text, action)) }
                .onFailure {
                    if (it is java.util.concurrent.CancellationException) throw it
                    Log.w(TAG, "sweep ${action.action} failed")
                }
                .getOrNull() ?: continue
            val calls = parseCalls(reply).filter { it.intent == action.action }
            if (calls.isEmpty()) continue
            seen += action.action
            out += calls
        }
        return out
    }

    private fun sweepRequest(skill: String, text: String, action: DeviceAction) = LlmRequest(
        system = skill,
        prompt = buildString {
            append("Transcript:\n").append(text).append("\n\n")
            append("Does this transcript ask for ").append(PHRASING[action]).append("?\n")
            append("If yes, call run_intent exactly once with intent ").append(action.action)
            append(" and only the keys ").append(action.parameters).append(".\n")
            BODY_HINT[action]?.let { append(it).append('\n') }
            append("If no, call no tool and reply NONE.")
        },
        tools = true,
        maxOutputTokens = 512,
    )

    /**
     * Plain-text summary of the whole note. Prompted as a single sentence list rather than prose: a 2B model
     * holds that format far more reliably, and the UI shows it as one line above the suggestions.
     *
     * A blank reply is a real failure mode on the on-device engine (measured: the same prompt that yields a
     * tool call with tools on returns no text with them off), so one retry is made, and if the model still
     * returns nothing the first speaker turn is used as the line. That keeps the note readable instead of
     * showing an empty summary section.
     */
    private fun summarize(llm: LlmBackend, text: String): String? {
        val clipped = text.take(MAX_SUMMARY_CHARS)
        repeat(2) { attempt ->
            val reply = runCatching {
                llm.complete(
                    LlmRequest(
                        system = SUMMARY_SYSTEM,
                        prompt = clipped,
                        tools = false,
                        maxOutputTokens = 200,
                    ),
                )
            }.onFailure { Log.w(TAG, "summary attempt ${attempt + 1} failed", it) }.getOrNull()
            val cleaned = cleanSummary(reply?.text)
            if (cleaned != null) return cleaned
        }
        return firstLineSummary(text)
    }

    /**
     * One decoded tool call: the intent plus its parameters, already flattened to strings. [groundingFailure]
     * is internal-only metadata: it records that a deterministic date shift could not be placed in the recording
     * zone (a DST gap or overlap), so the reduce step must surface an uncertainty warning instead of trusting the
     * raw date. It is never written into [params], so it can never reach the intent or a provider payload.
     */
    internal data class RawCall(val intent: String, val params: Map<String, String>, val groundingFailure: Boolean = false)

    /** Tool calls arrive as `run_intent(intent, parameters-json)`; anything else is ignored. */
    private fun parseCalls(reply: LlmReply): List<RawCall> = reply.toolCalls.mapNotNull { call ->
        if (call.name != "run_intent") return@mapNotNull null
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull() ?: return@mapNotNull null
        val intent = args.optString("intent").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (DeviceAction.from(intent) == null) return@mapNotNull null
        val params = args.optJSONObject("parameters")
            ?: args.optString("parameters").takeIf { it.isNotBlank() }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: JSONObject()
        RawCall(intent, params.keys().asSequence().associateWith { params.optString(it) })
    }

    /**
     * Transcript windows of [WINDOW_MS], cut at the first speaker turn at or after the boundary. A note whose
     * transcript is short is a single window, which is the common case.
     */
    internal data class Window(val startMs: Long, val endMs: Long, val text: String)

    companion object {
        internal data class RecordingDateAnchor(val millis: Long, val zone: java.util.TimeZone, val uncertain: Boolean)

        internal fun recordingDateAnchor(note: Note): RecordingDateAnchor {
            val ctx = note.recordingContext
            val start = ctx?.startedAtUtcMs?.takeIf { it > 0 } ?: note.createdAt.toEpochMilli()
            val zoneId = ctx?.timezoneId?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
                ?: ctx?.timezoneOffsetMinutes?.takeIf { it in -1080..1080 }
                    ?.let { java.time.ZoneOffset.ofTotalSeconds(it * 60) }
            return RecordingDateAnchor(start, zoneId?.let(java.util.TimeZone::getTimeZone)
                ?: java.util.TimeZone.getDefault(),
                start <= 0 || zoneId == null || (ctx != null && (ctx.startedAtUtcMs == null || !ctx.timeSynchronized)))
        }

        internal fun flagActionDates(note: Note, actions: List<SuggestedAction>, nowMillis: Long = System.currentTimeMillis()): List<SuggestedAction> {
            val anchor = recordingDateAnchor(note)
            return actions.map { action ->
                if (action.type != ActionType.CALENDAR_EVENT && action.type != ActionType.REMINDER) return@map action
                // F4: read the stamped time in the same zone it was written in. An offset-bearing stamp
                // carries its own zone, so this also honours a string grounded elsewhere in an earlier run. The
                // recording anchor is passed so a time-only begin is read on the recording day.
                val begin = action.arguments["begin_time"]?.let { parse(it, anchor.zone, anchor.millis) }
                val rawEnd = action.arguments["end_time"]
                val end = rawEnd?.let { parse(it, anchor.zone, anchor.millis) }
                // A shift the merge step could not place in the recording zone already carries the fixed
                // uncertainty warning, so this pass must not repeat it.
                val alreadyUncertain = action.evidence?.contains(GROUNDING_FAILURE) == true
                val warnings = buildList {
                    if (!alreadyUncertain && (anchor.uncertain || begin == null)) {
                        add(GROUNDING_FAILURE)
                    }
                    if (begin != null && begin < nowMillis) add("Proposed date is in the past")
                    // A present but invalid end, or one not after the begin, must warn: the calendar prefill would
                    // otherwise open a zero or negative span. A blank end is missing, not invalid, so it does not
                    // warn here; the runner keeps its documented one-hour default.
                    if (!rawEnd.isNullOrBlank() && (end == null || (begin != null && end <= begin))) {
                        add("End time is invalid or before the start")
                    }
                }
                if (warnings.isEmpty()) action else action.copy(evidence =
                    listOfNotNull(action.evidence, "Review date: ${warnings.joinToString("; ")}").joinToString("\n"))
            }
        }
        private const val TAG = "ActionSuggester"

        /**
         * The fixed local warning a DST-unresolvable shift raises. It is a constant, not model text, so a remote
         * tool cannot inject an unbounded reason; the card selects it by the same `Review date:` prefix as every
         * other date warning.
         */
        private const val GROUNDING_FAILURE = "Recording time, timezone or proposed date is uncertain"
        private const val GROUNDING_FAILURE_EVIDENCE = "Review date: $GROUNDING_FAILURE"

        /**
         * Reduce step: same intent plus same primary parameter = the same action, and the first occurrence wins.
         * The id is derived from the note and that key, so re-running SUGGEST keeps each card's identity and the
         * UI keeps the DONE/DISMISSED state the user already set. Pure, so the reduce is unit-tested on the JVM.
         */
        internal fun merge(noteUid: String, calls: List<RawCall>): List<SuggestedAction> {
            val seen = HashSet<String>()
            val out = mutableListOf<SuggestedAction>()
            calls.forEach { call ->
                val action = DeviceAction.from(call.intent) ?: return@forEach
                val key = "${call.intent}|${primary(call.params, action).lowercase()}"
                if (!seen.add(key)) return@forEach
                // A grounding failure is a fixed local string, never model text, so it cannot inject an
                // unbounded reason. It rides in `evidence`, which the card surfaces; it is never a parameter.
                val groundingEvidence = if (call.groundingFailure) GROUNDING_FAILURE_EVIDENCE else null
                out += SuggestedAction(
                    id = stableId(noteUid, key),
                    type = typeOf(action),
                    arguments = call.params,
                    tier = tierOf(action),
                    state = ActionState.PENDING,
                    evidence = groundingEvidence,
                )
                // Q19: a reminder is the in-app notification *and* a calendar event the user can confirm. The
                // second card is derived here rather than asked of the model, so one call still yields one
                // call in the eval - the pairing is a product decision, not a model behaviour.
                if (action == DeviceAction.SCHEDULE_NOTIFICATION) {
                    val eventKey = "create_calendar_event|${primary(call.params, action).lowercase()}"
                    if (seen.add(eventKey)) {
                        out += SuggestedAction(
                            id = stableId(noteUid, eventKey),
                            type = ActionType.CALENDAR_EVENT,
                            arguments = call.params,
                            tier = ActionTier.CONFIRM,
                            state = ActionState.PENDING,
                            evidence = groundingEvidence,
                        )
                    }
                }
            }
            return out
        }

        /**
         * Deterministic weekday grounding, because the model is not reliable at it even with the calendar
         * table in the prompt: measured on the pinned Gemma 4 E2B with one identical transcript and prompt,
         * the same "next Tuesday" resolved to 2026-09-29 (correct) in one run and 2026-09-30 (a Wednesday)
         * in the next. The date is therefore taken from the transcript, not from the model: when the window
         * names a weekday and the call's date does not fall on it, the date is snapped to the first
         * occurrence of that weekday, the same rule the skill's calendar table encodes. The model's time of
         * day is kept, since it gets that right.
         */
        internal fun groundDates(nowMillis: Long, zone: java.util.TimeZone, text: String, calls: List<RawCall>): List<RawCall> {
            val lower = text.lowercase()
            val today = java.util.Calendar.getInstance(zone).apply { timeInMillis = nowMillis }
            val said = relativeDay(lower, today)
            return calls.map { call ->
                val action = DeviceAction.from(call.intent)
                if (action != DeviceAction.CREATE_CALENDAR_EVENT && action != DeviceAction.SCHEDULE_NOTIFICATION) return@map call
                val rawBegin = call.params["begin_time"] ?: return@map call
                // Strict: an unparseable or invalid begin (2026-02-31, 25:61, ...banana) is left exactly as the
                // model wrote it, so flagActionDates keeps it uncertain - never a silently grounded instant. The
                // recording anchor is passed so a time-only begin lands on the recording day, not the clock day.
                val begin = parse(rawBegin, zone, nowMillis) ?: return@map call
                // "next <weekday>" and "tomorrow" name one day exactly, so the date is compared as a date.
                // A bare weekday is the table's first matching line, and the model naming any later Tuesday
                // is still a Tuesday, so there only the weekday is compared and the date is left alone.
                val alreadyRight = when {
                    said == null -> true
                    said.exact -> {
                        val named = java.util.Calendar.getInstance(zone).apply { timeInMillis = said.dayMillis }
                        val cal = java.util.Calendar.getInstance(zone).apply { timeInMillis = begin }
                        cal.get(java.util.Calendar.DAY_OF_YEAR) == named.get(java.util.Calendar.DAY_OF_YEAR) &&
                            cal.get(java.util.Calendar.YEAR) == named.get(java.util.Calendar.YEAR)
                    }
                    else -> {
                        val named = java.util.Calendar.getInstance(zone).apply { timeInMillis = said.dayMillis }
                        val cal = java.util.Calendar.getInstance(zone).apply { timeInMillis = begin }
                        cal.get(java.util.Calendar.DAY_OF_WEEK) == named.get(java.util.Calendar.DAY_OF_WEEK)
                    }
                }
                // One shift delta, computed from the begin and applied to BOTH endpoints, so an overnight pairing
                // (23:00 -> 01:00 next day) keeps its own next-day relationship. The delta is applied whether or
                // not an endpoint carries an explicit offset: a shifted begin with an unshifted end would be a
                // bogus multi-day span, and an explicit offset fixes only the ZONE, not the day the transcript
                // named. A zero delta leaves the model's own instants untouched.
                val shiftDays = if (alreadyRight) 0 else StrictDate.daysBetween(begin, said!!.dayMillis, zone)
                val rawEnd = call.params["end_time"]
                val parsedEnd = rawEnd?.let { parse(it, zone, nowMillis) }
                if (shiftDays == 0) {
                    // No shift: the model's own instants are re-stamped in the recording zone (F4), so the
                    // offset travels with the card. An invalid begin never reached here (it returned raw above),
                    // and an invalid end is left raw for flagActionDates to warn about.
                    val stampBegin = mapOf("begin_time" to stamp(begin, zone))
                    val stampEnd = parsedEnd?.let { mapOf("end_time" to stamp(it, zone)) }.orEmpty()
                    return@map call.copy(params = call.params + stampBegin + stampEnd)
                }
                // A nonzero shift must move the whole pairing or none of it. When either endpoint cannot be placed
                // in the recording zone (a DST gap or overlap), keeping a shifted begin beside a raw end would be
                // a bogus multi-day span, and a raw endpoint that still parses on its own day would drop the
                // uncertainty. So both endpoints stay exactly as the model wrote them and a fixed local warning is
                // raised through the intermediate call, never as a parameter.
                val day = shiftOrRaw(begin, shiftDays, zone)
                val endDay = parsedEnd?.let { shiftOrRaw(it, shiftDays, zone) }
                val endUnresolvable = !rawEnd.isNullOrBlank() && (parsedEnd == null || endDay == null)
                if (day == null || endUnresolvable) return@map call.copy(groundingFailure = true)
                val stampBegin = mapOf("begin_time" to stamp(day, zone))
                val stampEnd = endDay?.let { mapOf("end_time" to stamp(it, zone)) }.orEmpty()
                call.copy(params = call.params + stampBegin + stampEnd)
            }
        }

        /**
         * The day the window named, as days from today plus the date it means. "next <weekday>" is the
         * weekday a week away when today already is that weekday (so "next Tuesday" said on a Tuesday is
         * seven days out, not today); a bare "<weekday>" is the next one, today included.
         */
        private fun relativeDay(lower: String, today: java.util.Calendar): Said? {
            val todayDow = today.get(java.util.Calendar.DAY_OF_WEEK)
            WEEKDAYS.entries.firstOrNull { (name, _) -> lower.contains("next $name") }?.let { (_, dow) ->
                val offset = (dow - todayDow + 6) % 7 + 1
                return Said(offset, onDay(today, offset, today.timeInMillis, today.timeZone), exact = true)
            }
            WEEKDAYS.entries.firstOrNull { (name, _) -> lower.contains(name) }?.let { (_, dow) ->
                val offset = (dow - todayDow + 7) % 7
                return Said(offset, onDay(today, offset, today.timeInMillis, today.timeZone), exact = false)
            }
            if (lower.contains("day after tomorrow")) return Said(2, onDay(today, 2, today.timeInMillis, today.timeZone), exact = true)
            if (lower.contains("tomorrow")) return Said(1, onDay(today, 1, today.timeInMillis, today.timeZone), exact = true)
            if (lower.contains("today") || lower.contains("tonight")) return Said(0, today.timeInMillis, exact = true)
            return null
        }

        /** A relative day named in the window: [offsetDays] from today, and the [dayMillis] that lands on. */
        private class Said(
            val offsetDays: Int,
            val dayMillis: Long,
            /** True when the named day is one specific date, false when any day of that weekday will do. */
            val exact: Boolean,
        )

        /** [offset] days after [today], keeping the time of day [at] carries. */
        private fun onDay(today: java.util.Calendar, offset: Int, at: Long, zone: java.util.TimeZone): Long {
            val time = java.util.Calendar.getInstance(zone).apply { timeInMillis = at }
            return java.util.Calendar.getInstance(zone).apply {
                timeInMillis = today.timeInMillis
                add(java.util.Calendar.DAY_OF_YEAR, offset)
                set(java.util.Calendar.HOUR_OF_DAY, time.get(java.util.Calendar.HOUR_OF_DAY))
                set(java.util.Calendar.MINUTE, time.get(java.util.Calendar.MINUTE))
                set(java.util.Calendar.SECOND, time.get(java.util.Calendar.SECOND))
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        /**
         * [millis] moved by [days] calendar days in [zone], or null when the target wall time does not exist or
         * is ambiguous there (a DST gap or overlap). A zero delta returns the value untouched, so an already
         * correct instant is never re-anchored. The null is the caller's signal to leave the value raw and let
         * the uncertain flag fire.
         */
        private fun shiftOrRaw(millis: Long, days: Int, zone: java.util.TimeZone): Long? =
            if (days == 0) millis else StrictDate.addDays(millis, days, zone)

        /**
         * The grounded time, written with its UTC offset (`2026-09-21T10:00:00-07:00`). The offset is what lets
         * the runner recover the recording-zone instant after the device has travelled: without it the
         * offset-less string is read back in whatever zone the device now sits in (F4 residual).
         */
        private fun stamp(millis: Long, zone: java.util.TimeZone): String =
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                .apply { timeZone = zone }
                .format(java.util.Date(millis))

        /**
         * Parse a stamped time through the shared [StrictDate] parser. An explicit offset wins, because that
         * records the zone the text meant. A legacy offset-less string (pre-repair notes, or a model that
         * dropped the offset) is read in [zone], the recording zone, never the device default, so the wall
         * clock survives a device zone change. An invalid string (`2026-02-31`, `25:61`, `...banana`) parses to
         * nothing, so the caller keeps its uncertainty instead of grounding a rolled-forward instant.
         */
        private fun parse(text: String, zone: java.util.TimeZone, recordingAnchorMillis: Long? = null): Long? =
            when (val r = StrictDate.parse(text)) {
                is StrictDate.Result.Instant -> r.millis
                // A time-only value names no date, so its day comes from the recording anchor. Without one it
                // would fall back to the real clock and land on the processing day, so the caller must supply
                // the anchor or accept uncertainty.
                is StrictDate.Result.Wall -> {
                    val anchor = if (r.timeOnly) recordingAnchorMillis else null
                    if (r.timeOnly && anchor == null) null else StrictDate.resolve(r, zone, anchor)
                }
                StrictDate.Result.Invalid -> null
            }

        /** Weekday name to `Calendar.DAY_OF_WEEK`, in the order the skill's table prints them. */
        private val WEEKDAYS = linkedMapOf(
            "monday" to java.util.Calendar.MONDAY,
            "tuesday" to java.util.Calendar.TUESDAY,
            "wednesday" to java.util.Calendar.WEDNESDAY,
            "thursday" to java.util.Calendar.THURSDAY,
            "friday" to java.util.Calendar.FRIDAY,
            "saturday" to java.util.Calendar.SATURDAY,
            "sunday" to java.util.Calendar.SUNDAY,
        )

        /** The parameter that identifies the action for dedupe and for the UI line. */
        private fun primary(params: Map<String, String>, action: DeviceAction): String = when (action) {
            DeviceAction.CREATE_CALENDAR_EVENT -> params["title"]
            DeviceAction.SEND_EMAIL -> params["extra_email"]
            DeviceAction.SEND_SMS -> params["phone_number"]
            DeviceAction.ADD_CONTACT -> params["name"]
            DeviceAction.SET_ALARM -> params["hour"] + ":" + params["minutes"]
            DeviceAction.SHOW_MAP -> params["query"]
            DeviceAction.SHARE_TEXT -> params["text"]?.take(40)
            DeviceAction.SCHEDULE_NOTIFICATION -> params["title"]
            else -> params.entries.joinToString(",").take(40)
        }.orEmpty().ifBlank { params.entries.joinToString(",").take(40) }

        /** Stable across re-runs so a re-suggest keeps the same card identity, and unique per note. */
        private fun stableId(noteUid: String, key: String): String =
            UUID.nameUUIDFromBytes(MessageDigest.getInstance("SHA-256").digest("$noteUid|$key".toByteArray())).toString()


        /** Plan Q5: ~10-minute windows. */
        const val WINDOW_MS = 10L * 60 * 1000

        /**
         * Windows never cut a sentence in half: a window closes only at a speaker-turn boundary, so it may
         * overrun [WINDOW_MS] by the length of one turn. The last window runs to the last segment's end.
         */
        internal fun windows(transcript: Transcript): List<Window> {
            val words = transcript.words
            if (words.isEmpty()) {
                return listOf(Window(0, 0, transcript.text))
            }
            val segments = transcript.segments.ifEmpty {
                listOf(app.notebuddy.domain.SpeakerSegment(0, 0, words.last().endMs, transcript.text))
            }
            val windows = mutableListOf<Window>()
            var start = segments.first().startMs
            var builder = StringBuilder()
            for (segment in segments) {
                val overflows = segment.endMs - start > WINDOW_MS
                if (overflows && builder.isNotEmpty()) {
                    windows += Window(start, segment.startMs, builder.toString().trim())
                    builder = StringBuilder()
                    start = segment.startMs
                }
                builder.append(segment.text).append('\n')
            }
            if (builder.isNotEmpty()) windows += Window(start, segments.last().endMs, builder.toString().trim())
            return windows
        }

        /** A 2B model on 4 big cores decodes slowly; the summary reads the first ~3000 characters. */
        private const val MAX_SUMMARY_CHARS = 3000

        /**
         * The action types the second pass asks about, most likely first, because the single-window budget
         * only reaches the head of this list. `get_current_date_and_time` and `read_calendar_events` are
         * excluded: they answer a question rather than ask for an action, so a transcript never "asks for" one.
         */
        private val SWEEP_ACTIONS = listOf(
            DeviceAction.SEND_EMAIL,
            DeviceAction.CREATE_CALENDAR_EVENT,
            DeviceAction.SEND_SMS,
            DeviceAction.SCHEDULE_NOTIFICATION,
            DeviceAction.SHOW_MAP,
            DeviceAction.SHARE_TEXT,
            DeviceAction.SET_ALARM,
            DeviceAction.ADD_CONTACT,
        )

        /**
         * Sweep questions one window may spend. A question is a full decode of that window (~18 s measured on
         * the Note 10+), so a note is not asked about every type it does not mention: the first four cover the
         * actions a call transcript actually asks for, and a rarer one still gets its card whenever the first
         * pass picked it.
         */
        private const val MAX_SWEEP_PER_WINDOW = 4

        /**
         * Words that make a type worth asking about. Deliberately broad ("text" matches "text me" and
         * "message"), because a miss here is a card the user never sees, while a hit only costs one question.
         */
        private val HINTS = mapOf(
            DeviceAction.SEND_EMAIL to listOf("email", "e-mail", "mail"),
            DeviceAction.SEND_SMS to listOf("text", "sms", "message"),
            DeviceAction.CREATE_CALENDAR_EVENT to listOf("calendar", "meeting", "meet", "appointment", "schedule"),
            DeviceAction.SCHEDULE_NOTIFICATION to listOf("remind", "reminder", "don't forget", "remember to"),
            DeviceAction.SHOW_MAP to listOf("map", "directions", "address", "where is"),
            DeviceAction.SHARE_TEXT to listOf("share", "send this", "forward"),
            DeviceAction.SET_ALARM to listOf("alarm", "wake me", "timer"),
            DeviceAction.ADD_CONTACT to listOf("contact", "save the number", "add to contacts"),
        )

        /** True when [text] carries a word that makes [action] plausible. Case-insensitive, substring match. */
        internal fun mentions(text: String, action: DeviceAction): Boolean {
            val lower = text.lowercase()
            return HINTS[action].orEmpty().any { lower.contains(it) }
        }

        /** The yes/no question for each swept type, in the transcript's own words. */
        private val PHRASING = mapOf(
            DeviceAction.SEND_EMAIL to "an email to be sent to someone",
            DeviceAction.SEND_SMS to "a text message to be sent to someone",
            DeviceAction.CREATE_CALENDAR_EVENT to "a calendar event to be created",
            DeviceAction.SCHEDULE_NOTIFICATION to "a reminder for a future date and time",
            DeviceAction.ADD_CONTACT to "a new contact to be saved",
            DeviceAction.SET_ALARM to "an alarm or a timer to be set",
            DeviceAction.SHOW_MAP to "a place to be looked up on a map",
            DeviceAction.SHARE_TEXT to "some text to be shared with another app",
        )

        /**
         * Extra per-action instruction for the parts a yes/no sweep otherwise leaves empty.
         *
         * Measured on the device: `extra_text` came back as `budget draft`, the subject copied into the body,
         * because the prompt never said the body is a message. The model writes a real body once told to.
         */
        private val BODY_HINT = mapOf(
            DeviceAction.SEND_EMAIL to "`extra_text` is the message body: one or two sentences in the " +
                "speaker's voice saying what the transcript asked for. Never copy the subject into it.",
            DeviceAction.SEND_SMS to "`text` is the message body: one sentence in the speaker's voice " +
                "saying what the transcript asked for.",
        )

        /** Length of the deterministic summary line used when the model returns no text at all. */
        private const val FALLBACK_SUMMARY_CHARS = 200

        private val SUMMARY_SYSTEM = """
            You summarize a phone-call or meeting transcript for a voice-notes app.
            Reply with one sentence, at most 200 characters, naming the people, the subject and any decision
            or follow-up. No preamble, no quotes, no markdown. If the transcript is too short to summarize,
            reply with a single sentence describing it anyway.
        """.trimIndent()

        private fun clean(text: String): String = text
            .removePrefix("\"").removeSuffix("\"")
            .lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()

        /**
         * The summary line a reply yields, or null when the reply carries none. Pure, so the "the model
         * answered with nothing" path that produced an empty summary on the device is unit-tested.
         */
        internal fun cleanSummary(raw: String?): String? =
            raw?.takeIf { it.isNotBlank() }?.let { clean(it) }?.takeIf { it.isNotBlank() }

        /**
         * The line shown when the model returns no summary at all: the first speaker turn, clipped. Pure, so
         * the fallback is unit-tested without a model.
         */
        internal fun firstLineSummary(text: String): String? = text
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            ?.take(FALLBACK_SUMMARY_CHARS)
            ?.trimEnd()
            ?.takeIf { it.isNotBlank() }

        /** Q16 tiers: summary and drafts are AUTO, prefilled screens CONFIRM, alarm is CONFIRM_SILENT. */
        fun tierOf(action: DeviceAction): ActionTier = when (action) {
            DeviceAction.SET_ALARM -> ActionTier.CONFIRM_SILENT
            DeviceAction.GET_CURRENT_DATE_AND_TIME, DeviceAction.READ_CALENDAR_EVENTS -> ActionTier.AUTO
            else -> ActionTier.CONFIRM
        }

        fun typeOf(action: DeviceAction): ActionType = when (action) {
            DeviceAction.CREATE_CALENDAR_EVENT -> ActionType.CALENDAR_EVENT
            DeviceAction.SEND_EMAIL -> ActionType.EMAIL_DRAFT
            DeviceAction.SEND_SMS -> ActionType.SMS_DRAFT
            DeviceAction.ADD_CONTACT -> ActionType.CONTACT
            DeviceAction.SET_ALARM -> ActionType.ALARM_TIMER
            DeviceAction.SHOW_MAP -> ActionType.MAPS
            DeviceAction.SHARE_TEXT -> ActionType.SHARE
            DeviceAction.SCHEDULE_NOTIFICATION -> ActionType.REMINDER
            DeviceAction.GET_CURRENT_DATE_AND_TIME, DeviceAction.READ_CALENDAR_EVENTS -> ActionType.SUMMARIZE
        }
    }
}
