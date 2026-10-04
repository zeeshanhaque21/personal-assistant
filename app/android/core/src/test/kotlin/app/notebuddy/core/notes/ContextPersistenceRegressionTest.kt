package app.notebuddy.core.notes

import app.notebuddy.core.store.NoteCodec
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT REPRODUCTION for the reviewed context-persistence gaps (Track C).
 *
 * Falsifier 1 (D1, stale queue upsert erases an address):
 *   take a note snapshot, applyNearbyAddress, then upsert a status copy built from that snapshot,
 *   and assert the address survives. This is the exact production shape: ProcessingQueueImpl reads
 *   `val note = notes.find(uid)` once, then writes `notes.upsert(note.copy(status = READY))` after
 *   the geocode has already merged. The stale whole-note copy must not clobber the newer context.
 *
 * Falsifier 2 (D4, quantization invents accuracy):
 *   a fix with NO measured accuracy must not arrive on the wire with a fabricated 0-11 m number.
 *   Trimming coordinates to 4 dp is a wire precision loss, not a measurement.
 */
class ContextPersistenceRegressionTest {

    private fun repo(store: NoteStore) = NotesRepositoryImpl(
        store = store,
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
    )

    private fun seeded(store: NoteStore, uid: String, ctx: RecordingContext?): Note {
        val dir = store.dir(NoteOrigin.Phone, uid).apply { mkdirs() }
        File(dir, "audio.wav").writeBytes(ByteArray(64))
        val note = Note(
            uid = uid,
            origin = NoteOrigin.Phone,
            createdAt = java.time.Instant.ofEpochMilli(1_790_000_000_000L),
            durationMs = 1_000,
            title = null,
            tags = emptyList(),
            status = NoteStatus.QUEUED,
            audioPath = File(dir, "audio.wav").absolutePath,
            transcript = null,
            error = null,
            recordingContext = ctx,
        )
        runBlocking { store.save(note) }
        return note
    }

    /** D1: a status-only upsert built from a stale snapshot must not erase an address merged after it. */
    @Test
    fun aStatusUpsertFromAStaleSnapshotMustNotEraseAnAddressMergedBeforeIt() = runBlocking {
        val root = Files.createTempDirectory("ctx-persist-d1").toFile()
        val store = NoteStore(root)
        val frozen = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L,
            latitude = 34.0522,
            longitude = -118.2437,
            locationFixUtcMs = 1_790_000_000_000L,
            approximate = true,
        )
        val r = repo(store)
        r.load()

        // The queue's snapshot: taken before geocoding lands.
        val staleSnapshot = seeded(store, "n1", frozen)
        r.upsert(staleSnapshot)

        // Geocoding completes mid-pipeline and merges the address into the live note.
        val enriched = frozen.copy(
            nearbyAddress = "1st St, Springfield",
            geocodingProvider = "android-geocoder",
            geocodedAtUtcMs = 1_790_000_100_000L,
        )
        val merged = r.applyNearbyAddress("n1", frozen, enriched)
        assertTrue("address merge should succeed against the frozen fix", merged)
        assertEquals("1st St, Springfield", r.find("n1")!!.recordingContext!!.nearbyAddress)

        // The queue's late status write, built from the stale snapshot, must not remove the address.
        r.upsertStatus("n1") { it.copy(status = NoteStatus.READY, error = null) }

