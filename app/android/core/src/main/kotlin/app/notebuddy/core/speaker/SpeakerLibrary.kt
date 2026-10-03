package app.notebuddy.core.speaker

import android.util.Log
import app.notebuddy.core.util.readText
import app.notebuddy.core.util.writeTextAtomic
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerPerson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.sqrt

/**
 * The persistent, on-this-phone library of user-confirmed people and their voice examples.
 *
 * Only an explicit user confirmation writes an example; a provisional [match] never trains the library.
 * A person's [SpeakerPerson.id] is stable and independent of their display name, so two people may share a
 * name without merging. Examples are keyed by (source, model) so the same recording contributes at most one
 * example per person and mismatched model versions/dimensions are never compared.
 *
 * Storage is a single atomically-written JSON file. A corrupt or unreadable file is quarantined rather than
 * deleted: a transient read failure must never silently wipe a user's enrolled voices.
 */
internal class SpeakerLibrary(private val file: File) {
    private data class Example(
        /** Provenance: every note source (origin:uid) that explicitly confirmed this content. */
        val sources: MutableSet<String>,
        /** Hash of the validated audio bytes. Two examples are independent only if their hashes differ. */
        val contentHash: String,
        val model: String,
        val vector: List<Float>,
    )
    private data class Person(val id: String, val name: String, val examples: List<Example>)
    private val mutex = Mutex()

    /**
     * Monotonic revision of persisted library state, bumped on every [save]. A consent that captured the library
     * before a concurrent forget/clear must abort if this changed, so evidence is never inserted for a decision
     * the user has since revoked. In-memory is sufficient: the app runs one library instance per process.
     */
    private var revision: Long = 0

    /** Current library revision; compare before and after a suspended recompute to detect a winning forget. */
    suspend fun revision(): Long = mutex.withLock { revision }

    private fun toPerson(p: Person) = SpeakerPerson(
        id = p.id,
        name = p.name,
        exampleCount = p.examples.size,
        sourceCount = p.examples.map { it.contentHash to it.model }.distinct().size,
    )

    suspend fun people(): List<SpeakerPerson> = mutex.withLock {
        load().map(::toPerson).sortedBy { it.name.lowercase() }
    }

    suspend fun person(id: String): SpeakerPerson? = mutex.withLock {
        load().firstOrNull { it.id == id }?.let(::toPerson)
    }

    /**
     * A conservative, UNCALIBRATED match used only to pre-fill a suggestion. The result is always provisional
     * ([SpeakerIdentity.MATCHED]) and never an automatic confirmed label.
     *
     * Requires [MATCH_THRESHOLD] plus [MATCH_MARGIN] separation from the next plausible person, and at least two
     * examples from distinct recording content ([Example.contentHash]) for the person. Comparisons are only made
     * against examples with the same model id and vector dimension.
     */
    suspend fun match(speaker: Speaker): Speaker = mutex.withLock {
        val vector = speaker.voiceEmbedding
        val model = speaker.embeddingModel
        if (!valid(vector) || model.isNullOrBlank()) return@withLock speaker
        val candidates = load().mapNotNull { person ->
            val scores = person.examples
                .filter { e -> e.model == model && e.vector.size == vector.size }
                .map { e -> cosine(vector, e.vector) }
                .filter { it.isFinite() }
                .sortedDescending()
            // Distinct recording content is required before a name can be auto-suggested at all. Only same-model
            // examples count, so a stale example under another model can neither enable nor block a suggestion.
            val sameModel = person.examples.filter { e -> e.model == model && e.vector.size == vector.size }
            val distinctContent = sameModel.map { it.contentHash }.distinct().size
            if (distinctContent < 2 || scores.size < 2) null else person to scores[1]
        }.sortedByDescending { it.second }
        val best = candidates.firstOrNull() ?: return@withLock speaker
        val runnerUp = candidates.getOrNull(1)?.second ?: -1f
        if (best.second < MATCH_THRESHOLD || best.second - runnerUp < MATCH_MARGIN) return@withLock speaker
        speaker.copy(label = best.first.name, personId = best.first.id, identity = SpeakerIdentity.MATCHED)
    }

