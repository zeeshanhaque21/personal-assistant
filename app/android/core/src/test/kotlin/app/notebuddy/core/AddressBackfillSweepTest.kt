package app.notebuddy.core

import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT REPRODUCTION for the reviewer's backfill finding (item 5): the offline-completion sweep must be
 * bounded, must stop on the first offline failure instead of issuing one doomed lookup per note, must retry
 * successfully once the network returns, and must never overwrite a deleted note or a newer edit.
 *
 * The sweep is exercised directly through the extracted [sweepPendingAddresses] seam with a deterministic fake
 * geocoder, so no Android Context or network is needed.
 */
class AddressBackfillSweepTest {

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

    private fun enriched(c: RecordingContext, addr: String) =
        c.copy(nearbyAddress = addr, geocodingProvider = "fake", geocodedAtUtcMs = 1L)

    /**
     * Offline then recover: the FIRST lookup fails (no network), so the sweep stops without hammering every
     * remaining note. A second sweep, now that the network is back, fills them in.
     */
    @Test
    fun anOfflineSweepStopsThenRecoversWhenTheNetworkReturns() = runBlocking {
        val root = Files.createTempDirectory("backfill").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("a", ctx(1.0, 1.0)))
        r.upsert(note("b", ctx(2.0, 2.0)))
        r.upsert(note("c", ctx(3.0, 3.0)))

        var online = false
        var lookups = 0
        // First sweep while offline: one lookup, then stop.
        sweepPendingAddresses(r, maxPerSweep = 25) { frozen ->
            lookups++
            if (!online) null else enriched(frozen, "addr-${frozen.latitude}")
        }
        assertEquals("an offline sweep must stop after the first failed lookup, not one per note", 1, lookups)
        assertNull(r.find("a")!!.recordingContext!!.nearbyAddress)

        // Network returns: a second sweep fills every pending note.
        online = true
        sweepPendingAddresses(r, maxPerSweep = 25) { frozen -> enriched(frozen, "addr-${frozen.latitude}") }
        assertEquals("addr-1.0", r.find("a")!!.recordingContext!!.nearbyAddress)
        assertNotNull(r.find("b")!!.recordingContext!!.nearbyAddress)
        assertNotNull(r.find("c")!!.recordingContext!!.nearbyAddress)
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
            enriched(frozen, "a")
        }
        assertEquals("exactly the cap is attempted per sweep", 3, lookups)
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

        sweepPendingAddresses(r, maxPerSweep = 25) { frozen -> enriched(frozen, "addr") }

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
        sweepPendingAddresses(r, maxPerSweep = 25) { frozen -> lookups++; enriched(frozen, "a") }
        assertEquals("nothing to backfill", 0, lookups)
    }
}
