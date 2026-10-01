package app.notebuddy.core.store

import java.io.File
import java.io.FileOutputStream

/**
 * Per-device record of every note uid this phone has received. Sync downloads whatever the device lists that is
 * not in here, so each phone catches up independently of the device's own "transferred" flag (which only says
 * that *some* phone took the note). Entries outlive the note, so a note deleted in the app is not fetched again.
 */
internal class ReceivedLedger(private val dir: File, private val notesDir: File) {

    private fun file(mac: String) = File(dir, "${sanitize(mac)}.txt")

    /** Whether this phone already has (or had) note [uid] from [mac]. Notes on disk from before the ledger count. */
    @Synchronized
    fun has(mac: String, uid: String): Boolean {
        val key = sanitize(uid)
        if (File(notesDir, "${sanitize(mac)}_$key/note.json").isFile) return true
        val f = file(mac)
        return f.isFile && f.useLines { lines -> lines.any { it.trim() == key } }
    }

    @Synchronized
    fun add(mac: String, uid: String) {
        dir.mkdirs()
        FileOutputStream(file(mac), true).use { out ->
            out.write("${sanitize(uid)}\n".toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    // Note directories are named from sanitized uids, so the ledger stores the same form.
    private fun sanitize(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
