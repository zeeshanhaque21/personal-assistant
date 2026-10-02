package app.notebuddy.core.util

import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Append-only log whose last complete record wins on replay. A process kill mid-write can only damage the
 * trailing record, which is dropped on the next read.
 *
 * A reader that has consumed a record subscribes to [Journal.consume] to let it be truncated; a journal without
 * a consumer grows forever, which is why the correction memory truncates its journal itself after a load.
 */
internal fun interface RecordConsumer {
    fun recordConsumed(nextByteOffset: Long)
}

/** One journal file: records appended one per line, each a complete JSON object. */
internal class Journal(private val file: File) {

    /** Records still present, oldest first. */
    fun read(): List<String> {
        if (!file.isFile) return emptyList()
        return file.readText(Charsets.UTF_8).split('\n').filter { it.isNotBlank() }
    }

    /** Appends [record] as one durable line. Safe to call from any thread while a snapshot is being written. */
    fun append(record: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { out ->
            out.write((record + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    /**
     * Drops [bytes] from the front once they are safe to forget. Used by a journal that is its own snapshot:
     * a torn tail is acceptable only because a rewrite keeps the same last-record-wins contract.
     */
    fun truncateLeading(bytes: Int) {
        if (!file.isFile || bytes <= 0) return
        val text = file.readText(Charsets.UTF_8)
        if (bytes >= text.length) {
            file.delete()
            return
        }
        writeTextAtomic(file, text.substring(bytes))
    }

    fun delete() {
        if (file.exists()) file.delete()
    }

    /** Removes a trailing partial line left by a kill mid-write. */
    suspend fun recover() = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext
        val text = file.readText(Charsets.UTF_8)
        if (text.isNotEmpty() && !text.endsWith("\n")) {
            val cut = text.lastIndexOf('\n') + 1
            writeTextAtomic(file, text.substring(0, cut))
        }
    }
}
