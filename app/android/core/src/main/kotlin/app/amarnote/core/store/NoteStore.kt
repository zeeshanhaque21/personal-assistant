package app.amarnote.core.store

import app.amarnote.core.util.optStringOrNull
import app.amarnote.core.util.readText
import app.amarnote.core.util.toJsonArray
import app.amarnote.core.util.toStringList
import app.amarnote.core.util.writeTextAtomic
import app.amarnote.domain.Note
import app.amarnote.domain.NoteStatus
import app.amarnote.domain.Speaker
import app.amarnote.domain.SpeakerSegment
import app.amarnote.domain.SyncState
import app.amarnote.domain.Transcript
import app.amarnote.domain.Word
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * On-disk representation of one note.
 *
 * Layout: filesDir/notes/<deviceMac>_<uid>/
 *   note.json      - this object (atomic write via temp + rename)
 *   audio.wav      - the verified transfer
 *   transcript.json - the transcript only, duplicated for tooling convenience
 *
 * No Room / KSP: a plain directory per note keeps the AGP 9 built-in-Kotlin toolchain risk at zero.
 */
internal object NoteCodec {

    fun json(note: Note): JSONObject = JSONObject().apply {
        put("uid", note.uid)
        put("deviceMac", note.deviceMac)
        put("createdAt", note.createdAt.toEpochMilli())
        put("durationMs", note.durationMs)
        put("title", note.title ?: JSONObject.NULL)
        put("tags", note.tags.toJsonArray())
        put("status", note.status.name)
        put("audioPath", note.audioPath ?: JSONObject.NULL)
        put("transcript", note.transcript?.let(::transcriptJson) ?: JSONObject.NULL)
        put("sync", syncJson(note.sync))
        put("error", note.error ?: JSONObject.NULL)
    }

    private fun transcriptJson(t: Transcript): JSONObject = JSONObject().apply {
        put("text", t.text)
        put("asrModel", t.asrModel)
        put("diarizationModel", t.diarizationModel)
        put("processingMs", t.processingMs)
        put("words", JSONArray().apply {
            for (w in t.words) put(JSONObject().apply {
                put("text", w.text)
                put("startMs", w.startMs)
                put("endMs", w.endMs)
                put("speakerId", w.speakerId ?: JSONObject.NULL)
            })
        })
        put("segments", JSONArray().apply {
            for (s in t.segments) put(JSONObject().apply {
                put("speakerId", s.speakerId)
                put("startMs", s.startMs)
                put("endMs", s.endMs)
                put("text", s.text)
            })
        })
        put("speakers", JSONArray().apply {
            for (s in t.speakers) put(JSONObject().apply {
                put("id", s.id)
                put("label", s.label)
            })
        })
    }

    private fun syncJson(s: SyncState): JSONObject = when (s) {
        is SyncState.Off -> JSONObject().put("state", "off")
        is SyncState.Pending -> JSONObject().put("state", "pending")
        is SyncState.Synced -> JSONObject().put("state", "synced")
            .put("at", s.at.toEpochMilli()).put("url", s.url)
        is SyncState.Failed -> JSONObject().put("state", "failed").put("message", s.message)
    }

    fun decode(json: JSONObject, fallbackAudio: File): Note {
        val deviceMac = json.getString("deviceMac")
        val uid = json.getString("uid")
        val transcript = json.optJSONObject("transcript")?.let(::transcriptFrom)
        val audioPath = json.optStringOrNull("audioPath")?.takeIf { File(it).exists() }
            ?: fallbackAudio.takeIf { it.exists() }?.absolutePath
        return Note(
            uid = uid,
            deviceMac = deviceMac,
            createdAt = Instant.ofEpochMilli(json.optLong("createdAt", 0L)),
            durationMs = json.optLong("durationMs", 0L),
            title = json.optStringOrNull("title"),
            tags = json.optJSONArray("tags")?.toStringList() ?: emptyList(),
            status = runCatching { NoteStatus.valueOf(json.optString("status")) }.getOrDefault(NoteStatus.QUEUED),
            audioPath = audioPath,
            transcript = transcript,
            sync = syncFrom(json.optJSONObject("sync")),
            error = json.optStringOrNull("error"),
        )
    }

    private fun transcriptFrom(j: JSONObject): Transcript = Transcript(
        text = j.optString("text"),
        asrModel = j.optString("asrModel"),
        diarizationModel = j.optString("diarizationModel"),
        processingMs = j.optLong("processingMs", 0L),
        words = j.optJSONArray("words")?.let { arr ->
            List(arr.length()) { i ->
                val w = arr.getJSONObject(i)
                Word(
                    text = w.getString("text"),
                    startMs = w.getLong("startMs"),
                    endMs = w.getLong("endMs"),
                    speakerId = if (w.isNull("speakerId")) null else w.getInt("speakerId"),
                )
            }
        } ?: emptyList(),
        segments = j.optJSONArray("segments")?.let { arr ->
            List(arr.length()) { i ->
                val s = arr.getJSONObject(i)
                SpeakerSegment(
                    speakerId = s.getInt("speakerId"),
                    startMs = s.getLong("startMs"),
                    endMs = s.getLong("endMs"),
                    text = s.getString("text"),
                )
            }
        } ?: emptyList(),
        speakers = j.optJSONArray("speakers")?.let { arr ->
            List(arr.length()) { i ->
                val s = arr.getJSONObject(i)
                Speaker(id = s.getInt("id"), label = s.getString("label"))
            }
        } ?: emptyList(),
    )

    private fun syncFrom(j: JSONObject?): SyncState {
        if (j == null) return SyncState.Off
        return when (j.optString("state")) {
            "off" -> SyncState.Off
            "pending" -> SyncState.Pending
            "synced" -> SyncState.Synced(
                at = Instant.ofEpochMilli(j.optLong("at", 0L)),
                url = j.optString("url"),
            )
            "failed" -> SyncState.Failed(j.optString("message"))
            else -> SyncState.Off
        }
    }
}

/** One note's directory: reads and writes note.json, audio.wav and transcript.json. */
internal class NoteStore(private val root: File) {

    fun dir(deviceMac: String, uid: String): File = File(root, "${sanitize(deviceMac)}_${sanitize(uid)}")

    fun audioFile(deviceMac: String, uid: String): File = File(dir(deviceMac, uid), "audio.wav")

    private fun jsonFile(deviceMac: String, uid: String): File = File(dir(deviceMac, uid), "note.json")

    private fun transcriptFile(deviceMac: String, uid: String): File = File(dir(deviceMac, uid), "transcript.json")

    /** All notes on disk, newest first. Skips unreadable directories rather than throwing. */
    suspend fun loadAll(): List<Note> {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        val out = ArrayList<Note>(dirs.size)
        for (d in dirs) {
            val jf = File(d, "note.json")
            if (!jf.isFile) continue
            runCatching {
                val json = JSONObject(readText(jf))
                NoteCodec.decode(json, File(d, "audio.wav"))
            }.onSuccess { out += it }
        }
        out.sortByDescending { it.createdAt }
        return out
    }

    suspend fun save(note: Note) {
        writeTextAtomic(jsonFile(note.deviceMac, note.uid), NoteCodec.json(note).toString())
        note.transcript?.let { t ->
            writeTextAtomic(transcriptFile(note.deviceMac, note.uid),
                NoteCodec.json(note).optJSONObject("transcript")!!.toString())
        }
    }

    fun delete(note: Note) {
        dir(note.deviceMac, note.uid).deleteRecursively()
    }

    private fun sanitize(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
