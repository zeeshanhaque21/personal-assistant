package app.notebuddy.core

import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Backfill-sweep regressions: bounded, cancels cleanly, retries on transient failure, and crucially does NOT
 * stop on a definitive empty answer. A coordinate with permanently no address must not starve the notes behind
 * it, which is the reviewer's round-two falsifier E.
 */
class AddressBackfillSweepTest {

    @Test fun definitiveEmptyNotesCannotStarveTheNextBoundedSweep() = runBlocking {
        val root = Files.createTempDirectory("backfill-cursor").toFile()
        val r = repo(NoteStore(root))
        r.load()
        repeat(26) { i -> r.upsert(note("n%02d".format(i), ctx(i.toDouble(), 1.0))) }
        val first = sweepPendingAddresses(r, 25) { GeocodeOutcome.Empty }
        var attempts = 0
        sweepPendingAddresses(r, 25, afterUid = first) { frozen ->
            attempts++
            if (frozen.latitude == 25.0) filled(frozen, "resolved") else GeocodeOutcome.Empty
        }
        assertEquals(25, attempts)
        assertEquals("resolved", r.find("n25")!!.recordingContext!!.nearbyAddress)
    }

    private fun ctx(lat: Double, lon: Double) = RecordingContext(
        contextSyncedAtUtcMs = 1_790_000_000_000L,
        latitude = lat,
        longitude = lon,
        locationFixUtcMs = 1_790_000_000_000L,
        approximate = true,
    )

    private fun note(uid: String, ctx: RecordingContext?) = Note(
        uid = uid,
        origin = NoteOrigin.Phone,
        createdAt = Instant.ofEpochMilli(1_700_000_000_000L + uid.hashCode()),
        durationMs = 4000,
        title = "T",
        tags = emptyList(),
        status = NoteStatus.READY,
        audioPath = null,
        transcript = null,
        error = null,
        recordingContext = ctx,
    )

    private fun repo(store: NoteStore) = NotesRepositoryImpl(
        store = store,
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
    )

    private fun filled(c: RecordingContext, addr: String) =
        GeocodeOutcome.Filled(c.copy(nearbyAddress = addr, geocodingProvider = "fake", geocodedAtUtcMs = 1L))

    /**
     * A note whose fix has DEFINITIVELY no address must be skipped, not end the sweep: the notes behind it are
     * still filled. This is the starvation regression (falsifier E).
     */
    @Test
    fun aPermanentlyEmptyResultDoesNotStarveTheSweep() = runBlocking {
        val root = Files.createTempDirectory("backfill-starve").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("a", ctx(1.0, 1.0)))
        r.upsert(note("b", ctx(2.0, 2.0)))
        r.upsert(note("c", ctx(3.0, 3.0)))

