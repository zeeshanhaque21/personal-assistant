package app.notebuddy.core.llm

import app.notebuddy.core.util.Journal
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

/**
 * Approved wording kept as contextual hints, never as replacement rules. No audio or voiceprints live here.
 *
 * Durability: every mutation appends to a journal; the snapshot plus the journal after it reconstruct the
 * current state. A kill between snapshot and append loses at most the in-flight change. The journal is
 * truncated only when the in-memory state is the fully replayed state, so a crash cannot drop a record that
 * was written but not yet reflected in a load.
 */
internal class CorrectionMemory(private val dir: File) {
    private val mutex = Mutex()
    private val snapshotFile = File(dir, "correction-memory.json")
    private val journal = Journal(File(dir, "correction-memory.log"))

    /** Currently loaded entries, or null when the state has never been read. */
    private var cached: MutableList<JSONObject>? = null
    private var journalOffset = 0L

    suspend fun entries(): List<LearnedCorrection> = mutex.withLock {
        load().mapNotNull { row ->
            val original = row.optString("original")
            val replacement = row.optString("replacement")
            // A row missing its wording cannot be used or shown; skip it rather than throw, so one damaged
            // record never hides the rest of the user's approved vocabulary.
            if (original.isBlank() || replacement.isBlank()) return@mapNotNull null
            LearnedCorrection(row.optString("id"), original, replacement,
                row.optString("personId").takeIf { it.isNotBlank() })
        }
    }

    suspend fun learn(note: Note, source: String) = mutex.withLock {
        val transcript = note.transcript ?: return@withLock
        val review = transcript.review ?: return@withLock
        if (!review.approved) return@withLock
        val rows = load()
        var changed = false
        for (change in review.corrections) {
            if (change.decision != CorrectionDecision.ACCEPTED && change.decision != CorrectionDecision.MANUAL) continue
            val from = change.original.trim()
            val to = change.replacement.trim()
            if (from.length !in 1..80 || to.length !in 1..80 || from == to || !to.any(Char::isLetter)) continue
            val segment = transcript.segments.getOrNull(change.segment) ?: continue
            // Validate the anchors before touching the cached rows. A correction whose offsets do not lie
            // inside its turn, or whose anchored text no longer matches the raw turn, is skipped like every
            // other rejectable change above: the row is never created or updated, so no unreviewed entry can
            // leak, and one malformed correction never blocks the valid ones.
            val raw = segment.rawText ?: segment.text
            if (change.start !in 0..raw.length || change.end !in change.start..raw.length) continue
            if (raw.substring(change.start, change.end) != change.original) continue
            val speaker = transcript.speakers.firstOrNull {
                it.id == segment.speakerId && it.identity == SpeakerIdentity.CONFIRMED
            } ?: continue // Only a confirmed person scopes a pattern; an unnamed turn learns nothing.
            val person = speaker.personId.orEmpty()
            val id = UUID.nameUUIDFromBytes("$person:$from:$to".toByteArray(Charsets.UTF_8)).toString()
            // Bounded, valid context; every index is now inside the turn.
            val context = raw.substring(maxOf(0, change.start - 60), minOf(raw.length, change.end + 60))
            val row = rows.firstOrNull { it.optString("id") == id }
                ?: JSONObject().put("id", id).put("original", from).put("replacement", to)
                    .put("personId", person).put("evidence", JSONArray()).also { rows += it }
            row.put("newEvidence", JSONObject().put("source", source).put("context", context))
            append(JSONObject().put("op", "evidence").put("id", id).put("source", source).put("context", context))
            changed = true
        }
        if (changed) save(rows)
    }

    /** Hints that are relevant to [text], optionally scoped to the confirmed people on the note. */
    suspend fun hints(text: String, confirmedPeople: Set<String>): String = mutex.withLock {
        val lower = text.lowercase()
        val candidates = load().mapNotNull { row ->
            val original = row.optString("original")
            val replacement = row.optString("replacement")
            // A damaged row cannot be offered as a hint; skip it rather than fail the whole correction pass.
            if (original.isBlank() || replacement.isBlank()) return@mapNotNull null
            val person = row.optString("personId")
            val applicable = person.isBlank() || person in confirmedPeople
            val relevant = lower.contains(original.lowercase()) || lower.contains(replacement.lowercase())
            if (applicable && relevant) original to replacement else null
        }.take(20)
        JSONArray().apply {
            candidates.forEach { (original, replacement) ->
                put(JSONObject().put("heard", original).put("approved", replacement))
            }
        }.toString()
    }

    /**
     * A deleted note loses its excerpts and source-specific evidence; the approved vocabulary entry survives
     * so names and jargon learned from it stay useful on other recordings.
     */
    suspend fun removeSource(source: String) = mutex.withLock {
        val rows = load()
        var changed = false
        for (row in rows) {
            val id = row.optString("id")
            if (id.isBlank()) continue // A row with no id cannot carry evidence; leave it untouched.
            row.remove("newEvidence")
            val evidence = row.optJSONArray("evidence") ?: JSONArray()
            val kept = JSONArray()
            var dropped = false
            for (i in 0 until evidence.length()) {
                val item = evidence.optJSONObject(i) ?: continue
                if (item.optString("source") == source) dropped = true else kept.put(item)
            }
            // Only journal and persist when this source actually had evidence here; an unrelated entry is
            // left byte-for-byte alone rather than rewritten.
            if (!dropped) continue
            append(JSONObject().put("op", "forget-source").put("id", id).put("source", source))
            row.put("evidence", kept)
            changed = true
        }
        if (changed) save(rows)
    }

