package app.notebuddy.core.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-arithmetic tests for [ChunkedTranscriber.nextOffset], the rule that stops word loss on long notes. No model,
 * no device.
 *
 * The measured failure this locks down: Parakeet was given a 20 s window and sometimes decoded only 12.8 s of it,
 * silently dropping the tail. A fixed overlap step then left the dropped span covered by no chunk's output. The
 * rule must therefore restart before the decoder's *actual* stop, not before the window end.
 */
class ChunkAdvanceTest {

    private val sampleRate = 16000
    private val overlap = (sampleRate * ChunkedTranscriber.OVERLAP_SECONDS).toInt()
    private val leadIn = (sampleRate * ChunkedTranscriber.LEAD_IN_SECONDS).toInt()

    @Test
    fun aThirtySecondClipIsASinglePassNotASplitAtTheLongNoteWindow() {
        // Measured regression: splitting a 30 s clip at the 20 s long-note window lost an interior phrase and dropped
        // 75 words to 69 (WER 0.1125 -> 0.175). The single-chunk threshold must therefore be at least 30 s, and it is
        // deliberately above the long-note window.
        val clip30s = 30 * sampleRate
        assertTrue(
            "a 30 s clip must fit in the single-chunk threshold (${ChunkedTranscriber.SINGLE_CHUNK_MAX_SECONDS}s)",
            clip30s <= ChunkedTranscriber.SINGLE_CHUNK_MAX_SECONDS * sampleRate,
        )
        assertTrue(
            "the single-chunk threshold must exceed the long-note window so a 30 s clip is never split",
            ChunkedTranscriber.SINGLE_CHUNK_MAX_SECONDS > ChunkedTranscriber.MAX_CHUNK_SECONDS,
        )
    }

    @Test
    fun decoderStopsShortRestartsBeforeTheStopSoTheTailIsRedone() {
        // The exact on-device case: window [17.5s, 37.5s], decoder stopped at 12.8 s into the window (= 30.3 s).
        val offset = (17.5 * sampleRate).toInt()
        val end = (37.5 * sampleRate).toInt()
        val stop = offset + (12.8 * sampleRate).toInt()
        val next = ChunkedTranscriber.nextOffset(offset, end, stop, overlap, leadIn)
        // Must be before the stop (so the dropped audio is re-covered), and ahead of the current offset.
        assertTrue("next $next must re-enter before the decode stop $stop", next < stop)
        assertTrue("next $next must advance past offset $offset", next > offset)
        // Concretely: stop - 1 s lead-in = 29.3 s.
        assertEquals(offset + (11.8 * sampleRate).toInt(), next)
    }

    @Test
    fun decoderConsumesTheWindowAdvancesByThePlainOverlapStep() {
        // A healthy chunk decoded its whole window; do not re-decode, just step by the overlap.
        val offset = 0
        val end = (20.0 * sampleRate).toInt()
        val stop = end // stopped at the window end
        val next = ChunkedTranscriber.nextOffset(offset, end, stop, overlap, leadIn)
        assertEquals(end - overlap, next)
    }

    @Test
    fun neverFailsToAdvanceEvenWhenDecoderStopsImmediately() {
        // A decoder that emitted nothing (stop == offset) must not stall the loop.
        val offset = (10.0 * sampleRate).toInt()
        val end = (30.0 * sampleRate).toInt()
        val next = ChunkedTranscriber.nextOffset(offset, end, decodeStopGlobal = offset, overlap, leadIn)
        assertTrue("next $next must be strictly greater than offset $offset", next > offset)
    }

    @Test
    fun reEntryNeverGoesBackwardsEvenWithALongLeadIn() {
        val offset = (100.0 * sampleRate).toInt()
        val end = (120.0 * sampleRate).toInt()
        // Decoder stop far behind the offset: the fallback must still move forward.
        val next = ChunkedTranscriber.nextOffset(offset, end, decodeStopGlobal = 0, overlap, leadIn)
        assertTrue(next > offset)
    }

