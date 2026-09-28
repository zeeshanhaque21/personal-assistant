package app.notebuddy.core.actions

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.notebuddy.domain.Note
import app.notebuddy.domain.SuggestedAction

/**
 * Plan Q25: tells the user that suggestions landed, with the top action as a button. The button opens the
 * note (the target app's screen is started from there, so the notification itself never needs a background
 * activity start, which Android 12+ forbids).
 */
internal object SuggestionNotifier {

    private const val CHANNEL = "suggestions"
    private const val TAG = "SuggestionNotifier"

    fun notify(context: Context, note: Note, title: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Suggestions", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val top = note.suggestions.firstOrNull { it.state == app.notebuddy.domain.ActionState.PENDING }
        val body = top?.let { describe(it) } ?: note.summary.orEmpty().ifBlank { "Open to see what was found" }
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openNote(context, note.uid))
        if (top != null) {
            builder.addAction(0, actionLabel(top), openNote(context, note.uid))
        }
        runCatching { NotificationManagerCompat.from(context).notify(note.uid.hashCode(), builder.build()) }
            .onFailure { android.util.Log.w(TAG, "could not post suggestion notification", it) }
    }

    private fun openNote(context: Context, uid: String): PendingIntent {
        val intent = Intent(Intent.ACTION_VIEW)
            .setClassName(context.packageName, "${context.packageName}.MainActivity")
            .putExtra("route", "note:$uid")
        return PendingIntent.getActivity(
            context,
            uid.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** Short button label per action type, e.g. "Add to calendar". */
    private fun actionLabel(action: SuggestedAction): String = when (action.type) {
        app.notebuddy.domain.ActionType.CALENDAR_EVENT -> "Add to calendar"
        app.notebuddy.domain.ActionType.EMAIL_DRAFT -> "Draft email"
        app.notebuddy.domain.ActionType.SMS_DRAFT -> "Draft SMS"
        app.notebuddy.domain.ActionType.CONTACT -> "Add contact"
        app.notebuddy.domain.ActionType.ALARM_TIMER -> "Set alarm"
        app.notebuddy.domain.ActionType.MAPS -> "Show map"
        app.notebuddy.domain.ActionType.SHARE -> "Share"
        app.notebuddy.domain.ActionType.REMINDER -> "Set reminder"
        app.notebuddy.domain.ActionType.SUMMARIZE -> "Open note"
    }

    private fun describe(action: SuggestedAction): String {
        val a = action.arguments
        return when (action.type) {
            app.notebuddy.domain.ActionType.CALENDAR_EVENT ->
                listOf(a["title"], eventWhen(a["begin_time"], a["end_time"]) ?: a["begin_time"])
                    .filter { !it.isNullOrBlank() }.joinToString(" - ")
            app.notebuddy.domain.ActionType.EMAIL_DRAFT -> "Email " + a["extra_email"].orEmpty()
            app.notebuddy.domain.ActionType.SMS_DRAFT -> "SMS " + a["phone_number"].orEmpty()
            app.notebuddy.domain.ActionType.CONTACT -> "Contact " + a["name"].orEmpty()
            app.notebuddy.domain.ActionType.ALARM_TIMER -> "Alarm " + a["hour"].orEmpty() + ":" + a["minutes"].orEmpty()
            app.notebuddy.domain.ActionType.MAPS -> "Map " + a["query"].orEmpty()
            app.notebuddy.domain.ActionType.SHARE -> a["text"].orEmpty().take(60)
            app.notebuddy.domain.ActionType.REMINDER -> a["title"].orEmpty()
            app.notebuddy.domain.ActionType.SUMMARIZE -> a["title"].orEmpty()
        }.ifBlank { action.type.name.lowercase().replace('_', ' ') }
    }
}
