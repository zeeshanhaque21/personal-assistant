package app.notebuddy.core

import app.notebuddy.core.diar.LogitsStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CPU-only logic tests for the diarization failure guard.
 *
 * These deliberately do NOT touch the GPU or any model: the instrumentation process cannot load OpenCL, so a
 * GPU comparison there is meaningless (measured: gpu_fp32 reported maxProb 0.0393 and cpu reported all-NaN
 * inside the test process, versus 0.9993 for both in the app process). GPU behaviour is compared through the
 * debug PipelineProbeService with `--ez selfcheck true`, in the app process.
 *
 * What belongs here is the pure arithmetic that decides whether a diarization result is trustworthy:
 * [LogitsStats] finiteness, degeneracy, and the probability floor the calibration uses.
 */
class DiarizationGuardLogicTest {

    private val speakers = 8

    private fun probs(vararg maxProbs: Float): FloatArray {
        // One row per requested max-prob, padded to `speakers` columns; logits chosen so sigmoid hits the target.
        val out = FloatArray(maxProbs.size * speakers)
        for ((r, p) in maxProbs.withIndex()) {
            // logit 0 -> 0.5; large positive -> near 1; large negative -> near 0.
            out[r * speakers] = if (p >= 0.5f) 8f else -8f
        }
        return out
    }

    @Test
    fun nanLogitsAreNotFiniteAndAreDegenerate() {
        val logits = FloatArray(16) { Float.NaN }
        val stats = LogitsStats.of(logits, speakers)
        assertFalse("NaN logits must not be finite", stats.finite)
        assertTrue("NaN logits are degenerate", stats.degenerate)
        assertEquals("all 16 entries counted as NaN", 16, stats.nanCount)
    }

    @Test
    fun infiniteLogitsAreNotFinite() {
        val logits = FloatArray(speakers) { if (it == 0) Float.POSITIVE_INFINITY else 0f }
        val stats = LogitsStats.of(logits, speakers)
        assertFalse("Inf logits must not be finite", stats.finite)
        assertEquals(1, stats.infCount)
    }

    @Test
    fun cleanLogitsWithConfidentSpeakerAreFiniteAndNotDegenerate() {
        val stats = LogitsStats.of(probs(0.9f, 0.1f, 0.1f), speakers)
        assertTrue("clean logits are finite", stats.finite)
        assertFalse("a speaker above 0.5 is not degenerate", stats.degenerate)
        assertTrue("maxProb reflects the confident row: ${stats.maxProb}", stats.maxProb > 0.9f)
    }

    @Test
    fun saturatedLowLogitsAreDegenerateDespiteBeingFinite() {
        // The exact Adreno FP16 signature: finite, no NaN, every logit in a narrow negative band so no speaker
        // ever crosses 0.5 (observed maxProb 0.086 in the app process on the Note 10+).
        val logits = FloatArray(3001 * speakers) { -3.49f }
        val stats = LogitsStats.of(logits, speakers)
        assertTrue("the FP16 collapse is finite (it does not overflow)", stats.finite)
        assertTrue("but it is degenerate: no speaker reaches 0.5, got ${stats.maxProb}", stats.degenerate)
        assertTrue("maxProb is far below the 0.5 threshold", stats.maxProb < 0.5f)
    }

    @Test
    fun spreadSeparatesCollapseFromHealthyOutput() {
        // FP16 collapse: min -5.76, max -2.36 (from the on-device app-process measurement).
        val collapsed = FloatArray(speakers) { -3.49f }.also { it[0] = -5.76f; it[1] = -2.36f }
        // FP32 / CPU: min -57.92, max 7.20.
        val healthy = FloatArray(speakers) { -15.63f }.also { it[0] = -57.92f; it[1] = 7.20f }
        val sCollapsed = LogitsStats.of(collapsed, speakers)
        val sHealthy = LogitsStats.of(healthy, speakers)
        assertTrue("healthy spread is larger", (sHealthy.max - sHealthy.min) > (sCollapsed.max - sCollapsed.min))
        assertTrue("healthy output crosses 0.5, got ${sHealthy.maxProb}", sHealthy.maxProb > 0.5f)
        assertTrue("collapsed output never crosses 0.5, got ${sCollapsed.maxProb}", sCollapsed.maxProb < 0.5f)
    }

    @Test
    fun emptyLogitsProduceEmptyStats() {
        val stats = LogitsStats.of(FloatArray(0), speakers)
        assertEquals(0, stats.rows)
        assertFalse("no rows cannot be trusted as finite output", stats.finite)
    }
}
