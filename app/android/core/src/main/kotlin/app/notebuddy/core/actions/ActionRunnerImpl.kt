package app.notebuddy.core.actions

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import app.notebuddy.core.llm.DeviceAction
import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.domain.ActionRunner
import app.notebuddy.domain.ActionState
import app.notebuddy.domain.Note
import app.notebuddy.domain.SuggestedAction
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Executes a [SuggestedAction] by starting the same intents Google AI Edge Gallery's `IntentHandler`
 * (Apache-2.0) starts, extended with the plan's Q4 actions (contact, alarm/timer, maps, share) and Q16 tiers.
 *
 * Everything here is a prefilled system screen or a silent alarm: no provider is written directly and no
 * Gmail API is used (Q1). A calendar/email/SMS intent hands control to the target app, so "executed" means
 * the screen opened, which is exactly the tier's contract.
 */
internal class ActionRunnerImpl(
    private val context: Context,
    private val notes: NotesRepositoryImpl,
    private val onChanged: (Note) -> Unit = {},
) : ActionRunner {

    override suspend fun run(noteUid: String, actionId: String): Result<Unit> {
        val note = notes.find(noteUid) ?: return Result.failure(IllegalArgumentException("note $noteUid not found"))
        val action = note.suggestions.firstOrNull { it.id == actionId }
            ?: return Result.failure(IllegalArgumentException("action $actionId not found"))
        return runCatching { dispatch(action) }
            .onSuccess { mutate(note, action, ActionState.DONE) }
            .onFailure {
                Log.w(TAG, "action ${action.type} failed", it)
                mutate(note, action, ActionState.FAILED)
            }
    }

    override suspend fun dismiss(noteUid: String, actionId: String): Result<Unit> {
        val note = notes.find(noteUid) ?: return Result.failure(IllegalArgumentException("note $noteUid not found"))
        val action = note.suggestions.firstOrNull { it.id == actionId }
            ?: return Result.failure(IllegalArgumentException("action $actionId not found"))
        mutate(note, action, ActionState.DISMISSED)
        return Result.success(Unit)
    }

    private suspend fun mutate(note: Note, action: SuggestedAction, state: ActionState) {
        val updated = notes.upsertStatus(note.uid) { current ->
            current.copy(suggestions = current.suggestions.map {
                if (it.id == action.id) it.copy(state = state) else it
            })
        } ?: return
        onChanged(updated)
    }

    /** The dispatch table. Throws when the target app is missing, so the card can show the failure. */
    private fun dispatch(action: SuggestedAction) {
        val a = action.arguments
        when (intentOf(action.type)) {
            DeviceAction.CREATE_CALENDAR_EVENT -> startCalendarEvent(
                title = a["title"].orEmpty().ifBlank { "Event" },
                description = a["description"].orEmpty(),
                beginTime = a["begin_time"].orEmpty(),
                endTime = a["end_time"].orEmpty(),
                location = a["location"].orEmpty(),
            )
            DeviceAction.SEND_EMAIL -> startEmail(
                to = resolveRecipient(arg(a, "extra_email", "to", "recipient", "email"), email = true),
                subject = arg(a, "extra_subject", "subject"),
                text = arg(a, "extra_text", "body", "text", "message"),
            )
            DeviceAction.SEND_SMS -> startSms(
                to = resolveRecipient(arg(a, "phone_number", "to", "recipient"), email = false),
                body = arg(a, "sms_body", "text", "body", "message"),
            )
            DeviceAction.ADD_CONTACT -> startContactInsert(
                name = a["name"].orEmpty(),
                phone = a["phone_number"].orEmpty(),
                email = a["email"].orEmpty(),
            )
            DeviceAction.SET_ALARM -> startAlarm(
                hour = a["hour"]?.toIntOrNull(),
                minutes = a["minutes"]?.toIntOrNull(),
                message = a["message"].orEmpty(),
            )
            DeviceAction.SHOW_MAP -> startMap(a["query"].orEmpty())
            DeviceAction.SHARE_TEXT -> startShare(a["text"].orEmpty().ifBlank { a["message"].orEmpty() })
            DeviceAction.SCHEDULE_NOTIFICATION -> scheduleReminder(action)
            // Informational actions need no target app: the note itself is the answer.
            DeviceAction.GET_CURRENT_DATE_AND_TIME, DeviceAction.READ_CALENDAR_EVENTS -> Unit
            null -> Unit
        }
    }

    /** The domain [ActionType] is what the UI stores; this is the wire name the intents use. */
    private fun intentOf(type: app.notebuddy.domain.ActionType): DeviceAction? = deviceActionFor(type)

    // ---- calendar / email / sms ----

    private fun startCalendarEvent(
        title: String,
        description: String,
        beginTime: String,
        endTime: String,
        location: String = "",
    ) {
        // Offset-aware to match the suggester's stamp; a legacy offset-less string still parses via the
        // strict fallbacks in parseTimestamp and is read in the device zone, as before.
        val format = reminderFormat()
        // The Q19 reminder-derived card carries the notification's parameters, which may have no absolute time;
        // a blank one still opens on the right day anchored to now, but an explicit invalid value refuses (B2).
        val (begin, end) = calendarRange(beginTime, endTime, System.currentTimeMillis(), format)
        start(
            Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                putExtra(CalendarContract.Events.DESCRIPTION, description)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            },
            "No calendar app found",
        )
    }

    /** Q17: Gmail compose when Gmail is installed, otherwise any app that takes a mailto send. */
    private fun startEmail(to: String, subject: String, text: String) {
        val gmail = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            .setPackage(GMAIL)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, text)
        // An unresolved name leaves To empty rather than putting the name in an address field.
        if (to.isNotBlank()) gmail.putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
        if (gmail.resolveActivity(context.packageManager) != null) {
            start(gmail, "No email app found")
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            data = Uri.parse("mailto:")
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
            if (to.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
        }
        start(Intent.createChooser(send, "Send email"), "No email app found")
    }

    private fun startSms(to: String, body: String) {
        start(
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$to")).putExtra("sms_body", body),
            "No SMS app found",
        )
    }

    private fun startContactInsert(name: String, phone: String, email: String) {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            type = ContactsContract.Contacts.CONTENT_TYPE
            putExtra(ContactsContract.Intents.Insert.NAME, name)
            if (phone.isNotBlank()) putExtra(ContactsContract.Intents.Insert.PHONE, phone)
            if (email.isNotBlank()) putExtra(ContactsContract.Intents.Insert.EMAIL, email)
        }
        start(intent, "No contacts app found")
    }

    /** Q16: the one silent action, via [AlarmClock] with `EXTRA_SKIP_UI` so no screen appears. */
    private fun startAlarm(hour: Int?, minutes: Int?, message: String) {
        val h = hour ?: throw IllegalArgumentException("alarm needs an hour")
        val m = minutes ?: 0
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SET_ALARM) != PackageManager.PERMISSION_GRANTED) {
            // SET_ALARM is a normal permission granted at install; a missing one means a stripped build.
            throw SecurityException("SET_ALARM not granted")
        }
        start(intent, "No clock app found")
    }

    private fun startMap(query: String) {
        start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query))), "No maps app found")
    }

    private fun startShare(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        start(Intent.createChooser(send, "Share"), "Nothing to share with")
    }

    // ---- reminders (Q19: in-app AlarmManager notification) ----

    /**
     * Schedules [ReminderReceiver] at the action's absolute `begin_time` (or 1 h from now when the model gave
     * no time). A reminder is one of the few actions the app can execute itself, so it never opens a screen.
     *
     * F3: a date the suggester flagged as in the past must not fire the moment it is tapped. The user sees the
     * warning on the card (Suggestions.kt) and the runner refuses rather than silently scheduling an instant
     * that has already gone by. A missing or unparseable time keeps the old one-hour default, because that is
     * the model giving no date at all, not a past one.
     */
    private fun scheduleReminder(action: SuggestedAction) {
        val format = reminderFormat()
        val at = parseReminderInstant(action.arguments["begin_time"].orEmpty(), format, System.currentTimeMillis())
        val manager = context.getSystemService(AlarmManager::class.java)
            ?: throw IllegalStateException("no AlarmManager")
        val pending = ReminderReceiver.pendingIntent(
            context = context,
            requestCode = action.id.hashCode(),
            title = action.arguments["title"].orEmpty().ifBlank { "Reminder" },
            message = action.arguments["description"].orEmpty().ifBlank { action.arguments["message"].orEmpty() },
        )
        if (manager.canScheduleExactAlarms()) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        } else {
            // Exact alarms need user consent on API 31+; an inexact one still fires, just not to the second.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            Log.i(TAG, "exact alarms not permitted; scheduled inexact reminder for ${Date(at)}")
        }
        // Q19's second half: offer the same reminder as a calendar event the user can confirm.
        Log.i(TAG, "reminder scheduled at ${Date(at)}")
    }

    // ---- helpers ----

    /**
     * Q18: a name only becomes a recipient when contacts resolve it to exactly one match, and to the address
     * the channel needs - a phone number for SMS, an email address for a draft.
     *
     * A value that is already an address (an email, a number) is passed through untouched. Everything else
     * that cannot be resolved is dropped rather than passed on: the measured failure was Gmail opening with
     * `Sam` in the To field, which is not an address and cannot be sent to. An empty To field is honest; a
     * wrong one is not. Names are only looked up with READ_CONTACTS granted.
     */
    private fun resolveRecipient(raw: String, email: Boolean): String {
        if (raw.isBlank()) return ""
        if (raw.contains('@') || raw.any { it.isDigit() }) return raw
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        return if (email) lookupEmail(raw) else lookupNumber(raw)
    }

    private fun lookupNumber(raw: String): String = runCatching {
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(raw))
        query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER))
    }.getOrDefault("")

    private fun lookupEmail(raw: String): String = runCatching {
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Email.CONTENT_FILTER_URI, Uri.encode(raw))
        query(uri, arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS))
    }.getOrDefault("")

    /** The single value [uri] resolves to, or empty: more than one match is ambiguous, not a guess. */
    private fun query(uri: Uri, projection: Array<String>): String =
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            val values = buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }.filter { !it.isNullOrBlank() }.distinct()
            if (values.size == 1) values.first() else ""
        } ?: ""

    /**
     * The skill names the email/SMS arguments `extra_*`, but the model also emits the plain synonyms
     * (`to`, `subject`, `body`) - measured on-device and in the Gallery comparison, where the top scoring
     * violation is exactly this. First non-blank alias wins, so a tapped card still prefills the real
     * recipient instead of opening an empty compose.
     */
    private fun arg(a: Map<String, String>, vararg keys: String): String =
        keys.firstNotNullOfOrNull { a[it]?.takeIf(String::isNotBlank) }.orEmpty()

    private fun start(intent: Intent, missingMessage: String) {
        if (intent.resolveActivity(context.packageManager) == null) {
            throw IllegalStateException(missingMessage)
        }
        // A background process cannot start an activity without this; the runner is called from the UI and
        // from the processing worker, so the flag is required for the worker path.
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    internal companion object {
        const val TAG = "ActionRunner"

        /**
         * The UI→intent contract: every [ActionType] the suggester can emit maps to the intent that runs it.
         * A null here would render a card whose tap silently does nothing, so it is unit-tested.
         */
        fun deviceActionFor(type: app.notebuddy.domain.ActionType): DeviceAction? = when (type) {
            app.notebuddy.domain.ActionType.CALENDAR_EVENT -> DeviceAction.CREATE_CALENDAR_EVENT
            app.notebuddy.domain.ActionType.EMAIL_DRAFT -> DeviceAction.SEND_EMAIL
            app.notebuddy.domain.ActionType.SMS_DRAFT -> DeviceAction.SEND_SMS
            app.notebuddy.domain.ActionType.CONTACT -> DeviceAction.ADD_CONTACT
            app.notebuddy.domain.ActionType.ALARM_TIMER -> DeviceAction.SET_ALARM
            app.notebuddy.domain.ActionType.MAPS -> DeviceAction.SHOW_MAP
            app.notebuddy.domain.ActionType.SHARE -> DeviceAction.SHARE_TEXT
            app.notebuddy.domain.ActionType.REMINDER -> DeviceAction.SCHEDULE_NOTIFICATION
            app.notebuddy.domain.ActionType.SUMMARIZE -> null
        }
        const val GMAIL = "com.google.android.gm"
        const val DEFAULT_EVENT_MS = 60L * 60 * 1000

        /** The format the skill asks for, then the near misses models actually emit. */
        val TIME_PATTERNS = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")

        /** The stamped reminder format carries a UTC offset when the suggester wrote one (`...-07:00`). */
        fun reminderFormat(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

        /**
         * The instant a reminder fires, or a refusal when the input cannot be trusted. Pure and Android-free,
         * so the guard is proved on the JVM without an [AlarmManager] (F3).
         *
         * A blank `beginTime` is the model giving no time at all, so the documented one-hour default is kept.
         * A non-blank value that does not strictly parse, or one already in the past, is refused with an
         * actionable message instead of being scheduled at the moment of the tap: an explicit but invalid
         * input must never be turned into a silent now+1h alarm.
         */
        fun parseReminderInstant(beginTime: String, format: SimpleDateFormat, nowMillis: Long): Long {
            if (beginTime.isBlank()) return nowMillis + DEFAULT_EVENT_MS
            val at = parseTimestamp(beginTime, format)
                ?: throw IllegalArgumentException(
                    "Reminder time could not be read; re-suggest the action before scheduling"
                )
            if (at < nowMillis) {
                throw IllegalArgumentException(
                    "Reminder date is in the past; re-suggest the action before scheduling"
                )
            }
            return at
        }

        /**
         * Absolute wall-clock time, or null when the text does not strictly parse. A null is not fatal for an
         * event (the runner then uses a one-hour slot) but it is for an alarm, which needs an hour.
         *
         * The shared [StrictDate] parser is used, so an explicit offset (`2026-09-21T10:00:00-07:00`, what the
         * suggester stamps) yields the exact instant regardless of the device's current zone, an offset-less
         * string is read in the device zone (the pre-existing contract for a legacy value), and an invalid
         * string (`2026-02-31`, `25:61`, `...banana`) returns null rather than a rolled-forward instant.
         */
        fun parseTimestamp(text: String, format: SimpleDateFormat): Long? =
            when (val r = StrictDate.parse(text)) {
                is StrictDate.Result.Instant -> r.millis
                is StrictDate.Result.Wall -> StrictDate.resolve(r, TimeZone.getDefault())
                StrictDate.Result.Invalid -> null
            }

        /**
         * The begin and end instants a calendar prefill opens with, or a refusal. Pure and Android-free, so the
         * decision is proved on the JVM without a `Context` (B2).
         *
         * A blank begin means the card carried no absolute time, so the documented default is kept: open now (a
         * one-hour slot). But a non-blank begin or end that does not strictly parse is an explicit but invalid
         * input, not a missing one, so it is refused rather than defaulted to now; an end that is not after the
         * begin is refused rather than passed on as a zero or negative span. A missing end keeps the one-hour
         * slot after the begin.
         */
        fun calendarRange(beginTime: String, endTime: String, nowMillis: Long, format: SimpleDateFormat): Pair<Long, Long> {
            val begin = if (beginTime.isBlank()) nowMillis else parseTimestamp(beginTime, format)
                ?: throw IllegalArgumentException(
                    "Event start time could not be read; re-suggest the action before opening the calendar"
                )
            val end = if (endTime.isBlank()) begin + DEFAULT_EVENT_MS else parseTimestamp(endTime, format)
                ?: throw IllegalArgumentException(
                    "Event end time could not be read; re-suggest the action before opening the calendar"
                )
            if (end <= begin) {
                throw IllegalArgumentException(
                    "Event end time is before the start; re-suggest the action before opening the calendar"
                )
            }
            return begin to end
        }
    }
}
