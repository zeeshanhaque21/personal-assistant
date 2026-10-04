package app.notebuddy.core.device

import app.notebuddy.core.net.Http
import app.notebuddy.core.util.sha256Hex
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * The device's LAN HTTP API (docs/PHONE_LINK_PROTOCOL.md, v1). Plain HTTP with a bearer token, served from a
 * literal IPv4/IPv6 address that came over BLE.
 */
internal class DeviceHttp(private val token: String, private val client: okhttp3.OkHttpClient = Http.client) {

    data class DeviceInfo(
        val name: String,
        val firmware: String,
        val mac: String,
        val batteryPct: Int?,
        val charging: Boolean?,
        val sdUsedMb: Int?,
        val sdTotalMb: Int?,
        val noteCount: Int,
        val pending: Int,
    )

    data class RemoteNote(
        val uid: String,
        val num: Int,
        val created: Long,
        val durationMs: Long,
        val bytes: Long,
        val tags: List<String>,
        val transferred: Boolean,
        /** The device's frozen context for this note, or null when it has none (legacy or context-less). */
        val context: JSONObject? = null,
    )

    private fun url(host: String, path: String) = "http://$host$path"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private fun request(host: String, path: String) = Request.Builder()
        .url(url(host, path))
        .header("Authorization", "Bearer $token")
        .header("User-Agent", "NoteBuddy-Android")
        .build()

