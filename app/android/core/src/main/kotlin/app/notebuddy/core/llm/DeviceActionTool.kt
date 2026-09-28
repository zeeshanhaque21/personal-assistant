package app.notebuddy.core.llm

import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet
import java.util.Collections

/**
 * The single tool the model is given, ported from Google AI Edge Gallery's
 * `tools/RunIntentTool.kt` (Apache-2.0): one `run_intent(intent, parameters)` function whose `parameters`
 * argument is a JSON object string.
 *
 * The P0 bench and the app both run conversations with `automaticToolCalling = false`, so this body is the
 * execution path only when the app chooses to run the call; [invocations] records what the model asked for
 * either way.
 */
class DeviceActionTool : ToolSet {

    /** Every call seen so far, as `(intent, parameters-json)`; thread-safe because tool calls arrive on a worker. */
    val invocations: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    @Tool(
        description = "Run an Android intent. It is used to interact with the app to perform certain actions.",
    )
    fun runIntent(
        @ToolParam(description = "The intent to run.") intent: String,
        @ToolParam(
            description = "A JSON string containing the parameter values required for the intent.",
        )
        parameters: String,
    ): Map<String, String> {
        invocations += intent to parameters
        if (DeviceAction.from(intent) == null) {
            return mapOf("error" to "Tool not found", "status" to "failed")
        }
        // P0 spike: the tool records the request; the app applies the intent through DeviceActionHandler.
        return mapOf("action" to intent, "parameters" to parameters, "status" to "ok")
    }
}

/**
 * The action vocabulary offered to the model, extended from Gallery's `IntentAction` with the plan's Q4 set
 * (contact, alarm/timer, maps, share).
 */
enum class DeviceAction(val action: String, val parameters: String) {
    SEND_EMAIL("send_email", "extra_email, extra_subject, extra_text"),
    SEND_SMS("send_sms", "phone_number, text"),
    CREATE_CALENDAR_EVENT("create_calendar_event", "title, description, begin_time, end_time, location"),
    READ_CALENDAR_EVENTS("read_calendar_events", "date"),
    GET_CURRENT_DATE_AND_TIME("get_current_date_and_time", "none"),
    SCHEDULE_NOTIFICATION("schedule_notification", "title, description, begin_time"),
    ADD_CONTACT("add_contact", "name, phone_number, email"),
    SET_ALARM("set_alarm", "hour, minutes, message"),
    SHOW_MAP("show_map", "query"),
    SHARE_TEXT("share_text", "text"),
    ;

    companion object {
        fun from(action: String): DeviceAction? = entries.firstOrNull { it.action == action }
    }
}

/**
 * The date-grounding skill text, loaded from `assets/skills/run_intent/SKILL.md` in the app.
 *
 * It exists because every failure mode that matters for this feature is a relative-time mistake ("tomorrow
 * at 9" -> a past date, or a wrong weekday): the model is told today's absolute date and weekday and is
 * required to resolve every relative reference itself rather than echoing it.
 *
 * The asset is the single source of truth: `bench/llm/remote_baseline.py` reads the same file and substitutes
 * the same placeholders, so the on-device and remote baselines are measured against one prompt.
 */
object ActionSkill {

    /** Placeholder the asset carries; substituted with the rendered date, weekday, zone and action list. */
    private const val DATETIME = "{{DATETIME}}"
    private const val WEEKDAY = "{{WEEKDAY}}"
    private const val TIMEZONE = "{{TIMEZONE}}"
    private const val ACTIONS = "{{ACTIONS}}"
    private const val CALENDAR = "{{CALENDAR}}"

    /**
     * Days of the printed calendar, today first. 11 covers "next <weekday>" in the worst case (today is that
     * weekday, so the next one is 7 days out) plus a weekend of slack.
     */
    private const val CALENDAR_DAYS = 11

    /**
     * Renders the skill for [nowMillis] in the device's default zone, with the action list appended.
     */
    fun render(context: android.content.Context, nowMillis: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = zone }
        val weekday = java.text.SimpleDateFormat("EEEE", java.util.Locale.US).apply { timeZone = zone }
        val dayName = java.text.SimpleDateFormat("EEEE", java.util.Locale.US).apply { timeZone = zone }
        val actions = DeviceAction.entries.joinToString("\n") { "- `${it.action}` parameters: ${it.parameters}" }
        val template = context.assets.open("skills/run_intent/SKILL.md").use { it.readBytes().decodeToString() }
        return template
            .replace(DATETIME, fmt.format(java.util.Date(nowMillis)))
            .replace(WEEKDAY, weekday.format(java.util.Date(nowMillis)))
            .replace(TIMEZONE, zone.id)
            .replace(ACTIONS, actions)
            .replace(CALENDAR, calendar(nowMillis, zone, dayName = dayName))
    }

    /**
     * The next [CALENDAR_DAYS] days as `- Tuesday 2026-09-29` lines, today first.
     *
     * A 2B model cannot do weekday arithmetic: measured on the pinned Gemma 4 E2B, the same transcript yields
     * `next Tuesday -> 2026-09-24` (a past date) and `this Friday -> Monday 2026-09-28` with only the current
     * date in the prompt, and the correct dates once this table is present. Printed here rather than solved by
     * the model, so the only work left is looking a weekday up.
     */
    internal fun calendar(
        nowMillis: Long,
        zone: java.util.TimeZone,
        day: java.text.SimpleDateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = zone },
        dayName: java.text.SimpleDateFormat = java.text.SimpleDateFormat("EEEE", java.util.Locale.US).apply { timeZone = zone },
    ): String = buildString {
        for (offset in 0 until CALENDAR_DAYS) {
            if (offset > 0) append('\n')
            val date = java.util.Date(nowMillis + offset * 24L * 60 * 60 * 1000)
            append("- ").append(dayName.format(date)).append(' ').append(day.format(date))
        }
    }
}
