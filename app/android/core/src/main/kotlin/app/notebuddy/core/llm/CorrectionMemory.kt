package app.notebuddy.core.llm

import app.notebuddy.core.util.Journal
import app.notebuddy.core.util.readText
import app.notebuddy.core.util.strictIntOrNull
import app.notebuddy.core.util.strictString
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

    /** False once a damaged snapshot could not be preserved; blocks any write that could overwrite it. */
    private var writable = true

    suspend fun entries(): List<LearnedCorrection> = mutex.withLock {
        load().mapNotNull { row ->
            // Wording must be an actual JSON string: a number or boolean must not be coerced into a rule.
            val original = row.strictString("original") ?: return@mapNotNull null
            val replacement = row.strictString("replacement") ?: return@mapNotNull null
            // A row missing its wording cannot be used or shown; skip it rather than throw, so one damaged
            // record never hides the rest of the user's approved vocabulary.
            if (original.isBlank() || replacement.isBlank()) return@mapNotNull null
            val id = row.strictString("id") ?: return@mapNotNull null
            LearnedCorrection(id, original, replacement,
                row.strictString("personId")?.takeIf { it.isNotBlank() })
        }
    }

    suspend fun learn(note: Note, source: String) = mutex.withLock {
        val transcript = note.transcript ?: return@withLock
        val review = transcript.review ?: return@withLock
        if (!review.approved) return@withLock
        val rows = load()
        // Fail closed: never record or adopt learning while a damaged snapshot is unpreservable.
        if (!writable) return@withLock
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
            }
            // Unconfirmed labels never scope a person's private patterns.
            val person = speaker?.personId.orEmpty()
            val id = UUID.nameUUIDFromBytes("$person:$from:$to".toByteArray(Charsets.UTF_8)).toString()
            // Bounded, valid context; every index is now inside the turn.
            val context = raw.substring(maxOf(0, change.start - 60), minOf(raw.length, change.end + 60))
            val row = rows.firstOrNull { it.strictString("id") == id }
                ?: JSONObject().put("id", id).put("original", from).put("replacement", to)
                    .put("personId", person).put("evidence", JSONArray()).also { rows += it }
            // Build the durable record once and apply it to the in-memory rows immediately, so the snapshot,
            // the journal and this instance's serving state all carry the same evidence. Staging it under a
            // transient key that save() strips (the previous shape) left the excerpt only in the journal; the
            // running instance never saw it, so removeSource found nothing to drop and the excerpt survived
            // and resurrected on the next process start (F1, F2).
            val record = JSONObject().put("op", "evidence").put("id", id).put("source", source).put("context", context)
            append(record)
            apply(rows, record.toString())
            changed = true
        }
        if (changed) save(rows)
    }

    /** Hints that are relevant to [text], optionally scoped to the confirmed people on the note. */
    suspend fun hints(text: String, confirmedPeople: Set<String>): String = mutex.withLock {
        val lower = text.lowercase()
        val candidates = load().mapNotNull { row ->
            val original = row.strictString("original") ?: return@mapNotNull null
            val replacement = row.strictString("replacement") ?: return@mapNotNull null
            // A damaged row cannot be offered as a hint; skip it rather than fail the whole correction pass.
            if (original.isBlank() || replacement.isBlank()) return@mapNotNull null
            val person = row.strictString("personId").orEmpty()
            val applicable = person.isBlank() || person in confirmedPeople
            val relevant = lower.contains(original.lowercase()) || lower.contains(replacement.lowercase())
            val evidence = row.optJSONArray("evidence")
            val contexts = (0 until (evidence?.length() ?: 0)).mapNotNull {
                evidence?.optJSONObject(it)?.strictString("context")
            }
            // Shared examples require surrounding subject overlap, not just the misspelled token. The overlap
            // is decided here, locally, against the stored excerpts; the excerpts themselves are never
            // serialized. Only the approved/confused vocabulary leaves this instance.
            val excluded = contextWords("$original $replacement")
            val words = contextWords(text) - excluded
            val contextual = person.isNotBlank() || contexts.isEmpty() || contexts.any {
                (contextWords(it) - excluded).any(words::contains)
            }
            if (applicable && relevant && contextual) original to replacement else null
        }.take(20)
        JSONArray().apply {
            candidates.forEach { (original, replacement) ->
                // hint payload: heard/approved only. Raw other-note excerpts (contexts) are evidence for local
                // gating, not content to ship to the selected (possibly remote) LLM backend (F6).
                put(JSONObject().put("heard", original).put("approved", replacement))
            }
        }.toString()
    }

    private fun contextWords(text: String): Set<String> = Regex("[\\p{L}\\p{N}]+")
        .findAll(text.lowercase()).map { it.value }
        .filter { it.length > 2 && it !in setOf("the", "and", "for", "that", "this", "with", "from", "please", "have", "was", "are", "you", "our", "their", "them") }
        .toSet()

    /**
     * A deleted note loses its excerpts and source-specific evidence; the approved vocabulary entry survives
     * so names and jargon learned from it stay useful on other recordings.
     */
    suspend fun removeSource(source: String) = mutex.withLock {
        val rows = load()
        if (!writable) return@withLock
        var changed = false
        for (row in rows) {
            val id = row.strictString("id")
            if (id.isNullOrBlank()) continue // A row with no string id cannot carry evidence; leave it untouched.
            val evidence = row.optJSONArray("evidence") ?: JSONArray()
            val kept = JSONArray()
            var dropped = false
            for (i in 0 until evidence.length()) {
                val item = evidence.optJSONObject(i) ?: continue
                if (item.strictString("source") == source) dropped = true else kept.put(item)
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
        val rows = load()
        if (!writable) return@withLock
        append(JSONObject().put("op", "forget").put("id", id))
        save(rows.filterNot { it.strictString("id") == id })
    }

    suspend fun edit(id: String, replacement: String) = mutex.withLock {
        val value = replacement.trim()
        require(value.length in 1..80) { "Enter approved wording of at most 80 characters" }
        val rows = load()
        val row = rows.firstOrNull { it.strictString("id") == id } ?: error("Correction no longer exists")
        // Conflicting examples stay evidence, not a universal rule: an edit clears them.
        row.put("replacement", value).put("evidence", JSONArray())
        if (!writable) return@withLock
        append(JSONObject().put("op", "edit").put("id", id).put("replacement", value))
        save(rows)
    }

    private suspend fun save(rows: List<JSONObject>) {
        // Fail closed: if a damaged snapshot could not be preserved, writing here would overwrite the user's
        // only recoverable copy. Refuse the write and leave the original untouched instead.
        if (!writable) return
        // Inert placeholder rows (a non-object snapshot element decoded to an empty object) carry no wording
        // and no id; drop them so a damaged element does not become a permanent blank row once written back.
        val durable = rows.filter { it.strictString("id")?.isNotBlank() == true || it.strictString("original")?.isNotBlank() == true }
        writeTextAtomic(snapshotFile,
            JSONObject().put("version", 1).put("entries", JSONArray(durable)).toString())
        cached = durable.toMutableList()
        journal.truncateLeading(journalOffset)
        journalOffset = 0
    }

    /** Fully replayed state: snapshot at open, then every journal record. */
    private suspend fun load(): MutableList<JSONObject> {
        cached?.let { return it }
        val snapshot = readSnapshot()
        // A snapshot that could not be preserved must not be written back over: mutations fail closed.
        writable = snapshot.loaded
        val rows = snapshot.rows
        journalOffset = journal.size()
        for (record in journal.read()) apply(rows, record)
        cached = rows
        return rows
    }

    private fun apply(rows: MutableList<JSONObject>, record: String) {
        val op = runCatching { JSONObject(record) }.getOrNull() ?: return
        val opId = op.strictString("id") ?: return
        when (op.strictString("op")) {
            "evidence" -> {
                val source = op.strictString("source") ?: return
                val row = rows.firstOrNull { it.strictString("id") == opId } ?: return
                val evidence = JSONArray()
                val current = row.optJSONArray("evidence") ?: JSONArray()
                for (i in 0 until current.length()) {
                    val item = current.optJSONObject(i) ?: continue
                    if (item.strictString("source") != source) evidence.put(item)
                }
                evidence.put(JSONObject().put("source", source).put("context", op.strictString("context").orEmpty()))
                row.put("evidence", evidence)
            }
            "forget-source" -> {
                val source = op.strictString("source") ?: return
                val row = rows.firstOrNull { it.strictString("id") == opId } ?: return
                val evidence = JSONArray()
                val current = row.optJSONArray("evidence") ?: JSONArray()
                for (i in 0 until current.length()) {
                    val item = current.optJSONObject(i) ?: continue
                    if (item.strictString("source") != source) evidence.put(item)
                }
                row.put("evidence", evidence)
            }
            "forget" -> rows.removeAll { it.strictString("id") == opId }
            "edit" -> {
                val replacement = op.strictString("replacement") ?: return
                if (replacement.isBlank()) return
                rows.firstOrNull { it.strictString("id") == opId }
                    ?.put("replacement", replacement)?.put("evidence", JSONArray())
            }
        }
    }

    /**
     * Snapshot read with an explicit, fail-closed corruption policy, so one bad byte never bricks the whole
     * memory and a damaged store is never silently replaced with an empty one:
     *
     * - File absent: a normal first run, empty state.
     * - Root unparseable, not a JSON object, an unsupported/absent/future version, or `entries` present but
     *   not an array: the file is NOT interpreted as empty. Its exact bytes are preserved aside first; if
     *   preservation cannot be verified the store is marked unavailable so a later save fails closed instead
     *   of overwriting the original.
     * - `entries` absent: a permitted empty snapshot (a valid write from this code never omits it, but an
     *   older reader may have; there is nothing recoverable to preserve).
     * - `entries` array with `null`/non-object elements: those elements are skipped, valid neighbours kept.
     */
    private suspend fun readSnapshot(): Snapshot {
        if (!snapshotFile.isFile) return Snapshot(rows = mutableListOf(), loaded = true)
        val text = readText(snapshotFile)
        val root = runCatching { JSONObject(text) }.getOrNull()
        val version = root?.strictIntOrNull("version")
        val entries = root?.opt("entries")
        val entriesValid = when {
            entries == null && root != null && !root.has("entries") -> true // absent: permitted empty
            entries is JSONArray -> true
            else -> false
        }
        if (root == null || version != 1 || !entriesValid) {
            // Preserve the exact bytes before any chance of replacement; fail closed if that cannot be verified.
            val preserved = quarantineSnapshot()
            return Snapshot(rows = mutableListOf(), loaded = preserved)
        }
        val array = entries as? JSONArray ?: return Snapshot(rows = mutableListOf(), loaded = true)
        return Snapshot(rows = MutableList(array.length()) { array.optJSONObject(it) ?: JSONObject() }, loaded = true)
    }

    /**
     * Moves a damaged snapshot aside under a unique, collision-safe name, preserving its exact bytes. Returns
     * true only when the bytes are verified present at the new path; a rename alone is not trusted, and the
     * original is never deleted. If preservation cannot be verified the caller must fail closed.
     */
    private fun quarantineSnapshot(): Boolean {
        val bytes = runCatching { snapshotFile.readBytes() }.getOrNull() ?: return false
        for (attempt in 0 until 1000) {
            val target = File(dir, "correction-memory.corrupt-${System.currentTimeMillis()}-$attempt.json")
            if (target.exists()) continue
            val moved = runCatching { snapshotFile.renameTo(target) }.getOrDefault(false)
            val ok = runCatching { target.isFile && target.readBytes().contentEquals(bytes) }.getOrDefault(false)
            if (ok) return true
            // A failed or unverifiable rename: undo a partial move so the original is not left ambiguous.
            if (moved && snapshotFile.isFile) runCatching { target.delete() }
        }
        return false
    }

    /** The snapshot state and whether it may be written back. A failed preservation blocks mutation. */
    private data class Snapshot(val rows: MutableList<JSONObject>, val loaded: Boolean)

    private fun append(record: JSONObject) {
        if (!writable) return
        if (journalOffset == 0L) journalOffset = journal.size()
        journal.append(record.toString())
    }
}