        var lookups = 0
        sweepPendingAddresses(r, maxPerSweep = 25) { frozen ->
            lookups++
            // "a" has no address there at all; it must be skipped and the sweep must continue.
            if (frozen.latitude == 1.0) GeocodeOutcome.Empty else filled(frozen, "addr-${frozen.latitude}")
        }
        assertEquals("all three candidates are attempted despite the empty one", 3, lookups)
        assertNull("the empty note stays address-less", r.find("a")!!.recordingContext!!.nearbyAddress)
        assertEquals("addr-2.0", r.find("b")!!.recordingContext!!.nearbyAddress)
        assertEquals("addr-3.0", r.find("c")!!.recordingContext!!.nearbyAddress)
    }

    /** A transient (unavailable) lookup DOES stop the sweep, so an offline launch does not retry every note. */
    @Test
    fun anUnavailableLookupStopsTheSweep() = runBlocking {
        val root = Files.createTempDirectory("backfill-offline").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("a", ctx(1.0, 1.0)))
        r.upsert(note("b", ctx(2.0, 2.0)))
        r.upsert(note("c", ctx(3.0, 3.0)))

        var lookups = 0
        sweepPendingAddresses(r, maxPerSweep = 25) { _ ->
            lookups++
            GeocodeOutcome.Unavailable
        }
        assertEquals("an offline sweep stops after the first unavailable lookup", 1, lookups)
    }

    /** Offline then recover: the first sweep stops, a later sweep with the network back fills them in. */
    @Test
    fun anOfflineSweepRecoversWhenTheNetworkReturns() = runBlocking {
        val root = Files.createTempDirectory("backfill-recover").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("a", ctx(1.0, 1.0)))
        r.upsert(note("b", ctx(2.0, 2.0)))

        sweepPendingAddresses(r, maxPerSweep = 25) { GeocodeOutcome.Unavailable }
        assertNull(r.find("a")!!.recordingContext!!.nearbyAddress)
        assertNull(r.find("b")!!.recordingContext!!.nearbyAddress)

        sweepPendingAddresses(r, maxPerSweep = 25) { frozen -> filled(frozen, "addr-${frozen.latitude}") }
        assertEquals("addr-1.0", r.find("a")!!.recordingContext!!.nearbyAddress)
        assertEquals("addr-2.0", r.find("b")!!.recordingContext!!.nearbyAddress)
    }

    /** The sweep is capped: at most [maxPerSweep] lookups per sweep, so a huge library cannot spin at once. */
    @Test
    fun theSweepIsCappedPerRun() = runBlocking {
        val root = Files.createTempDirectory("backfill-cap").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        repeat(10) { i -> r.upsert(note("n$i", ctx(i.toDouble(), i.toDouble()))) }
        var lookups = 0
        sweepPendingAddresses(r, maxPerSweep = 3) { frozen ->
            lookups++
            filled(frozen, "a")
        }
        assertEquals("exactly the cap is attempted per sweep", 3, lookups)
    }

    /**
     * Cancellation ends the sweep and is never mistaken for a transient failure: a cancelled scope must stop,
     * not continue to the next note. This is the reviewer's cancellation regression (falsifier E2).
     */
    @Test
    fun cancellationStopsTheSweep() = runBlocking {
        val root = Files.createTempDirectory("backfill-cancel").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        for (i in 1..3) r.upsert(note("n$i", ctx(i.toDouble(), i.toDouble())))
        var lookups = 0
        val started = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            sweepPendingAddresses(r, maxPerSweep = 25) { _ ->
                lookups++
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals("a cancelled sweep does not advance to the next note", 1, lookups)
        assertTrue(job.isCompleted)
    }

    /** A note deleted mid-sweep must not be resurrected or have an address written. */
    @Test
    fun aDeletedNoteIsNeverResurrectedByABackfill() = runBlocking {
        val root = Files.createTempDirectory("backfill-del").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("keep", ctx(1.0, 1.0)))
        r.upsert(note("gone", ctx(2.0, 2.0)))
        r.delete("gone", alsoOnDevice = false).getOrThrow()

        sweepPendingAddresses(r, maxPerSweep = 25) { frozen -> filled(frozen, "addr") }

        assertNull("a deleted note is not resurrected", r.find("gone"))
        assertEquals("addr", r.find("keep")!!.recordingContext!!.nearbyAddress)
    }

    /** A note with a fix that already has an address, or with no location, is never a candidate. */
    @Test
    fun alreadyAddressedOrLocationlessNotesAreSkipped() = runBlocking {
        val root = Files.createTempDirectory("backfill-skip").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("done", ctx(1.0, 1.0).copy(nearbyAddress = "already", geocodingProvider = "x", geocodedAtUtcMs = 1L)))
        r.upsert(note("nofix", ctx(2.0, 2.0).copy(latitude = null, longitude = null, locationFixUtcMs = null)))
        var lookups = 0
        sweepPendingAddresses(r, maxPerSweep = 25) { frozen -> lookups++; filled(frozen, "a") }
        assertEquals("nothing to backfill", 0, lookups)
    }
}
