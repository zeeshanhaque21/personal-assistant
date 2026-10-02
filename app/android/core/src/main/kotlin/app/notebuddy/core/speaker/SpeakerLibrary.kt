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
    private data class Example(val source: String, val model: String, val vector: List<Float>)
    private data class Person(val id: String, val name: String, val examples: List<Example>)
    private val mutex = Mutex()

    suspend fun people(): List<SpeakerPerson> = mutex.withLock {
        load().map {
            SpeakerPerson(
                id = it.id,
                name = it.name,
                exampleCount = it.examples.size,
                sourceCount = it.examples.map { e -> e.source }.distinct().size,
            )
        }.sortedBy { it.name.lowercase() }
    }

    suspend fun person(id: String): SpeakerPerson? = mutex.withLock {
        load().firstOrNull { it.id == id }?.let {
            SpeakerPerson(it.id, it.name, it.examples.size, it.examples.map { e -> e.source }.distinct().size)
        }
    }

    /**
     * A conservative, UNCALIBRATED match used only to pre-fill a suggestion. The result is always provisional
     * ([SpeakerIdentity.MATCHED]) and never an automatic confirmed label.
     *
     * Requires [MATCH_THRESHOLD] plus [MATCH_MARGIN] separation from the next plausible person, and at least two
     * independent, user-confirmed recordings for the person. Comparisons are only made against examples with the
     * same model id and vector dimension.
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
            // Two independent recordings are needed before a name can be auto-suggested at all.
            if (scores.size < 2) null else person to scores[1]
        }.sortedByDescending { it.second }
        val best = candidates.firstOrNull() ?: return@withLock speaker
        val runnerUp = candidates.getOrNull(1)?.second ?: -1f
        if (best.second < MATCH_THRESHOLD || best.second - runnerUp < MATCH_MARGIN) return@withLock speaker
        speaker.copy(label = best.first.name, personId = best.first.id, identity = SpeakerIdentity.MATCHED)
    }

    /**
     * The only path that enrolls a voice. [personId] null creates a new person; an existing id renames/extends
     * that person. [source] identifies the recording, so confirming the same recording again replaces its one
     * example instead of counting as independent evidence.
     */
    suspend fun confirm(speaker: Speaker, source: String, personId: String?, name: String): Speaker = mutex.withLock {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 100) { "Enter a name of at most 100 characters" }
        val people = load().toMutableList()
        val existing = personId?.let { id ->
            people.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Selected person no longer exists")
        }
        val person = existing ?: Person(UUID.randomUUID().toString(), clean, emptyList())
        val example = speaker.embeddingModel?.takeIf { valid(speaker.voiceEmbedding) }
            ?.let { Example(source, it, speaker.voiceEmbedding) }
        // One recording contributes at most one example per person, even when diarization split their voice.
        val examples = if (example == null) person.examples else
            (person.examples.filterNot { it.source == source } + example).takeLast(MAX_EXAMPLES)
        val updated = person.copy(name = clean, examples = examples)
        people.removeAll { it.id == updated.id }
        people += updated
        save(people)
        speaker.copy(label = updated.name, personId = updated.id, identity = SpeakerIdentity.CONFIRMED)
    }

    /** Drops the examples extracted from one recording across every person; used when a note is deleted. */
    suspend fun removeSource(source: String): Unit = mutex.withLock {
        val people = load()
        if (people.none { p -> p.examples.any { it.source == source } }) return@withLock
        save(people.map { p -> p.copy(examples = p.examples.filterNot { it.source == source }) })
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
                Example(e.getString("source"), e.getString("model"), vector)
            })
        }
    }

    private suspend fun quarantine(cause: Throwable) {
        val dest = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
        val moved = runCatching { file.renameTo(dest) }.getOrDefault(false)
        Log.w(TAG, "speaker library unreadable; quarantined=$moved to ${dest.name}", cause)
    }

    private suspend fun save(people: List<Person>) {
        val rows = JSONArray()
        for (p in people) rows.put(JSONObject().put("id", p.id).put("name", p.name)
            .put("examples", JSONArray().apply {
                for (e in p.examples) put(JSONObject().put("source", e.source).put("model", e.model)
                    .put("vector", JSONArray(e.vector)))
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