    @Test
    fun overlapStepIsBoundedByTheWindowEvenForATinyWindow() {
        // A window shorter than the overlap: stepping back by the overlap would not advance, so the fallback end
        // value must win and still make progress.
        val offset = (5.0 * sampleRate).toInt()
        val end = offset + 1000 // 1000 samples wide, far less than the 2.5 s overlap
        val next = ChunkedTranscriber.nextOffset(offset, end, decodeStopGlobal = end, overlap, leadIn)
        assertEquals("must fall back to the window end", end, next)
    }

    // --- the join rule ---

    private fun chunked(chunk: Int, vararg words: Pair<String, Float>) = words.map {
        SttChunkWord(chunk, it.first, it.second, it.second + 0.3f)
    }

    @Test
    fun aWordTheNextChunkRedecodedIsKeptOnce() {
        // The measured join artifact: chunk 0 ended with "a budget" and chunk 1 re-decoded the boundary word, so the
        // merged text repeated it ("a budget a budget of $4,000"). The rule keeps chunk 0's words only while they
        // start before chunk 1's first word, so the boundary word survives exactly once, from chunk 1.
        val all = chunked(0, "a" to 9.0f, "budget" to 9.2f) +
            chunked(1, "budget" to 9.2f, "of" to 9.5f, "$4,000." to 9.7f)
        val (words, perChunk) = ChunkedTranscriber.joinWords(all, 2)
        assertEquals(listOf("a", "budget", "of", "$4,000."), words.map { it.text })
        assertEquals(listOf(1, 3), perChunk.toList())
    }

    @Test
    fun windowRelativeTimestampsWouldDeleteAlmostEveryWord() {
        // The measured regression: decodeWindow handed back the first attempt's words relative to the window instead
        // of file time (only the retry candidates were shifted). The join rule then saw each chunk's "first word" at
        // about 0 s and deleted nearly everything — 103 words kept of 928 on conv_005_a. Every path out of
        // decodeWindow must shift, so this pins the arithmetic the shift is for.
        val unshifted = chunked(1, "of" to 0.4f, "$4,000." to 0.9f) // window-relative; should be 10.4 and 10.9
        val before = chunked(0, "a" to 9.0f, "budget" to 9.2f) + unshifted
        val (_, unshiftedKept) = ChunkedTranscriber.joinWords(before, 2)
        assertEquals("chunk 0 looks late next to a 0 s chunk 1, so its words are cut", 0, unshiftedKept[0])

        val shifted = ChunkedTranscriber.shiftWords(
            unshifted.map { SttWord(it.text, it.startSec, it.endSec) }, 10.0f,
        ).map { SttChunkWord(1, it.text, it.startSec, it.endSec) }
        val (words, kept) = ChunkedTranscriber.joinWords(chunked(0, "a" to 9.0f, "budget" to 9.2f) + shifted, 2)
        assertEquals(listOf("a", "budget", "of", "$4,000."), words.map { it.text })
        assertEquals(2, kept[0])
    }

    @Test
    fun equalWordFromTheNextChunkIsDroppedWhenTheCutDidNotRemoveIt() {
        // The cut alone cannot catch this: chunk 1's first word starts at 12 s, after the "the" it re-decoded at
        // 10.05 s, so the cut keeps both copies and the equality check has to drop the second one.
        val all = chunked(0, "the" to 10.0f) + chunked(1, "the" to 10.05f, "plan" to 12.0f)
        val (words, _) = ChunkedTranscriber.joinWords(all, 2)
        assertEquals(listOf("the", "plan"), words.map { it.text })
    }

    @Test
    fun anEmptyChunkKeepsThePreviousChunksWords() {
        // A window whose retries all failed contributes no words; it must not act as a cut at time zero and delete
        // the previous chunk's output.
        val all = chunked(0, "hello" to 1.0f, "there" to 1.4f) + chunked(2, "again" to 20.0f)
        val (words, perChunk) = ChunkedTranscriber.joinWords(all, 3)
        assertEquals(listOf("hello", "there", "again"), words.map { it.text })
        assertEquals(listOf(2, 0, 1), perChunk.toList())
    }

