package app.notebuddy.core.speaker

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

/** Only user-confirmed examples enter the library; automatic matches never train themselves. */
internal class SpeakerLibrary(private val file: File) {
    private data class Example(val source: String, val model: String, val vector: List<Float>)
    private data class Person(val id: String, val name: String, val examples: List<Example>)
    private val mutex = Mutex()

    suspend fun people(): List<SpeakerPerson> = mutex.withLock {
        load().map { SpeakerPerson(it.id, it.name) }.sortedBy { it.name.lowercase() }
    }

    suspend fun match(speaker: Speaker): Speaker = mutex.withLock {
        if (!valid(speaker.voiceEmbedding) || speaker.embeddingModel == null) return@withLock speaker
        val candidates = load().mapNotNull { person ->
            val scores = person.examples.filter { it.model == speaker.embeddingModel }
                .map { cosine(speaker.voiceEmbedding, it.vector) }.sortedDescending()
            // Two independent, confirmed recordings are needed before assigning a name automatically.
            if (scores.size < 2) null else person to scores[1]
        }.sortedByDescending { it.second }
        val best = candidates.firstOrNull() ?: return@withLock speaker
        val runnerUp = candidates.getOrNull(1)?.second ?: -1f
        if (best.second < MATCH_THRESHOLD || best.second - runnerUp < MATCH_MARGIN) return@withLock speaker
        speaker.copy(label = best.first.name, personId = best.first.id, identity = SpeakerIdentity.MATCHED)
    }

    suspend fun confirm(speaker: Speaker, source: String, personId: String?, name: String): Speaker = mutex.withLock {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 100) { "Enter a name of at most 100 characters" }
        val people = load().toMutableList()
        val existing = personId?.let { id -> people.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Selected person no longer exists") }
        val person = existing ?: Person(UUID.randomUUID().toString(), clean, emptyList())
        val example = speaker.embeddingModel?.takeIf { valid(speaker.voiceEmbedding) }
            ?.let { Example(source, it, speaker.voiceEmbedding) }
        // One recording contributes at most one example per person, even when diarization split their voice.
        val examples = if (example == null) person.examples else
            (person.examples.filterNot { it.source == source } + example).takeLast(12)
        val updated = person.copy(name = clean, examples = examples)
        people.removeAll { it.id == updated.id }
        people += updated
        save(people)
        speaker.copy(label = updated.name, personId = updated.id, identity = SpeakerIdentity.CONFIRMED)
    }

    private suspend fun load(): List<Person> {
        if (!file.exists()) return emptyList()
        val root = JSONObject(readText(file))
        require(root.getInt("version") == 1) { "Unsupported speaker library format" }
        val people = root.getJSONArray("people")
        return List(people.length()) { i ->
            val p = people.getJSONObject(i)
            val examples = p.getJSONArray("examples")
            Person(p.getString("id"), p.getString("name"), List(examples.length()) { j ->
                val e = examples.getJSONObject(j)
                val v = e.getJSONArray("vector")
                val vector = List(v.length()) { v.getDouble(it).toFloat() }
                require(valid(vector)) { "Invalid stored voice embedding" }
                Example(e.getString("source"), e.getString("model"), vector)
            })
        }
    }

    private suspend fun save(people: List<Person>) {
        val rows = JSONArray()
        for (p in people) rows.put(JSONObject().put("id", p.id).put("name", p.name)
            .put("examples", JSONArray().apply {
                for (e in p.examples) put(JSONObject().put("source", e.source).put("model", e.model)
                    .put("vector", JSONArray(e.vector)))
            }))
        writeTextAtomic(file, JSONObject().put("version", 1).put("people", rows).toString())
    }

    companion object {
        // Conservative initial gates, not measured confidence or a calibrated probability.
        // Physical cross-recording acceptance must validate these before enabling production auto-labeling.
        internal const val MATCH_THRESHOLD = 0.80f
        internal const val MATCH_MARGIN = 0.12f
        internal fun valid(v: List<Float>): Boolean = v.size in 2..1024 && v.all(Float::isFinite) && v.any { it != 0f }
        internal fun cosine(a: List<Float>, b: List<Float>): Float {
            if (!valid(a) || !valid(b) || a.size != b.size) return -1f
            val dot = a.indices.sumOf { a[it].toDouble() * b[it] }
            val norm = sqrt(a.sumOf { it.toDouble() * it } * b.sumOf { it.toDouble() * it })
            return (dot / norm).toFloat().coerceIn(-1f, 1f)
        }
    }
}
