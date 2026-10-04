package app.notebuddy.core.util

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

/**
 * The value at [key] only when it is an actual JSON string. Numbers, booleans and null are not strings and
 * must not be coerced into a rule, an id or a person: that would launder a damaged record into a usable one.
 */
fun JSONObject.strictString(key: String): String? =
    opt(key) as? String

/**
 * The value at [key] only when it is an actual JSON integer (Int or Long), never a Double or a String.
 *
 * A 64-bit value outside [Int.MIN_VALUE]..[Int.MAX_VALUE] is REJECTED rather than truncated: `Long.toInt()`
 * wraps (4294967296 becomes 0, 4294967297 becomes 1), which would launder an out-of-range or damaged version
 * into a plausible small integer. Only values that fit an Int are returned.
 */
fun JSONObject.strictIntOrNull(key: String): Int? = when (val v = opt(key)) {
    is Int -> v
    is Long -> v.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
    else -> null
}
/**
 * The value at [key] only when it is an actual JSON boolean, never the string "true", the number 1, or null.
 *
 * `org.json`'s `optBoolean` coerces a string "true"/"false" and throws or returns a default for other shapes,
 * which would launder a damaged or forged field into a trusted flag. This returns null unless the value is a
 * genuine JSON boolean, so the caller can apply its own safe default.
 */
fun JSONObject.strictBoolOrNull(key: String): Boolean? =
    opt(key) as? Boolean

/** Numeric presence-aware reads: a JSON null or a missing key yields null, never 0. */
fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key)) null else optLong(key)
fun JSONObject.optIntOrNull(key: String): Int? = if (isNull(key)) null else optInt(key)
fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (isNull(key)) null else optDouble(key).takeIf { it.isFinite() }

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


/** Formats an milliseconds offset as "H:MM:SS" or "M:SS". */
fun formatTimestamp(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

class DownloadStopped : IOException("download cancelled")
