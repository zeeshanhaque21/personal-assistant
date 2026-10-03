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
        // A kill mid-write can leave the file without a trailing newline. Appending straight onto that tail
        // would merge the two records into one unparseable line and lose BOTH. Detect a missing trailing byte
        // and separate the new record with its own leading newline.
        val needsSeparator = runCatching {
            file.isFile && file.length() > 0 && file.readBytes().last() != '\n'.code.toByte()
        }.getOrDefault(false)
        FileOutputStream(file, true).use { out ->
            val payload = (if (needsSeparator) "\n" else "") + record + "\n"
            out.write(payload.toByteArray(Charsets.UTF_8))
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
        // [bytes] is a byte count measured on disk (see size(), which returns file.length()). Cutting by
        // character count would misalign the remainder whenever a record contains any multi-byte UTF-8
        // (accented names, emoji, CJK), leaving a corrupt leading line and re-reading records that were
        // already reflected in the snapshot. Drop the first [bytes] bytes, then skip to the next record
        // boundary so a cut that lands inside a multi-byte sequence can never surface as a partial line.
        val raw = file.readBytes()
        val cut = bytes.coerceAtMost(raw.size.toLong()).toInt()
        var start = cut
        // Defensive record-boundary alignment: only if the cut landed inside a record (the byte before it is
        // not a newline) do we skip the damaged leading fragment to the next newline. A cut that already sits
        // on a boundary keeps the byte-exact suffix, so no complete record is ever dropped.
        if (start > 0 && start < raw.size && raw[start - 1] != '\n'.code.toByte()) {
            while (start < raw.size && raw[start] != '\n'.code.toByte()) start++
            if (start < raw.size) start++
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(raw, start, raw.size - start)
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
