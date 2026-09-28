package app.notebuddy.core.actions

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * Fires an in-app reminder (plan Q19): one notification at the time the note mentioned. Ported from Gallery's
 * `NotificationScheduleManager` (Apache-2.0) but backed by `AlarmManager` directly instead of a proto store,
 * because a reminder here only ever fires once.
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Reminder" }
        val message = intent.getStringExtra(EXTRA_MESSAGE).orEmpty()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            context,
            intent.getIntExtra(EXTRA_REQUEST_CODE, 0),
            context.packageManager.getLaunchIntentForPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        manager.notify(intent.getIntExtra(EXTRA_REQUEST_CODE, 0), notification)
    }

    companion object {
        private const val CHANNEL = "reminders"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_MESSAGE = "message"
        private const val EXTRA_REQUEST_CODE = "requestCode"

        /** The [PendingIntent] `ActionRunnerImpl` hands to `AlarmManager`. */
        fun pendingIntent(context: Context, requestCode: Int, title: String, message: String): PendingIntent {
            val intent = Intent(context, ReminderReceiver::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_MESSAGE, message)
                .putExtra(EXTRA_REQUEST_CODE, requestCode)
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }
}