    @Test
    fun timestampsPassThroughUnchanged() {
        // The caller adds nothing to these; a padded retry already shifted them to file time.
        val all = chunked(0, "one" to 3.25f)
        val (words, _) = ChunkedTranscriber.joinWords(all, 1)
        assertEquals(3.25f, words.single().startSec, 0f)
        assertEquals(3.55f, words.single().endSec, 0f)
    }

    // --- the retry ladder's padded candidate ---

    @Test
    fun paddedRetryDropsTheAudioItOnlyPrependedAsContext() {
        // Retry (a) hears [from - 0.25, end), so the recognizer also emits the words before the window. Shifting
        // them into file time and keeping them would move this chunk's first word back before [from].
        val raw = listOf(
            SttWord("budget", 0.05f, 0.35f),
            SttWord("of", 0.4f, 0.6f),
            SttWord("$4,000.", 0.65f, 0.95f),
        )
        val kept = ChunkedTranscriber.clampWindowStart(raw, shiftSec = 9.0f, fromSec = 9.25f)
        assertEquals(listOf("of", "$4,000."), kept.map { it.text })
        assertEquals(9.4f, kept.first().startSec, 0.0001f)
    }

    @Test
    fun paddedRetryDoesNotStealThePreviousChunksWords() {
        // Without the clamp this is the regression: chunk 1's padded retry re-emits chunk 0's "hello there" just
        // before 10 s, so chunk 1's first word lands at 9.3 s, the join rule cuts chunk 0 at 9.3 s and deletes both
        // of its words. Clamped, chunk 1 starts at 10 s and chunk 0 keeps its output.
        val all = chunked(0, "hello" to 8.6f, "there" to 9.0f) +
            ChunkedTranscriber.clampWindowStart(
                listOf(SttWord("hello", 0.1f, 0.4f), SttWord("there", 0.5f, 0.8f), SttWord("again", 1.1f, 1.4f)),
                shiftSec = 9.2f,
                fromSec = 10.0f,
            ).map { SttChunkWord(1, it.text, it.startSec, it.endSec) }
        val (words, perChunk) = ChunkedTranscriber.joinWords(all, 2)
        assertEquals(listOf("hello", "there", "again"), words.map { it.text })
        assertEquals(listOf(2, 1), perChunk.toList())
    }

    @Test
    fun aWindowThatLostItsHeadIsRetried() {
        // Measured on conv_005_b: the window [35.8, 50.8) decoded to words only from 48.3 s on. The decode is not
        // empty, so the ladder must also fire on a head this far in, or the 12.5 s it lost stays lost.
        val late = listOf(SttWord("a", 48.3f, 48.5f))
        assertTrue(ChunkedTranscriber.headDropped(late, fromSec = 35.8f, endSec = 50.8f))
        // The same drop in the smaller window of the single-chunk path is still a drop.
        assertTrue(ChunkedTranscriber.headDropped(listOf(SttWord("a", 8f, 8.4f)), fromSec = 0f, endSec = 15f))
    }

    @Test
    fun anEmptyWindowIsRetried() {
        assertTrue(ChunkedTranscriber.headDropped(emptyList(), fromSec = 0f, endSec = 15f))
    }

    @Test
    fun aWindowThatReachesItsHeadIsNotRetried() {
        // A window starts in speech or in the overlap's silence, so its first word lands near the start.
        assertEquals(false, ChunkedTranscriber.headDropped(listOf(SttWord("hello", 0.4f, 0.8f)), 0f, 15f))
        assertEquals(false, ChunkedTranscriber.headDropped(listOf(SttWord("hello", 1.6f, 1.9f)), 0f, 15f))
        // A 30 s single-pass clip that opens with silence is normal, not a dropped head: 8 s is under half of it.
        assertEquals(false, ChunkedTranscriber.headDropped(listOf(SttWord("hello", 8f, 8.4f)), 0f, 30f))
    }

