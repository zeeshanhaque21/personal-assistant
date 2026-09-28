package app.notebuddy.core.stt.google

import app.notebuddy.core.stt.SttResult
import app.notebuddy.core.stt.SttStreamState
import app.notebuddy.core.stt.SttWord
import kotlin.math.max

/**
 * Word times for engines that return only text (ML Kit basic; Google on-device below API 34, where word timings
 * are not part of the result bundle).
 *
 * The audio itself is the clock: [Pcm] measures where speech is, and this spreads the words over those spans in
 * order. Long words get more of their span than short ones, so the alignment stays monotonic and roughly right
 * without pretending to the per-word precision Parakeet gives.
 */
object WordTiming {

    fun distribute(words: List<String>, spans: List<FloatArray>, durationSec: Float): List<SttWord> {
        if (words.isEmpty()) return emptyList()
        val duration = if (durationSec > 0f) durationSec else 1f

        val clean = spans
            .map { floatArrayOf(it[0].coerceIn(0f, duration), it[1].coerceIn(0f, duration)) }
            .filter { it[1] > it[0] }
            .sortedBy { it[0] }
        if (clean.isEmpty()) return uniform(words, duration)

        // One word per span is the floor; more words than spans means the closest spans merge until they match.
        var merged = clean
        while (merged.size > words.size) {
            var at = 0
            var gap = Float.MAX_VALUE
            for (i in 0 until merged.size - 1) {
                val g = merged[i + 1][0] - merged[i][1]
                if (g < gap) {
                    gap = g
                    at = i
                }
            }
            val next = ArrayList<FloatArray>(merged.size - 1)
            for (i in merged.indices) {
                when (i) {
                    at -> next += floatArrayOf(merged[i][0], merged[i + 1][1])
                    at + 1 -> {}
                    else -> next += merged[i]
                }
            }
            merged = next
        }

        val counts = IntArray(merged.size) { 1 }
        var extra = words.size - merged.size
        if (extra > 0) {
            val weights = DoubleArray(merged.size) { (merged[it][1] - merged[it][0]).toDouble() }
            val total = weights.sum().let { if (it > 0.0) it else 1.0 }
            val exact = DoubleArray(merged.size) { extra * weights[it] / total }
            val base = IntArray(merged.size) { exact[it].toInt() }
            for (i in base.indices) {
                counts[i] += base[i]
                extra -= base[i]
            }
            // Largest remainder gets the leftovers, so the counts always add up to the word count.
            val order = (0 until merged.size).sortedByDescending { exact[it] - base[it] }
            var k = 0
            while (extra > 0) {
                counts[order[k % order.size]]++
                extra--
                k++
            }
        }

        val out = ArrayList<SttWord>(words.size)
        var w = 0
        for (s in merged.indices) {
            val from = merged[s][0]
            val to = merged[s][1]
            val n = counts[s]
            val lens = DoubleArray(n) { (words[w + it].length + 1).toDouble() }
            val sum = lens.sum()
            var t = from.toDouble()
            for (j in 0 until n) {
                val d = (to - from) * lens[j] / sum
                out += SttWord(words[w + j], t.toFloat(), (t + d).toFloat())
                t += d
            }
            w += n
        }
        return out
    }

    private fun uniform(words: List<String>, duration: Float): List<SttWord> {
        val lens = DoubleArray(words.size) { (words[it].length + 1).toDouble() }
        val sum = max(lens.sum(), 1e-9)
        val out = ArrayList<SttWord>(words.size)
        var t = 0.0
        for (i in words.indices) {
            val d = duration * lens[i] / sum
            out += SttWord(words[i], t.toFloat(), (t + d).toFloat())
            t += d
        }
        return out
    }

    /**
     * Platform word timings arrive as a start per word with no end, which would leave every word after the first
     * with a zero-length span (and the aligner with words it cannot place). Each word ends where the next begins;
     * the last one gets a short span bounded by the file.
     */
    fun fillEnds(words: List<SttWord>, durationSec: Float): List<SttWord> {
        if (words.isEmpty()) return words
        return words.mapIndexed { i, w ->
            val end = when {
                i + 1 < words.size -> words[i + 1].startSec
                durationSec > w.startSec -> durationSec
                else -> w.startSec + LAST_WORD_SEC
            }
            w.copy(endSec = end)
        }
    }

    private const val LAST_WORD_SEC = 0.4f
}

/** The result a resumed run returns without touching a model: the checkpoint already holds the words. */
internal fun sttResultOf(state: SttStreamState): SttResult {
    val words = state.words.map { SttWord(it.text, it.startSec, it.endSec) }
    return SttResult(words.joinToString(" ") { it.text }, words, state.decodeMs)
}

/** Plain text plus the engine's own word times when it has them. */
internal class Recognized(val text: String, val words: List<SttWord>? = null)
