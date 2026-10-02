package app.notebuddy.core.util

import java.io.File
import java.io.FileOutputStream

/**
 * Append-only log whose last complete record wins on replay. A process kill mid-write can only damage the
 * trailing record, which is dropped on the next load. Journal writes use append + fsync so a completed record
 * survives a kill; the reader that consumes records owns replacing the file with the reconstructed state.
 */
internal class Journal(private val file: File) {

    /** Records still present, oldest first. A trailing partial line is ignored. */
    fun read(): List<String> {
        if (!file.isFile) return emptyList()
        return file.readText(Charsets.UTF_8).split('\n').filter { it.isNotBlank() }
    }

    /** Appends [record] as one durable line. Safe to call while a snapshot is being written. */
    fun append(record: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { out ->
            out.write((record + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    /** Bytes currently on disk, for the reader to know how much it has replayed. */
    fun size(): Long = runCatching { if (file.isFile) file.length() else 0L }.getOrDefault(0L)

    /**
     * Drops [bytes] from the front once they are safe to forget. Called only when the in-memory state is the
     * fully replayed state, so truncation can never discard a record that was not reflected in that state.
     */
    fun truncateLeading(bytes: Long) {
        if (!file.isFile || bytes <= 0) return
        val text = file.readText(Charsets.UTF_8)
        val cut = bytes.coerceAtMost(text.length.toLong()).toInt()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.substring(cut).toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
        }
    }

    fun delete() {
        if (file.exists()) file.delete()
    }
}
