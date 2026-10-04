package app.notebuddy.core.device

import app.notebuddy.core.store.NoteCodec
import app.notebuddy.core.store.ReceivedLedger
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/** Completed-file transaction shared by both device AP and legacy LAN transport. */
internal suspend fun receiveCompletedNotes(
    http: DeviceHttp,
    host: String,
    mac: String,
    notesDir: File,
    received: ReceivedLedger,
    onNoteTransferred: suspend (Note, String?) -> Unit,
    deleteAfterTransfer: () -> Boolean,
    onProgress: suspend () -> Unit = {},
): Int {
    val remote = withContext(Dispatchers.IO) { http.listNotes(host, pendingOnly = false) }.distinctBy { it.uid }
    var count = 0
    for (r in remote) {
        if (!received.has(mac, r.uid)) {
            fun sanitize(value: String) = value.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dir = File(notesDir, "${sanitize(mac)}_${sanitize(r.uid)}").apply { mkdirs() }
            val target = File(dir, "audio.wav")
            withContext(Dispatchers.IO) { http.download(host, r.uid, r.bytes, target) }
            // The callback persists the note before returning. Receipt is fsynced
            // only after that succeeds, and remote ACK is always last.
            onNoteTransferred(
                Note(
                    uid = r.uid,
                    origin = NoteOrigin.Device(mac),
                    createdAt = if (r.created > 0) Instant.ofEpochSecond(r.created) else Instant.now(),
                    durationMs = r.durationMs,
                    title = null,
                    tags = r.tags,
                    status = NoteStatus.QUEUED,
                    audioPath = target.absolutePath,
                    transcript = null,
                    error = null,
                    recordingContext = r.context?.let(NoteCodec::recordingContextObject),
                ),
                null,
            )
            received.add(mac, r.uid)
            count++
        }
        // Retry a lost ACK even when the receipt already exists. Never delete
        // from the device before its durable ACK was accepted.
        if (!r.transferred) withContext(Dispatchers.IO) { http.ack(host, r.uid, null) }
        if (deleteAfterTransfer()) withContext(Dispatchers.IO) { http.deleteRemote(host, r.uid) }
        onProgress()
    }
    return count
}
