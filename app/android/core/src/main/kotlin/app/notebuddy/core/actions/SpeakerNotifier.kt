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
import app.notebuddy.domain.needsIdentification
import app.notebuddy.domain.Note
/**
 * One actionable notification when a finished note has voices still needing identification. It reuses the
 * suggestion channel and replaces itself per note (same id), so a note never stacks endless prompts; the
 * note screen carries the full pending list.
 */
internal object SpeakerNotifier {

    private const val CHANNEL = "suggestions"

    fun notify(context: Context, note: Note) {
        val pending = note.transcript?.speakers?.filter { it.needsIdentification }.orEmpty()
        if (pending.isEmpty()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Suggestions", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val title = if (pending.size == 1) "Who is this speaker?" else "${pending.size} voices to identify"
        val body = pending.joinToString(", ") { it.label }.take(120)
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_myplaces)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openNote(context, note.uid))
        NotificationManagerCompat.from(context).notify(note.uid.hashCode(), builder.build())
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
}