    fun info(host: String): DeviceInfo {
        client.newCall(request(host, "/api/v1/info")).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("info HTTP ${resp.code}")
            val j = JSONObject(resp.body?.string() ?: throw IOException("empty info body"))
            return DeviceInfo(
                name = j.optString("name"),
                firmware = j.optString("fw"),
                mac = j.optString("mac"),
                batteryPct = j.optInt("bat").takeIf { j.has("bat") },
                charging = if (j.has("chg")) j.optBoolean("chg") else null,
                sdUsedMb = j.optInt("sd_used_mb").takeIf { j.has("sd_used_mb") },
                sdTotalMb = j.optInt("sd_total_mb").takeIf { j.has("sd_total_mb") },
                noteCount = j.optInt("notes"),
                pending = j.optInt("pending"),
            )
        }
    }

    fun listNotes(host: String, pendingOnly: Boolean): List<RemoteNote> {
        val path = if (pendingOnly) "/api/v1/notes?pending=1" else "/api/v1/notes"
        client.newCall(request(host, path)).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("notes HTTP ${resp.code}")
            val arr = JSONArray(resp.body?.string() ?: "[]")
            return List(arr.length()) { i ->
                val j = arr.getJSONObject(i)
                RemoteNote(
                    uid = j.getString("uid"),
                    num = j.optInt("num"),
                    created = j.optLong("created"),
                    durationMs = j.optLong("duration_ms"),
                    bytes = j.optLong("bytes"),
                    tags = runCatching { j.getJSONArray("tags") }.getOrNull()?.let { tags ->
                        List(tags.length()) { tags.optString(it) }
                    } ?: emptyList(),
                    transferred = j.optBoolean("transferred"),
                    context = j.optJSONObject("context"),
                )
            }
        }
    }

    /** Downloads one note to [target], resuming from a partial, and verifies the WAV before returning. */
    fun download(host: String, uid: String, expectedBytes: Long, target: File) {
        if (expectedBytes < 44) throw IOException("$uid: invalid WAV size")
        if (target.isFile && target.length() == expectedBytes && runCatching { verifyWav(target, uid) }.isSuccess) return
        val partial = File(target.parentFile, target.name + ".part")
        var offset = if (partial.isFile) partial.length() else 0L
        if (offset == expectedBytes) {
            if (runCatching { verifyWav(partial, uid) }.isSuccess) {
                if (!partial.renameTo(target)) throw IOException("could not atomically publish audio for $uid")
                return
            }
            if (!partial.delete()) throw IOException("could not discard invalid partial audio for $uid")
            offset = 0L
        }
        if (offset > expectedBytes) {
            partial.delete()
            offset = 0L
        }
        val req = request(host, "/api/v1/notes/$uid/audio").newBuilder()
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 416) {
                partial.delete()
                throw IOException("range rejected for $uid")
            }
            if (!resp.isSuccessful) throw IOException("audio HTTP ${resp.code} for $uid")
            val body = resp.body ?: throw IOException("empty audio body for $uid")
            val append = resp.code == 206
            if (append) {
                val range = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(resp.header("Content-Range").orEmpty())
                    ?: throw IOException("missing or invalid resume range for $uid")
                val values = range.groupValues.drop(1).map { it.toLongOrNull() }
                if (values != listOf(offset, expectedBytes - 1, expectedBytes)) throw IOException("wrong resume range for $uid")
            }
            if (!append) offset = 0L
            body.contentLength().let { cl ->
                if (cl >= 0 && offset + cl != expectedBytes && append) {
                    throw IOException("resume length mismatch for $uid: $offset+$cl != $expectedBytes")
                }
            }
            RandomAccessFile(partial, "rw").use { raf ->
                if (append) raf.seek(offset) else raf.setLength(0)
                body.byteStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    var written = offset
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        written += n
                        if (written > expectedBytes) throw IOException("oversized audio for $uid")
                    }
                    raf.fd.sync()
                }
            }
        }
        if (partial.length() != expectedBytes) {
            throw IOException("got ${partial.length()} bytes for $uid, expected $expectedBytes")
        }
        verifyWav(partial, uid)
        if (partial.length() == 0L) throw IOException("empty download for $uid")
        if (!partial.renameTo(target)) {
            throw IOException("could not atomically publish audio for $uid")
        }
    }

    fun ack(host: String, uid: String, title: String?): Unit {
        val body = JSONObject().apply { if (!title.isNullOrBlank()) put("title", title.take(40)) }
            .toString()
            .toByteArray(Charsets.UTF_8)
        val req = request(host, "/api/v1/notes/$uid/ack").newBuilder()
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 204 && !resp.isSuccessful) throw IOException("ack HTTP ${resp.code} for $uid")
        }
    }

    fun deleteRemote(host: String, uid: String) {
        val req = request(host, "/api/v1/notes/$uid").newBuilder().delete().build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 204 && resp.code != 404 && !resp.isSuccessful) {
                throw IOException("delete HTTP ${resp.code} for $uid")
            }
        }
    }

    /**
     * Sends the bounded recording-context update over the Wi-Fi session path, so a BLE handshake is not the only
     * way to keep the device current. Best-effort: the caller swallows failures so a context update never blocks
     * or fails a transfer. Body must be <= 480 bytes; oversize is rejected locally rather than sent.
     */
    fun sendContext(host: String, context: JSONObject): Boolean {
        val body = context.toString().toByteArray(Charsets.UTF_8)
        if (body.isEmpty() || body.size > CONTEXT_MAX_BYTES) return false
        val req = request(host, "/api/v1/context").newBuilder()
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("context HTTP ${resp.code}")
        }
        return true
    }

    /** RIFF header parses, 16 kHz mono s16, data chunk length matches the file. */
    private fun verifyWav(file: File, uid: String) {
        RandomAccessFile(file, "r").use { input ->
        fun tag() = ByteArray(4).also(input::readFully).toString(Charsets.US_ASCII)
        fun u32() = Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
        fun u16() = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xffff
        val size = input.length()
        if (size < 44 || tag() != "RIFF" || u32() != size - 8 || tag() != "WAVE")
            throw IOException("$uid: invalid RIFF/WAVE size or header")
        var pos = 12L
        var format = -1
        var channels = 0
        var rate = 0
        var bits = 0
        var dataLen = -1L
        while (pos + 8 <= size) {
            input.seek(pos)
            val id = tag()
            val len = u32()
            val body = pos + 8
            if (len > size - body) throw IOException("$uid: truncated $id chunk")
            when (id) {
                "fmt " -> {
                    if (len < 16) throw IOException("$uid: short fmt chunk")
                    format = u16()
                    channels = u16()
                    rate = u32().toInt()
                    input.seek(body + 14)
                    bits = u16()
                    if (format == 0xfffe && len >= 40) { input.seek(body + 24); format = u16() }
                }
                "data" -> dataLen = len
            }
            pos = body + len + (len and 1)
        }
        if (format != 1 || bits != 16) throw IOException("$uid: expected 16-bit PCM, got format=$format bits=$bits")
        if (channels != 1) throw IOException("$uid: expected mono, got $channels channels")
        if (rate != 16000) throw IOException("$uid: expected 16 kHz, got $rate")
        if (dataLen <= 0 || dataLen % 2 != 0L) throw IOException("$uid: invalid PCM data chunk")
        }
    }

    /** sha256 of a downloaded file, for the log line that records what was verified. */
    fun digest(file: File): String = sha256Hex(file)

    companion object {
        /** The firmware rejects a context body over 480 bytes (docs/PHONE_LINK_PROTOCOL.md). */
        const val CONTEXT_MAX_BYTES = 480
    }
}