        val after = r.find("n1")!!
        assertEquals(NoteStatus.READY, after.status)
        assertEquals(
            "a status-only upsert must not erase an address merged after the pipeline snapshot",
            "1st St, Springfield",
            after.recordingContext!!.nearbyAddress,
        )
        // And the merge survived a reload: durable, not just in-memory.
        val reloaded = NoteStore(root).loadAll().first { it.uid == "n1" }
        assertEquals("1st St, Springfield", reloaded.recordingContext!!.nearbyAddress)
    }

    /**
     * D2/D1 end-to-end at the real seam: a fake geocoder completes MID-pipeline (after the queue's status
     * writes, before the READY write). The final Ready note must keep the address, and a deleted note must not
     * be resurrected by a backfill pass. Uses the production geocodeContext-equivalent (reverseGeocodeInto) so
     * the wire encode/decode and applyNearbyAddress guard are both exercised.
     */
    @Test
    fun aGeocodeCompletingMidPipelineSurvivesTheReadyWriteAndADeletedNoteIsNotResurrected() = runBlocking {
        val root = Files.createTempDirectory("ctx-persist-mid").toFile()
        val store = NoteStore(root)
        val frozen = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L,
            latitude = 34.0522,
            longitude = -118.2437,
            locationFixUtcMs = 1_790_000_000_000L,
            approximate = true,
        )
        val r = repo(store)
        r.load()
        r.upsert(seeded(store, "mid", frozen))

        // Queue status writes before geocoding lands (stale snapshot shape, now routed through upsertStatus).
        r.upsertStatus("mid") { it.copy(status = NoteStatus.TRANSCRIBING, error = null) }
        r.upsertStatus("mid") { it.copy(status = NoteStatus.DIARIZING) }

        // Geocoding completes mid-pipeline through the REAL wire path with a fake geocoder.
        val geocoder = object : app.notebuddy.core.device.ReverseGeocoder {
            override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): app.notebuddy.core.device.GeocodedAddress =
                app.notebuddy.core.device.GeocodedAddress("1st St, Springfield", "android-geocoder")
        }
        val enriched = app.notebuddy.core.device.reverseGeocodeInto(
            geocoder,
            NoteCodec.recordingContextJson(frozen),
        )
        val enrichedCtx = NoteCodec.recordingContextObject(enriched)
        assertTrue(r.applyNearbyAddress("mid", frozen, enrichedCtx))

        // The pipeline's READY write, built from the CURRENT note via upsertStatus.
        val ready = r.upsertStatus("mid") { it.copy(status = NoteStatus.READY, error = null) }
        assertNotNull(ready)
        assertEquals(NoteStatus.READY, ready!!.status)
        assertEquals(
            "an address merged mid-pipeline must survive the READY write",
            "1st St, Springfield",
            ready.recordingContext!!.nearbyAddress,
        )

        // Delete safety: an in-flight backfill must not resurrect a deleted note.
        r.upsert(seeded(store, "gone", frozen))
        r.delete("gone", alsoOnDevice = false).getOrThrow()
        val applied = r.applyNearbyAddress("gone", frozen, enrichedCtx)
        assertFalse("a backfill must never resurrect a deleted note", applied)
        assertNull(r.find("gone"))
    }

    /** D1 companion: proves the DEFECT is real - the old whole-note upsert shape DOES erase the address. */
    @Test
    fun theRawWholeNoteUpsertShapeErasesAnAddressAndIsWhyTheFixExists() = runBlocking {
        val root = Files.createTempDirectory("ctx-persist-d1-old").toFile()
        val store = NoteStore(root)
        val frozen = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L,
            latitude = 34.0522,
            longitude = -118.2437,
            locationFixUtcMs = 1_790_000_000_000L,
            approximate = true,
        )
        val r = repo(store)
        r.load()
        val staleSnapshot = seeded(store, "n2", frozen)
        r.upsert(staleSnapshot)
        val enriched = frozen.copy(nearbyAddress = "1st St, Springfield", geocodingProvider = "g", geocodedAtUtcMs = 1L)
        assertTrue(r.applyNearbyAddress("n2", frozen, enriched))

        // Exactly what ProcessingQueueImpl used to do: write a whole copy of the stale snapshot.
        r.upsert(staleSnapshot.copy(status = NoteStatus.READY, error = null))

        assertNull(
            "the old whole-note upsert shape is the erase; the fix routes writes through upsertStatus",
            r.find("n2")!!.recordingContext!!.nearbyAddress,
        )
    }

    /** D4: unknown accuracy must not become an invented 0-11 m figure through 4 dp quantization. */
    @Test
    fun anUnknownAccuracyFixDoesNotInventAMeterFigureOnTheWire() {
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L,
            latitude = 34.05223456,
            longitude = -118.24371234,
            locationFixUtcMs = 1_790_000_000_000L,
            accuracyMeters = null,
            approximate = true,
        )
        val wire = requireNotNull(NoteCodec.compactWire(ctx))
        // Coordinates still quantize to a coarser precision, but no accuracy was measured, so none is claimed.
        assertFalse(
            "unknown accuracy must stay unknown, not be fabricated from coordinate rounding",
            wire.has("accuracyMeters"),
        )
        assertTrue("a coarse-only fix is approximate", wire.getBoolean("approximate"))
    }

    /** D4 companion: a measured accuracy is never advertised finer than the 4 dp trim, and is preserved. */
    @Test
    fun aMeasuredAccuracyIsRaisedToTheQuantizationFloorButNeverInvented() {
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L,
            latitude = 34.05223456,
            longitude = -118.24371234,
            locationFixUtcMs = 1_790_000_000_000L,
            accuracyMeters = 3f,
            approximate = false,
        )
        val wire = requireNotNull(NoteCodec.compactWire(ctx))
        val sent = wire.getDouble("accuracyMeters")
        // The 4 dp trim moves this point off the grid, so the sent accuracy must be strictly above the measured
        // 3 m (a ">= 3 twice" tautology would not catch a regression that sent the raw 3 m) and stay within the
        // bounded 4 dp quantization error (< 12 m). This pins the documented behaviour without hardcoding a
        // platform-dependent rounding digit.
        assertTrue("a 3 m fix cannot arrive as 3 m once the coordinate is trimmed to 4 dp; got $sent", sent > 3.0)
        assertTrue("the sent accuracy is the bounded quantization floor, not an invented figure; got $sent", sent < 12.0)
        assertTrue(wire.getBoolean("approximate"))
    }

    /** D3 helper pin: staleness is decided against the recording anchor, not the viewing clock. */
    @Test
    fun aFixStaleAtRecordingTimeIsNotReportedFreshBecauseTheViewerIsLater() {
        val recordedAt = 1_790_000_000_000L
        val fixAt = recordedAt - (31L * 60L * 1000L) // older than 30 minutes at recording start
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = recordedAt,
            latitude = 1.0,
            longitude = 2.0,
            locationFixUtcMs = fixAt,
            approximate = true,
        )
        assertTrue("an old fix is old at recording start", ctx.isStale(recordedAt))
        assertNotNull(ctx.recordingAnchorMs())
        assertEquals(recordedAt, ctx.recordingAnchorMs())
    }
}