    /**
     * The only path that enrolls a voice. [personId] null creates a new person; an existing id extends/renames
     * that person. [contentHash] is a hash of the validated audio: the same recording (same hash) replaces its
     * single example instead of counting as independent evidence, even under a different note uid.
     *
     * When [speaker] has no usable embedding on a compatible model, **no example is written and no
     * [SpeakerIdentity.CONFIRMED] is returned**: the name is applied as a per-note [SpeakerIdentity.LABELED]
     * so the UI never claims a remembered voice that does not exist. [remembered] reports whether an example
     * was actually stored.
     */
    suspend fun enroll(
        speaker: Speaker,
        source: String,
        contentHash: String?,
        model: String?,
        personId: String?,
        name: String,
    ): EnrollResult = mutex.withLock {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 100) { "Enter a name of at most 100 characters" }
        val people = load().toMutableList()
        val existing = personId?.let { id ->
            people.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Selected person no longer exists")
        }
        val person = existing ?: Person(UUID.randomUUID().toString(), clean, emptyList())
        val usableModel = model?.takeIf { it.isNotBlank() && valid(speaker.voiceEmbedding) }
        val usableHash = contentHash?.takeIf { it.isNotBlank() }
        if (usableModel == null || usableHash == null) {
            // No voiceprint to store: keep the name/identity association as a per-note label only.
            return@withLock EnrollResult(
                speaker = speaker.copy(label = clean, personId = existing?.id, identity = SpeakerIdentity.LABELED),
                remembered = false,
            )
        }
        val example = Example(mutableSetOf(source), usableHash, usableModel, speaker.voiceEmbedding)
        // One recording contributes at most one example per (person, model): the same content under a DIFFERENT
        // model is a different voice space and must not inflate the store or be silently merged. A second
        // confirmation of the same content under the same model ADDS provenance (the retained note keeps the
        // evidence) rather than replacing it, so deleting one duplicate cannot drop a still-owned example.
        val existingExample = person.examples.firstOrNull { it.contentHash == usableHash && it.model == usableModel }
        val examples = if (existingExample != null) {
            person.examples.map {
                if (it.contentHash == usableHash && it.model == usableModel) {
                    it.copy(sources = (it.sources + source).toMutableSet())
                } else {
                    it
                }
            }
        } else {
            (person.examples + example).takeLast(MAX_EXAMPLES)
        }
        val updated = person.copy(name = clean, examples = examples)
        people.removeAll { it.id == updated.id }
        people += updated
        save(people)
        EnrollResult(
            speaker = speaker.copy(label = updated.name, personId = updated.id, identity = SpeakerIdentity.CONFIRMED),
            remembered = true,
        )
    }

    data class EnrollResult(val speaker: Speaker, val remembered: Boolean)

    /**
     * Removes one note source's explicit provenance. An example is dropped only when no note that explicitly
     * confirmed that content remains, so deleting one duplicate keeps evidence a retained duplicate still backs.
     */
    suspend fun removeSource(source: String): Unit = mutex.withLock {
        val people = load()
        if (people.none { p -> p.examples.any { source in it.sources } }) return@withLock
        val next = people.map { p ->
            p.copy(examples = p.examples.mapNotNull { e ->
                if (source !in e.sources) e
                else (e.sources - source).takeIf { it.isNotEmpty() }?.let { e.copy(sources = it.toMutableSet()) }
            })
        }
        save(next)
    }

    /** Forget a person entirely: name plus every stored example. */
    suspend fun forgetPerson(id: String): Unit = mutex.withLock {
        val people = load()
        val next = people.filterNot { it.id == id }
        if (next.size == people.size) return@withLock
        save(next)
    }

    /** Keep the person and their name but drop every stored example, so they stop auto-matching. */
    suspend fun forgetVoices(id: String): Unit = mutex.withLock {
        val people = load()
        val person = people.firstOrNull { it.id == id } ?: return@withLock
        if (person.examples.isEmpty()) return@withLock
        save(people.map { if (it.id == id) it.copy(examples = emptyList()) else it })
    }

    suspend fun clear(): Unit = mutex.withLock { save(emptyList()) }

    private suspend fun load(): List<Person> {
        if (!file.exists()) return emptyList()
        val text = runCatching { readText(file) }.getOrNull()
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { parse(text) }.getOrElse { t ->
            // Never delete on failure: quarantine so the next save starts clean without losing the bytes.
            quarantine(t)
            emptyList()
        }
    }

    private fun parse(text: String): List<Person> {
        val root = JSONObject(text)
        require(root.getInt("version") == VERSION) { "Unsupported speaker library format" }
        val people = root.getJSONArray("people")
        return List(people.length()) { i ->
            val p = people.getJSONObject(i)
            val id = p.getString("id")
            val name = p.getString("name")
            require(id.isNotBlank() && name.isNotBlank()) { "Invalid speaker library record" }
            val examples = p.getJSONArray("examples")
            Person(id, name, List(examples.length()) { j ->
                val e = examples.getJSONObject(j)
                val v = e.getJSONArray("vector")
                val vector = List(v.length()) { v.getDouble(it).toFloat() }
                require(valid(vector)) { "Invalid stored voice embedding" }
                // Legacy fallback: old records carried a single `source` and no content hash; migrate the source
                // into the provenance set and use it as the content key so nothing falsely merges or double-counts.
                val legacySource = e.optString("source", "").ifBlank { "legacy-$id-$j" }
                val contentHash = e.optString("contentHash", "").ifBlank { legacySource }
                val sources = e.optJSONArray("sources")?.let { arr ->
                    List(arr.length()) { arr.getString(it) }.toMutableSet()
                } ?: mutableSetOf(legacySource)
                Example(sources, contentHash, e.getString("model"), vector)
            })
        }
    }

    private suspend fun quarantine(cause: Throwable) {
        val dest = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
        val moved = runCatching { file.renameTo(dest) }.getOrDefault(false)
        Log.w(TAG, "speaker library unreadable; quarantined=$moved to ${dest.name}", cause)
    }

    private suspend fun save(people: List<Person>) {
        revision++
        val rows = JSONArray()
        for (p in people) rows.put(JSONObject().put("id", p.id).put("name", p.name)
            .put("examples", JSONArray().apply {
                for (e in p.examples) put(JSONObject().put("contentHash", e.contentHash)
                    .put("model", e.model).put("vector", JSONArray(e.vector))
                    .put("sources", JSONArray().apply { for (s in e.sources) put(s) }))
            }))
        writeTextAtomic(file, JSONObject().put("version", VERSION).put("people", rows).toString())
    }

    companion object {
        private const val TAG = "SpeakerLibrary"
        private const val VERSION = 1
        private const val MAX_EXAMPLES = 12

        // Conservative initial gates. These are starting values, NOT measured confidence or a calibrated
        // probability: physical cross-recording acceptance must validate them before any auto-labeling is
        // treated as reliable. Until then matches stay provisional and require user confirmation.
        internal const val MATCH_THRESHOLD = 0.80f
        internal const val MATCH_MARGIN = 0.12f
        internal fun valid(v: List<Float>): Boolean = v.size in 2..1024 && v.all(Float::isFinite) && v.any { it != 0f }
        internal fun cosine(a: List<Float>, b: List<Float>): Float {
            if (!valid(a) || !valid(b) || a.size != b.size) return -1f
            val dot = a.indices.sumOf { a[it].toDouble() * b[it] }
            val norm = sqrt(a.sumOf { it.toDouble() * it } * b.sumOf { it.toDouble() * it })
            if (norm <= 0.0) return -1f
            return (dot / norm).toFloat().coerceIn(-1f, 1f)
        }
    }
}
