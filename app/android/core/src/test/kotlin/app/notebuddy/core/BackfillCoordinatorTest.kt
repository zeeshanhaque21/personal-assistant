package app.notebuddy.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lost-wakeup regression for the backfill single-flight driver (reviewer round-two item 4): a trigger that
 * arrives WHILE a sweep is in flight must not be dropped. The previous "if running, return" lost the wakeup, so
 * a connectivity event landing mid-sweep never produced a second sweep.
 *
 * This exercises the ACTUAL production [BackfillCoordinator], not a fake helper.
 */
class BackfillCoordinatorTest {

    /** A trigger during an in-flight sweep drains exactly one more sweep when the first finishes. */
    @Test
    fun aTriggerDuringASweepRunsOneMoreAfterItFinishes() {
        val runs = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val coordinator = BackfillCoordinator(CoroutineScope(Dispatchers.IO), maxPerSweep = 25) {
            when (runs.incrementAndGet()) {
                1 -> {
                    firstStarted.countDown()
                    // Hold the first sweep open so the second trigger lands while it is in flight.
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                2 -> secondDone.countDown()
            }
        }

        coordinator.trigger()
        assertTrue("the first sweep must start", firstStarted.await(5, TimeUnit.SECONDS))
        // Second trigger while the first is in flight: must be remembered, not dropped.
        coordinator.trigger()
        releaseFirst.countDown()
        assertTrue("the remembered trigger must drain one more sweep", secondDone.await(5, TimeUnit.SECONDS))
        assertEquals("exactly two sweeps: the first plus the remembered one", 2, runs.get())
    }

    /** Many triggers during one sweep still collapse to a single extra sweep (pending runs are bounded to one). */
    @Test
    fun manyTriggersDuringASweepCollapseToOneExtra() {
        val runs = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val settle = CountDownLatch(1)
        val coordinator = BackfillCoordinator(CoroutineScope(Dispatchers.IO), maxPerSweep = 25) {
            when (runs.incrementAndGet()) {
                1 -> { firstStarted.countDown(); releaseFirst.await(5, TimeUnit.SECONDS) }
                else -> settle.countDown()
            }
        }

        coordinator.trigger()
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        repeat(5) { coordinator.trigger() }
        releaseFirst.countDown()
        assertTrue(settle.await(5, TimeUnit.SECONDS))
        // Allow the coordinator to settle, then confirm it is not still running.
        runBlocking { kotlinx.coroutines.delay(100) }
        assertEquals("all the mid-sweep triggers collapse to exactly one extra sweep", 2, runs.get())
    }

    /** A trigger with no sweep running starts exactly one. */
    @Test
    fun asingleTriggerStartsExactlyOneSweep() {
        val runs = AtomicInteger(0)
        val done = CountDownLatch(1)
        val coordinator = BackfillCoordinator(CoroutineScope(Dispatchers.IO), maxPerSweep = 25) {
            runs.incrementAndGet()
            done.countDown()
        }
        coordinator.trigger()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        runBlocking { kotlinx.coroutines.delay(100) }
        assertEquals(1, runs.get())
    }
}
