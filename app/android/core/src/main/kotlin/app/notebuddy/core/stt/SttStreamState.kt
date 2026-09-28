package app.notebuddy.core.stt

import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything a streaming transcription needs to continue after a restart, in a form that survives JSON.
 *
 * The offline path keeps the whole file in a `FloatArray` and everything derived from it (VAD cut points, per-chunk
 * words) in local variables, so a kill loses the run. This is that state made explicit and serializable: the caller
 * owns one instance, hands it to [ChunkedTranscriber.transcribeStream], and persists it whenever a chunk finishes.
 * On resume the same instance is loaded from disk and the loop continues at [offset] with the words already
 * decoded, which is why the final output is identical to an uninterrupted run — the decode loop's decisions depend
 * only on these fields, never on how many process lifetimes they were spread over.
 *
 * Bounded by the window size, not the file length: [speechEnds] is a few thousand ints for hours of audio and
 * [words] grows with the transcript, which the note would hold anyway.
 */
class SttStreamState {
    var totalFrames: Long = 0
    var sampleRate: Int = 16_000

    /** True once the VAD pass over the whole file has run; its cut points are in [speechEnds]. */
    var vadDone: Boolean = false

    /** Next chunk start, in frames. */
    var offset: Long = 0

    /** Index of the chunk at [offset]. */
    var index: Int = 0

    /** Speech-segment end frames, the only cut points trusted. */
    var speechEnds: IntArray = IntArray(0)

    /** Raw per-chunk words, in decode order; duplicates from chunk overlaps are removed when the result is built. */
    val words: MutableList<SttChunkWord> = ArrayList()

    /** Start frame of every chunk decoded so far, for diagnostics. */
    val chunkStarts: MutableList<Int> = ArrayList()

    /** Decode time accumulated so far, in ms. */
    var decodeMs: Long = 0

    /** True when every chunk has been decoded and [words] is the complete raw list. */
    var done: Boolean = false

    /**
     * Fraction of the audio position reached by the decode loop, i.e. `window / total windows`, or null while the
     * VAD pass runs. The pass is the first half of the wall clock but reads no window the user could count, so
     * reporting it would either claim windows that were not decoded (the old blend read 0.5 at decode start) or
     * sit at zero for minutes; null renders as an indeterminate ring, as the diarize and align stages do.
     */
    fun progress(): Float? {
        if (!vadDone || totalFrames <= 0) return null
        return (offset.toDouble() / totalFrames).coerceIn(0.0, 1.0).toFloat()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("totalFrames", totalFrames)
        put("sampleRate", sampleRate)
        put("vadDone", vadDone)
        put("offset", offset)
        put("index", index)
        put("decodeMs", decodeMs)
        put("done", done)
        put("speechEnds", JSONArray().apply { for (e in speechEnds) put(e) })
        put("chunkStarts", JSONArray().apply { for (s in chunkStarts) put(s) })
        put("words", JSONArray().apply {
            for (w in words) put(JSONObject().apply {
                put("c", w.chunk)
                put("t", w.text)
                put("s", w.startSec.toDouble())
                put("e", w.endSec.toDouble())
            })
        })
    }

    companion object {
        fun fromJson(o: JSONObject): SttStreamState = SttStreamState().apply {
            totalFrames = o.optLong("totalFrames")
            sampleRate = o.optInt("sampleRate", 16_000)
            vadDone = o.optBoolean("vadDone")
            offset = o.optLong("offset")
            index = o.optInt("index")
            decodeMs = o.optLong("decodeMs")
            done = o.optBoolean("done")
            val ends = o.optJSONArray("speechEnds")
            speechEnds = IntArray(ends?.length() ?: 0) { ends!!.getInt(it) }
            val starts = o.optJSONArray("chunkStarts")
            if (starts != null) for (i in 0 until starts.length()) chunkStarts += starts.getInt(i)
            val ws = o.optJSONArray("words")
            if (ws != null) for (i in 0 until ws.length()) {
                val w = ws.getJSONObject(i)
                words += SttChunkWord(w.getInt("c"), w.getString("t"), w.getDouble("s").toFloat(), w.getDouble("e").toFloat())
            }
        }
    }
}

/** One decoded word plus the chunk it came from, which is what the join dedup needs. */
data class SttChunkWord(val chunk: Int, val text: String, val startSec: Float, val endSec: Float)
