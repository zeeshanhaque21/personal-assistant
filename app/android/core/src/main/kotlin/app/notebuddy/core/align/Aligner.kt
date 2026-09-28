package app.notebuddy.core.align

import app.notebuddy.core.diar.SpeakerRun
import app.notebuddy.core.stt.SttWord
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Word

/**
 * Assigns a speaker to every ASR word by its midpoint against the diarization runs, then groups consecutive
 * words of the same speaker into segments.
 *
 * Diarization runs are in 10 ms mel frames. A word's midpoint decides its speaker; a word that lands in no
 * run keeps the previous word's speaker (or the first run's speaker when it precedes all speech).
 */
object Aligner {

    private const val FRAME_MS = 10L

    fun align(words: List<SttWord>, runs: List<SpeakerRun>, startFrameOffset: Int = 0): List<Word> {
        if (words.isEmpty()) return emptyList()
        val spans = runs.map {
            Span(
                speaker = it.speaker,
                startMs = (it.startFrame - startFrameOffset) * FRAME_MS,
                endMs = (it.endFrameExclusive - startFrameOffset) * FRAME_MS,
            )
        }.filter { it.endMs > it.startMs }

        val fallback = spans.firstOrNull()?.speaker
        var last = fallback
        return words.map { w ->
            val mid = ((w.startSec + w.endSec) / 2f * 1000f).toLong()
            val hit = spans.firstOrNull { mid >= it.startMs && mid < it.endMs }?.speaker ?: last
            if (hit != null) last = hit
            Word(
                text = w.text,
                startMs = (w.startSec * 1000f).toLong(),
                endMs = (w.endSec * 1000f).toLong(),
                speakerId = hit,
            )
        }
    }

    /** Groups consecutive same-speaker words into segments (no gap splitting, matches the UI contract). */
    fun segments(words: List<Word>): List<SpeakerSegment> {
        val out = ArrayList<SpeakerSegment>()
        var current: MutableList<Word> = ArrayList()
        var speaker: Int? = null
        fun flush() {
            if (current.isEmpty()) return
            val first = current.first()
            val last = current.last()
            out += SpeakerSegment(
                speakerId = speaker ?: 0,
                startMs = first.startMs,
                endMs = last.endMs,
                text = current.joinToString(" ") { it.text },
            )
            current = ArrayList()
        }
        for (w in words) {
            if (current.isNotEmpty() && w.speakerId != speaker) flush()
            speaker = w.speakerId
            current += w
        }
        flush()
        return out
    }

    /** Speaker list from the used ids, labelled "Speaker N" with N starting at 1, ordered by id. */
    fun speakers(words: List<Word>): List<Speaker> =
        words.mapNotNull { it.speakerId }.distinct().sorted().map { Speaker(it, "Speaker ${it + 1}") }

    private data class Span(val speaker: Int, val startMs: Long, val endMs: Long)
}
