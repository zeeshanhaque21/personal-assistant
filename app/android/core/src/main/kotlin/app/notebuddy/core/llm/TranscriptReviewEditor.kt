package app.notebuddy.core.llm

import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.domain.TranscriptReview
import java.util.UUID

/** Changes address immutable raw turns; readable text is always reconstructed from those anchors. */
internal object TranscriptReviewEditor {
    fun propose(transcript: Transcript): Transcript {
        val corrections = transcript.segments.flatMapIndexed { index, segment ->
            differences(index, segment.rawText ?: segment.text, segment.text)
        }
        return transcript.copy(review = TranscriptReview(corrections = corrections))
    }

    fun decide(transcript: Transcript, id: String, accept: Boolean): Transcript {
        val review = requireNotNull(transcript.review) { "No review available" }
        require(review.corrections.any { it.id == id }) { "Correction no longer exists" }
        return rebuild(transcript, review.copy(approved = false, corrections = review.corrections.map {
            if (it.id == id) it.copy(decision = if (accept) CorrectionDecision.ACCEPTED else CorrectionDecision.REJECTED) else it
        }))
    }

    fun acceptAll(transcript: Transcript): Transcript {
        val review = requireNotNull(transcript.review)
        return rebuild(transcript, review.copy(approved = false, corrections = review.corrections.map {
            if (it.decision == CorrectionDecision.PENDING) it.copy(decision = CorrectionDecision.BULK_ACCEPTED) else it
        }))
    }

    fun edit(transcript: Transcript, index: Int, text: String): Transcript {
        require(index in transcript.segments.indices && text.isNotBlank()) { "Enter transcript text" }
        val segment = transcript.segments[index]
        val previous = transcript.review?.corrections.orEmpty()
        val changes = differences(index, segment.rawText ?: segment.text, text).map { change ->
            previous.firstOrNull { it.id == change.id } ?: change.copy(decision = CorrectionDecision.MANUAL)
        }
        val review = TranscriptReview(corrections = previous.filterNot { it.segment == index } + changes)
        return rebuild(transcript, review).copy(review = review.revokeIfEdited(transcript))
    }

    fun approve(transcript: Transcript): Transcript {
        val review = transcript.review ?: TranscriptReview()
        require(review.corrections.none { it.decision == CorrectionDecision.PENDING }) { "Accept or reject the remaining corrections first" }
        val approved = rebuild(transcript, review.copy(approved = true))
        return approved.copy(review = approved.review?.copy(approved = true, approvedText = approved.text))
    }

    /** The text of every turn that has any correction, for comparing one note state against another. */
    fun correctedText(transcript: Transcript): String =
        (transcript.review?.corrections ?: emptyList()).mapNotNull { c ->
            transcript.segments.getOrNull(c.segment)?.let { c.segment to it.text }
        }.distinct().sortedBy { it.first }.joinToString("\n") { it.second }

    private fun TranscriptReview.revokeIfEdited(from: Transcript): TranscriptReview =
        if (approved && correctedText(from.copy(review = this)) != approvedText.orEmpty()) {
            copy(approved = false, approvedText = null)
        } else {
            this
        }

    private fun rebuild(transcript: Transcript, review: TranscriptReview): Transcript {
        val segments = transcript.segments.mapIndexed { index, segment ->
            val raw = segment.rawText ?: segment.text
            val changes = review.corrections.filter { it.segment == index }.sortedBy { it.start }
            var cursor = 0
            val text = buildString {
                for (change in changes) {
                    require(change.start >= cursor && change.end in change.start..raw.length)
                    require(raw.substring(change.start, change.end) == change.original)
                    append(raw.substring(cursor, change.start))
                    append(if (change.decision == CorrectionDecision.REJECTED) change.original else change.replacement)
                    cursor = change.end
                }
                append(raw.substring(cursor))
            }
            segment.copy(text = text)
        }
        return transcript.copy(segments = segments,
            text = if (segments.isEmpty()) transcript.text else segments.joinToString("\n") { it.text },
            rawText = transcript.rawText ?: transcript.text, review = review)
    }

    internal fun differences(segment: Int, original: String, corrected: String): List<TranscriptCorrection> {
        if (original == corrected) return emptyList()
        val tokens = Regex("\\s+|\\S+")
        val a = tokens.findAll(original).map { it.value }.toList()
        val b = tokens.findAll(corrected).map { it.value }.toList()
        fun change(start: Int, end: Int, replacement: String): TranscriptCorrection {
            val raw = original.substring(start, end)
            val key = "$segment:$start:$end:$raw:$replacement"
            return TranscriptCorrection(UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8)).toString(),
                segment, start, end, raw, replacement)
        }
        // Bounded LCS; a very long turn gets one explicit whole-turn review instead of quadratic memory.
        if (a.size.toLong() * b.size > 250_000) return listOf(change(0, original.length, corrected))
        val lcs = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
            lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        }
        val out = mutableListOf<TranscriptCorrection>()
        var i = 0; var j = 0; var offset = 0
        while (i < a.size || j < b.size) {
            if (i < a.size && j < b.size && a[i] == b[j]) { offset += a[i].length; i++; j++; continue }
            val start = offset
            val replacement = StringBuilder()
            while (i < a.size || j < b.size) {
                if (i < a.size && j < b.size && a[i] == b[j]) break
                if (j < b.size && (i == a.size || lcs[i][j + 1] >= lcs[i + 1][j])) replacement.append(b[j++])
                else offset += a[i++].length
            }
            out += change(start, offset, replacement.toString())
        }
        return out
    }
}