    @Test
    fun theWideRetryTrimNeverExceedsTheHeadTheFirstAttemptAlreadySkipped() {
        // The ladder runs only when the first attempt skipped at least HEAD_DROP_SECONDS of the window's head, so a
        // trim of at most that much can only remove audio that attempt had already thrown away. If a wide shift
        // ever outgrew the trigger's floor it would start dropping speech the first attempt would have kept.
        assertTrue(ChunkedTranscriber.RETRY_SHIFT_BIG_SECONDS <= ChunkedTranscriber.HEAD_DROP_SECONDS)
        assertTrue(ChunkedTranscriber.RETRY_SHIFT_SECONDS < ChunkedTranscriber.RETRY_SHIFT_BIG_SECONDS)
        assertTrue(ChunkedTranscriber.RETRY_TRIM_BIG_SECONDS < ChunkedTranscriber.RETRY_SHIFT_SECONDS)
    }

    @Test
    fun theSpanAWideRetryTrimmedIsKeptOnceFromThePreviousChunk() {
        // Chunk 1 is the window the ladder re-decoded from a start 2.5 s in, so its own words begin at 803.9 s. The
        // 2.5 s it trimmed (801.4..803.9) was inside the previous window's span, so chunk 0 already holds it; the
        // join rule must keep those words exactly once and not treat chunk 1's late start as a cut at 803.9 s.
        val all = chunked(0, "at" to 801.5f, "eight" to 801.9f, "hundred" to 803.5f) +
            chunked(1, "next" to 803.9f, "week" to 804.3f)
        val (words, perChunk) = ChunkedTranscriber.joinWords(all, 2)
        assertEquals(listOf("at", "eight", "hundred", "next", "week"), words.map { it.text })
        assertEquals(listOf(3, 2), perChunk.toList())
    }

    @Test
    fun anEmptyWindowIsReDecodedWithALongerWindowNotJustAShiftedStart() {
        // The on-device case (conv_005_a, baseline APK): the window [24.86, 39.86) decoded to zero words. On the Mac
        // the same audio is still empty for every start perturbation the ladder had, so the candidates must include
        // a range that ends *past* the window. Extending is safe because the recovered words start inside the
        // window (verified on conv_060_a), so the join rule keeps them.
        val from = (24.86 * sampleRate).toInt()
        val end = (39.86 * sampleRate).toInt()
        val candidates = ChunkedTranscriber.retryCandidates(from, end, sampleRate, firstAttemptEmpty = true)
        for (extra in ChunkedTranscriber.RETRY_EXTEND_SECONDS) {
            assertTrue(
                "empty window must be retried with an end extended by ${extra}s",
                candidates.contains(from to end + (sampleRate * extra).toInt()),
            )
        }
        // Extending the end must not move the start: the chunk's first word stays inside the window.
        candidates.filter { it.second > end }.forEach { ext ->
            assertEquals("an end extension must keep the window start", from, ext.first)
        }
        // No candidate may equal the first attempt, or the ladder would re-decode the same failure.
        assertTrue(candidates.none { it.first == from && it.second == end })
    }

    @Test
    fun aWindowThatOnlyLostItsHeadIsNotExtended() {
        // A partial decode already produced words, and the extension's whole purpose is the EOS-at-frame-0 case
        // where there are none. Keeping it to the empty windows bounds the ladder's cost on long notes.
        val from = (35.8 * sampleRate).toInt()
        val end = (50.8 * sampleRate).toInt()
        val candidates = ChunkedTranscriber.retryCandidates(from, end, sampleRate, firstAttemptEmpty = false)
        assertTrue("a non-empty window must not get an end extension", candidates.none { it.second > end })
        assertEquals(3, candidates.size)
    }

    @Test
    fun thePaddedCandidateStillNeverStartsAfterTheWindow() {
        // Retry (a) is the only candidate that reads before [from]; it must stay first so the clamp still applies.
        val from = (10.0 * sampleRate).toInt()
        val end = (25.0 * sampleRate).toInt()
        val first = ChunkedTranscriber.retryCandidates(from, end, sampleRate, firstAttemptEmpty = true).first()
        assertEquals(from - (sampleRate * ChunkedTranscriber.RETRY_PAD_SECONDS).toInt(), first.first)
        assertEquals(end, first.second)
    }
}
