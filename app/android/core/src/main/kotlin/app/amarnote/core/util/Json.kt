package app.amarnote.core.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** Small helpers shared by the whole engine. No third-party JSON: org.json ships with Android. */

/** Reads a whole file as UTF-8 text off the main thread. */
suspend fun readText(file: File): String = withContext(Dispatchers.IO) { file.readText(Charsets.UTF_8) }

/** Writes [text] to [file] through a sibling temp file and an atomic rename. */
suspend fun writeTextAtomic(file: File, text: String) = withContext(Dispatchers.IO) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    FileOutputStream(tmp).use { out ->
        out.write(text.toByteArray(Charsets.UTF_8))
        out.fd.sync()
    }
    if (!tmp.renameTo(file)) {
        // renameTo can fail on some file systems; fall back to copy + delete.
        tmp.copyTo(file, overwrite = true)
        tmp.delete()
    }
}

fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

fun JSONArray.toStringList(): List<String> = List(length()) { optString(it) }

fun Iterable<String>.toJsonArray(): JSONArray {
    val a = JSONArray()
    for (s in this) a.put(s)
    return a
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** Slug used in the GitHub markdown file name: lowercase alphanumerics and single dashes. */
fun slugify(text: String, maxWords: Int = 20): String {
    val words = text.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
        .split(' ')
        .filter { it.isNotEmpty() }
        .take(maxWords)
    val slug = words.joinToString("-")
    return slug.ifEmpty { "note" }
}

/** Formats an milliseconds offset as "H:MM:SS" or "M:SS". */
fun formatTimestamp(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

class DownloadStopped : IOException("download cancelled")