    suspend fun forget(id: String) = mutex.withLock {
        append(JSONObject().put("op", "forget").put("id", id))
        save(load().filterNot { it.optString("id") == id })
    }

    suspend fun edit(id: String, replacement: String) = mutex.withLock {
        val value = replacement.trim()
        require(value.length in 1..80) { "Enter approved wording of at most 80 characters" }
        val rows = load()
        val row = rows.firstOrNull { it.optString("id") == id } ?: error("Correction no longer exists")
        // Conflicting examples stay evidence, not a universal rule: an edit clears them.
        row.put("replacement", value).put("evidence", JSONArray())
        append(JSONObject().put("op", "edit").put("id", id).put("replacement", value))
        save(rows)
    }

    private suspend fun save(rows: List<JSONObject>) {
        for (row in rows) row.remove("newEvidence")
        // Inert placeholder rows (a non-object snapshot element decoded to an empty object) carry no wording
        // and no id; drop them so a damaged element does not become a permanent blank row once written back.
        val durable = rows.filter { it.optString("id").isNotBlank() || it.optString("original").isNotBlank() }
        writeTextAtomic(snapshotFile,
            JSONObject().put("version", 1).put("entries", JSONArray(durable)).toString())
        cached = durable.toMutableList()
        journal.truncateLeading(journalOffset)
        journalOffset = 0
    }

    /** Fully replayed state: snapshot at open, then every journal record. */
    private suspend fun load(): MutableList<JSONObject> {
        cached?.let { return it }
        val rows = readSnapshot()
        journalOffset = journal.size()
        for (record in journal.read()) apply(rows, record)
        cached = rows
        return rows
    }

    private fun apply(rows: MutableList<JSONObject>, record: String) {
        val op = runCatching { JSONObject(record) }.getOrNull() ?: return
        when (op.optString("op")) {
            "evidence" -> {
                val row = rows.firstOrNull { it.optString("id") == op.optString("id") } ?: return
                val evidence = JSONArray()
                val current = row.optJSONArray("evidence") ?: JSONArray()
                for (i in 0 until current.length()) {
                    val item = current.optJSONObject(i) ?: continue
                    if (item.optString("source") != op.optString("source")) evidence.put(item)
                }
                evidence.put(JSONObject().put("source", op.optString("source")).put("context", op.optString("context")))
                row.put("evidence", evidence)
            }
            "forget-source" -> {
                val row = rows.firstOrNull { it.optString("id") == op.optString("id") } ?: return
                val evidence = JSONArray()
                val current = row.optJSONArray("evidence") ?: JSONArray()
                for (i in 0 until current.length()) {
                    val item = current.optJSONObject(i) ?: continue
                    if (item.optString("source") != op.optString("source")) evidence.put(item)
                }
                row.put("evidence", evidence)
            }
            "forget" -> rows.removeAll { it.optString("id") == op.optString("id") }
            "edit" -> {
                if (op.optString("id").isBlank() || op.optString("replacement").isBlank()) return
                rows.firstOrNull { it.optString("id") == op.optString("id") }
                    ?.put("replacement", op.optString("replacement"))?.put("evidence", JSONArray())
            }
        }
    }

    /**
     * Snapshot read with an explicit corruption policy, so one bad byte never bricks the whole memory and a
     * damaged store is never silently replaced with an empty one:
     *
     * - File absent: a normal first run, empty state.
     * - Root missing, unparseable, not a JSON object, or an unsupported/future version: the file is NOT
     *   interpreted as empty; its exact bytes are quarantined aside before continuing with an empty state, so
     *   a later mutation never overwrites the user's recoverable data and the original stays on disk.
     * - Root valid but `entries` missing or not an array: a valid empty state (no corrupt bytes to preserve).
     * - `entries` array with `null`/non-object elements: those elements are skipped, valid neighbours kept.
     */
    private suspend fun readSnapshot(): MutableList<JSONObject> {
        if (!snapshotFile.isFile) return mutableListOf()
        val text = readText(snapshotFile)
        val root = runCatching { JSONObject(text) }.getOrNull()
        if (root == null || root.optInt("version", -1) != 1) {
            quarantineSnapshot()
            return mutableListOf()
        }
        val entries = root.optJSONArray("entries") ?: return mutableListOf()
        return MutableList(entries.length()) { entries.optJSONObject(it) ?: JSONObject() }
    }

    /**
     * Moves a damaged snapshot aside under a unique name, preserving its exact bytes. Best effort: if the move
     * cannot happen the original is left untouched rather than deleted, and recovery is never claimed.
     */
    private fun quarantineSnapshot() {
        val target = File(dir, "correction-memory.corrupt-${System.currentTimeMillis()}.json")
        if (!snapshotFile.renameTo(target)) return
    }

    private fun append(record: JSONObject) {
        if (journalOffset == 0L) journalOffset = journal.size()
        journal.append(record.toString())
    }
}