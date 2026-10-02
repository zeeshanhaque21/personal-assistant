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
import java.io.File

/**
 * Plan Q30: one completion notification when a note's transcript is ready for review, and never a repeat.
 *
 * "Ready for review" means the pipeline produced proposed corrections. Because a note can be re-enriched,
 * the notifier keeps a small on-disk ledger of notes already announced and skips them; the same notification
 * id is reused per note so a genuine second pass replaces rather than stacks. Nothing here interrupts
 * recording, and the note list's Needs review badge is the durable signal - the notification is the nudge.
 */
internal object ReviewNotifier {

    private const val CHANNEL = "review"
    private const val TAG = "ReviewNotifier"

    /** The channel plus everything posted so far; created once per process, written only when [note] is new. */
    private var announced: MutableSet<String>? = null

    /**
     * Posts the review notification the first time a note has reviewable corrections. Returns true when it
     * posted (or would have posted) so the caller can suppress the suggestions notification; false when there
     * is nothing to review, meaning the suggestions notification is the right completion message.
     */
    fun notify(context: Context, note: Note): Boolean {
        if (!needsReview(note)) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // Still consume the announcement: the note is review-worthy, so suggestions must not replace it.
            return true
        }
        val ledgerFile = File(context.filesDir, "review-notified.txt")
        val sent = announced ?: load(ledgerFile).toMutableSet().also { announced = it }
        if (!sent.add(note.uid)) return true
        persist(ledgerFile, sent)

        val manager = context.getSystemService(NotificationManager::class.java) ?: return true
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Review", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val pending = note.transcript?.review?.corrections?.count { it.decision == app.notebuddy.domain.CorrectionDecision.PENDING } ?: 0
        val body = "The transcript has $pending suggested correction${if (pending == 1) "" else "s"}. Open to accept, reject or edit them."
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("Review: " + (note.title ?: note.summary?.take(40) ?: "your note"))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openNote(context, note.uid))
        runCatching { NotificationManagerCompat.from(context).notify(note.uid.hashCode(), builder.build()) }
            .onFailure { android.util.Log.w(TAG, "could not post review notification", it) }
        return true
    }

    private fun needsReview(note: Note): Boolean {
        val review = note.transcript?.review ?: return false
        return review.corrections.isNotEmpty() && !review.approved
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

    private fun load(file: File): Set<String> =
        runCatching { if (!file.exists()) emptySet() else file.readLines().filter { it.isNotBlank() }.toSet() }
            .getOrDefault(emptySet())

    private fun persist(file: File, sent: Set<String>) {
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(sent.joinToString("\n"))
            if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
        }.onFailure { android.util.Log.w(TAG, "could not persist the review-notified ledger", it) }
    }
}
