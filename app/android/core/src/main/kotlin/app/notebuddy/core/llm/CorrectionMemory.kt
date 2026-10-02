package app.notebuddy.core.llm

import app.notebuddy.core.util.readText
import app.notebuddy.core.util.writeTextAtomic
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.LearnedCorrection
import app.notebuddy.domain.Note
import app.notebuddy.domain.SpeakerIdentity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Approved, contextual hints, not replacement rules; no audio or voiceprints are stored here. */
internal class CorrectionMemory(private val file: File) {
    private val mutex = Mutex()

    suspend fun entries(): List<LearnedCorrection> = mutex.withLock {
        load().map { row -> LearnedCorrection(row.getString("id"), row.getString("original"),
            row.getString("replacement"), row.optString("personId").takeIf { it.isNotBlank() }) }
    }

    suspend fun learn(note: Note, source: String) = mutex.withLock {
        val transcript = note.transcript ?: return@withLock
        // Local val: `review` is declared in :domain, so Kotlin cannot smart-cast it across modules.
        val review = transcript.review ?: return@withLock
        if (!review.approved) return@withLock
        val rows = load().toMutableList()
        for (change in review.corrections) {
            if (change.decision !in listOf(CorrectionDecision.ACCEPTED, CorrectionDecision.MANUAL)) continue
            val from = change.original.trim(); val to = change.replacement.trim()
            if (from.length !in 1..80 || to.length !in 1..80 || from == to || !to.any(Char::isLetter)) continue
            val segment = transcript.segments.getOrNull(change.segment) ?: continue
            val speaker = transcript.speakers.firstOrNull { it.id == segment.speakerId && it.identity == SpeakerIdentity.CONFIRMED }
            val person = speaker?.personId.orEmpty()
            val id = UUID.nameUUIDFromBytes("$person:$from:$to".toByteArray(Charsets.UTF_8)).toString()
            val row = rows.firstOrNull { it.getString("id") == id }
                ?: JSONObject().put("id", id).put("original", from).put("replacement", to).put("personId", person)
                    .put("evidence", JSONArray()).also { rows += it }
            val evidence = row.getJSONArray("evidence")
            val kept = JSONArray()
            for (i in 0 until evidence.length()) if (evidence.getJSONObject(i).getString("source") != source) kept.put(evidence.getJSONObject(i))
            val raw = segment.rawText ?: segment.text
            kept.put(JSONObject().put("source", source).put("context",
                raw.substring(maxOf(0, change.start - 60), minOf(raw.length, change.end + 60))))
            row.put("evidence", kept)
        }
        save(rows)
    }

    suspend fun hints(text: String, confirmedPeople: Set<String>): String = mutex.withLock {
        val lower = text.lowercase()
        val candidates = load().filter { row ->
            val person = row.optString("personId")
            (person.isBlank() || person in confirmedPeople) &&
                (lower.contains(row.getString("original").lowercase()) || lower.contains(row.getString("replacement").lowercase()))
        }.take(20)
        JSONArray().apply {
            candidates.forEach { put(JSONObject().put("heard", it.getString("original")).put("approved", it.getString("replacement"))) }
        }.toString()
    }

    suspend fun removeSource(source: String) = mutex.withLock {
        val rows = load()
        for (row in rows) {
            val evidence = row.getJSONArray("evidence")
            row.put("evidence", JSONArray().apply {
                for (i in 0 until evidence.length()) if (evidence.getJSONObject(i).getString("source") != source) put(evidence.getJSONObject(i))
            })
        }
        save(rows)
    }

    suspend fun forget(id: String) = mutex.withLock { save(load().filterNot { it.getString("id") == id }) }
    suspend fun edit(id: String, replacement: String) = mutex.withLock {
        val value = replacement.trim()
        require(value.length in 1..80) { "Enter approved wording of at most 80 characters" }
        val rows = load()
        val row = rows.firstOrNull { it.getString("id") == id } ?: error("Correction no longer exists")
        row.put("replacement", value).put("evidence", JSONArray())
        save(rows)
    }

    private suspend fun load(): List<JSONObject> {
        if (!file.exists()) return emptyList()
        val root = JSONObject(readText(file))
        require(root.getInt("version") == 1) { "Unsupported correction memory format" }
        val entries = root.getJSONArray("entries")
        return List(entries.length()) { entries.getJSONObject(it) }
    }
    private suspend fun save(rows: List<JSONObject>) = writeTextAtomic(file,
        JSONObject().put("version", 1).put("entries", JSONArray(rows)).toString())
}
