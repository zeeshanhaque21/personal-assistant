package app.amarnote.core.stt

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
}
