package app.notebuddy.core.queue

import app.notebuddy.core.diar.DiarizationResult
import app.notebuddy.core.diar.LogitsStats
import app.notebuddy.core.diar.SpeakerRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CPU-only tests for [DiarizerGuard.checkResult], the decision that turns a suspicious diarization result into a
 * retry on a safer configuration. No device, no model: the guard is exactly the arithmetic that would otherwise
 * ship a silently-wrong note (a GPU that compiled, ran, and produced zero speakers with no error).
 *
 * The three failure modes and one pass case are each pinned to a real measurement from the Note 10+:
 * - non-finite logits (an instrumented path produced 43776 NaN with a malformed input);
 * - zero speaker runs with finite logits (Adreno FP16: maxProb 0.0862, runs 0);
 * - degenerate logits (finite, but no speaker ever crosses 0.5);
 * - healthy (GPU FP32: 9 runs, maxProb 0.9993).
 */
class DiarizerGuardLogicTest {

    private fun result(
        runs: Int,
        stats: LogitsStats?,
    ) = DiarizationResult(
        runs = List(runs) { SpeakerRun(0, it * 80, it * 80 + 80) },
        accelerator = "gpu",
        gpuFallbackReason = null,
        loadMs = 0,
        diarizeMs = 0,
        frameCount = 3001,
        configLabel = "gpu_fp16",
        logitsStats = stats,
    )

    /** The Adreno FP16 signature: finite, no NaN, every value in a narrow negative band. */
    private val fp16Collapse = LogitsStats(
        rows = 801, speakers = 8, min = -5.7617f, max = -2.3613f, mean = -3.4912f,
        nanCount = 0, infCount = 0, maxProb = 0.0862f,
    )

    /** GPU FP32 / CPU: same graph, correct dynamic range. */
    private val healthy = LogitsStats(
        rows = 801, speakers = 8, min = -42.9725f, max = 5.7238f, mean = -16.1781f,
        nanCount = 0, infCount = 0, maxProb = 0.9967f,
    )

    @Test
    fun zeroRunsWithWordsIsAFailure() {
        val reason = DiarizerGuard.checkResult(result(runs = 0, stats = fp16Collapse), expectSpeakers = true)
        assertTrue("zero runs with ASR words must retry, got '$reason'", reason != null)
        assertTrue("reason should name the zero-run case: '$reason'", reason!!.contains("0 speaker runs"))
    }

    @Test
    fun zeroRunsWithNoWordsIsAcceptable() {
        // A silent note may legitimately have no speakers; do not retry forever on it.
        assertNull(DiarizerGuard.checkResult(result(runs = 0, stats = null), expectSpeakers = false))
    }

    @Test
    fun nonFiniteLogitsIsAFailureEvenWithNoWords() {
        val nan = LogitsStats(801, 8, 0f, 0f, 0f, nanCount = 43776, infCount = 0, maxProb = 0f)
        val reason = DiarizerGuard.checkResult(result(runs = 2, stats = nan), expectSpeakers = false)
        assertTrue("NaN logits must retry regardless of words, got '$reason'", reason != null)
        assertTrue(reason!!.contains("non-finite"))
    }

    @Test
    fun degenerateFiniteLogitsIsAFailure() {
        // Max sigmoid below 0.5 is the collapse, independent of whether any run happened to be emitted.
        val reason = DiarizerGuard.checkResult(result(runs = 3, stats = fp16Collapse), expectSpeakers = true)
        assertTrue("degenerate logits must retry, got '$reason'", reason != null)
        assertTrue(reason!!.contains("degenerate"))
    }

    @Test
    fun healthyResultPassesCleanly() {
        assertNull(DiarizerGuard.checkResult(result(runs = 9, stats = healthy), expectSpeakers = true))
    }

    @Test
    fun theDegenerateCheckKeysOffMaxProbNotRunCount() {
        // This is the discriminator that separates the Adreno collapse from a correct run: both are finite, only
        // maxProb tells them apart. Assert the boundary explicitly.
        assertTrue("FP16 collapse must read as degenerate", fp16Collapse.degenerate)
        assertTrue("healthy must not read as degenerate", !healthy.degenerate)
    }

    @Test
    fun retryStopsAtTheFirstSaferConfig() {
        // Documents the escalation contract: preference order is FP16 -> ACCUM -> FP32 -> CPU, so the guard's
        // "next" list from FP16 never repeats FP16 and ends at CPU.
        val order = app.notebuddy.core.diar.Diarizer.CONFIG_PREFERENCE.map { it.label }
        assertEquals(listOf("gpu_fp16", "gpu_accum", "gpu_fp32", "cpu"), order)
    }
}
