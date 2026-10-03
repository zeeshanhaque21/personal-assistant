package app.notebuddy.core.notes

import app.notebuddy.domain.RecordingContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT REPRODUCTION for the reviewer's stale-fix anchor finding (item 6): freshness must be measured
 * against the recording START, not the fix itself and never a view-time clock. A fix with no start/sync time has
 * an UNKNOWN age (surfaced as uncertainty), not a falsely-fresh age.
 */
class RecordingAnchorPreferenceTest {

    private val now = 1_790_000_000_000L

    /** The real recording start wins over the sync time and the fix time. */
    @Test
    fun theRecordingStartIsThePreferredAnchor() {
        val ctx = RecordingContext(
            startedAtUtcMs = now - 10_000,
            contextSyncedAtUtcMs = now - 5_000,
            locationFixUtcMs = now - 1_000,
        )
        assertEquals(now - 10_000, ctx.recordingAnchorMs())
    }

    /** With no recording start, the sync time is the next-best anchor (legacy device payload). */
    @Test
    fun theSyncTimeIsTheAnchorWhenNoRecordingStartSurvived() {
        val ctx = RecordingContext(contextSyncedAtUtcMs = now - 5_000, locationFixUtcMs = now - 1_000)
        assertEquals(now - 5_000, ctx.recordingAnchorMs())
    }

    /** With neither start nor sync, the fix is the last resort, so a fix is never its own "fresh" anchor by default. */
    @Test
    fun theFixIsTheLastResortAnchor() {
        val ctx = RecordingContext(locationFixUtcMs = now - 1_000)
        assertEquals(now - 1_000, ctx.recordingAnchorMs())
    }

    /** A context-less note invents no anchor. */
    @Test
    fun aContextWithNoTimesHasNoAnchor() {
        assertNull(RecordingContext().recordingAnchorMs())
    }

    /** A fix already old at the recording start is STALE, even when viewed immediately. */
    @Test
    fun anOldFixAtRecordingStartIsStale() {
        val ctx = RecordingContext(
            startedAtUtcMs = now,
            contextSyncedAtUtcMs = now,
            latitude = 34.0,
            longitude = -118.0,
            locationFixUtcMs = now - (RecordingContext.STALE_FIX_MS + 1),
            approximate = true,
        )
        assertTrue("a fix older than the stale window at recording start must read stale", ctx.isStale())
        assertFalse(ctx.fixAgeUnknown)
    }

    /** A fresh fix at recording start is NOT stale. */
    @Test
    fun aFreshFixAtRecordingStartIsNotStale() {
        val ctx = RecordingContext(
            startedAtUtcMs = now,
            contextSyncedAtUtcMs = now,
            latitude = 34.0,
            longitude = -118.0,
            locationFixUtcMs = now - 1_000,
            approximate = true,
        )
        assertFalse(ctx.isStale())
    }

    /**
     * A fix with no start and no sync time cannot be judged: its age is UNKNOWN, so [isStale] must not claim it
     * is stale, and [fixAgeUnknown] must flag it so the caller shows uncertainty instead of a false "current".
     */
    @Test
    fun aFixWithNoStartOrSyncHasAnUnknownAge() {
        val ctx = RecordingContext(
            latitude = 34.0,
            longitude = -118.0,
            locationFixUtcMs = now - (RecordingContext.STALE_FIX_MS * 100),
            approximate = true,
        )
        assertFalse("an unjudgeable age is not stale", ctx.isStale())
        assertTrue("but it must be flagged as unknown, not shown as current", ctx.fixAgeUnknown)
    }

    /** A context with no fix is never stale and never has an unknown age. */
    @Test
    fun aLocationlessContextIsNeverStaleOrUnknown() {
        val ctx = RecordingContext(startedAtUtcMs = now, contextSyncedAtUtcMs = now)
        assertFalse(ctx.isStale())
        assertFalse(ctx.fixAgeUnknown)
    }
}
