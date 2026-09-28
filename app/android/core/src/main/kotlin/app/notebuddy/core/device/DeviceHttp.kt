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
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The device's LAN HTTP API (docs/PHONE_LINK_PROTOCOL.md, v1). Plain HTTP with a bearer token, served from a
 * literal IPv4/IPv6 address that came over BLE.
 */
internal class DeviceHttp(private val token: String) {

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
    )

    private fun url(host: String, path: String) = "http://$host$path"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private fun request(host: String, path: String) = Request.Builder()
        .url(url(host, path))
        .header("Authorization", "Bearer $token")
        .header("User-Agent", "NoteBuddy-Android")
        .build()

    fun info(host: String): DeviceInfo {
        Http.client.newCall(request(host, "/api/v1/info")).execute().use { resp ->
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
        Http.client.newCall(request(host, path)).execute().use { resp ->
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
                )
            }
        }
    }

    /** Downloads one note to [target], resuming from a partial, and verifies the WAV before returning. */
    fun download(host: String, uid: String, expectedBytes: Long, target: File) {
        val partial = File(target.parentFile, target.name + ".part")
        var offset = if (partial.isFile) partial.length() else 0L
        if (offset >= expectedBytes) {
            partial.delete()
            offset = 0L
        }
        val req = request(host, "/api/v1/notes/$uid/audio").newBuilder()
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        Http.streaming.newCall(req).execute().use { resp ->
            if (resp.code == 416) {
                partial.delete()
                throw IOException("range rejected for $uid")
            }
            if (!resp.isSuccessful) throw IOException("audio HTTP ${resp.code} for $uid")
            val body = resp.body ?: throw IOException("empty audio body for $uid")
            val append = resp.code == 206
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
            partial.copyTo(target, overwrite = true)
            partial.delete()
        }
    }

    fun ack(host: String, uid: String, title: String?): Unit {
        val body = JSONObject().apply { if (!title.isNullOrBlank()) put("title", title.take(40)) }
            .toString()
            .toByteArray(Charsets.UTF_8)
        val req = request(host, "/api/v1/notes/$uid/ack").newBuilder()
            .post(body.toRequestBody(JSON))
            .build()
        Http.client.newCall(req).execute().use { resp ->
            if (resp.code != 204 && !resp.isSuccessful) throw IOException("ack HTTP ${resp.code} for $uid")
        }
    }

    fun deleteRemote(host: String, uid: String) {
        val req = request(host, "/api/v1/notes/$uid").newBuilder().delete().build()
        Http.client.newCall(req).execute().use { resp ->
            if (resp.code != 204 && resp.code != 404 && !resp.isSuccessful) {
                throw IOException("delete HTTP ${resp.code} for $uid")
            }
        }
    }

    /** RIFF header parses, 16 kHz mono s16, data chunk length matches the file. */
    private fun verifyWav(file: File, uid: String) {
        val bytes = file.readBytes()
        if (bytes.size < 44) throw IOException("$uid: too small to be a WAV")
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(at: Int) = String(ByteArray(4) { bb.get(at + it) }, Charsets.US_ASCII)
        if (tag(0) != "RIFF" || tag(8) != "WAVE") throw IOException("$uid: not a RIFF/WAVE file")
        var pos = 12
        var format = -1
        var channels = 0
        var rate = 0
        var bits = 0
        var dataLen = -1
        while (pos + 8 <= bb.limit()) {
            val id = tag(pos)
            val len = bb.getInt(pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    format = bb.getShort(body).toInt() and 0xffff
                    channels = bb.getShort(body + 2).toInt()
                    rate = bb.getInt(body + 4)
                    bits = bb.getShort(body + 14).toInt()
                    if (format == 0xfffe && len >= 26) format = bb.getShort(body + 24).toInt() and 0xffff
                }
                "data" -> dataLen = len
            }
            pos = body + len + (len and 1)
        }
        if (format != 1 || bits != 16) throw IOException("$uid: expected 16-bit PCM, got format=$format bits=$bits")
        if (channels != 1) throw IOException("$uid: expected mono, got $channels channels")
        if (rate != 16000) throw IOException("$uid: expected 16 kHz, got $rate")
        if (dataLen < 0) throw IOException("$uid: no data chunk")
        val expected = 44L + dataLen
        if (bytes.size.toLong() < expected) throw IOException("$uid: truncated data chunk")
    }

    /** sha256 of a downloaded file, for the log line that records what was verified. */
    fun digest(file: File): String = sha256Hex(file)
}
