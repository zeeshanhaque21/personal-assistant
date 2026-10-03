package app.notebuddy.core.record

import app.notebuddy.core.device.RecordingContextSource
import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.core.store.NoteCodec
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The orchestration seam the previous gauntlet rounds got wrong: capture start must never await a location fix,
 * and a background geocode must never clobber a concurrent edit or resurrect a deleted note. These run on the JVM
 * through the real Kotlin seams ([snapshotStartContext] and [NotesRepositoryImpl.applyNearbyAddress]); a barrier,
 * not a sleep, makes the timing deterministic.
 */
class RecordingContextOrchestrationTest {

    /**
     * A source whose fresh fix is GATED: [requestFreshFix] blocks until [releaseFix] is called, so a test can prove
     * the snapshot path never touches it. [build] always returns a cached fix instantly.
     */
    private class GatedSource(private val cached: JSONObject) : RecordingContextSource {
        val buildCalls = java.util.concurrent.atomic.AtomicInteger()
        val fixCalls = java.util.concurrent.atomic.AtomicInteger()
        val fixStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun build(nowUtcMs: Long): JSONObject {
            buildCalls.incrementAndGet()
            return JSONObject(cached.toString())
        }

        override suspend fun requestFreshFix(timeoutMs: Long): Boolean {
            fixCalls.incrementAndGet()
            fixStarted.complete(Unit)
            release.await() // blocks until the test releases it; a real fix timeout would gate the same way
            return false
        }

        override suspend fun withNearbyAddress(ctx: JSONObject): JSONObject = ctx
    }

    private fun cachedContextJson(): JSONObject = JSONObject(
        """
        {"contextSyncedAtUtcMs":1790400100000,"timezoneOffsetMinutes":-420,
         "latitude":34.0522,"longitude":-118.2437,"locationFixUtcMs":1790399700000,
         "approximate":true,"accuracyMeters":12.0}
        """.trimIndent(),
    )

    /** BLOCKER-1: the start snapshot returns while a fresh-fix request is still blocked. */
    @Test
    fun startSnapshotDoesNotAwaitAStalledFreshFix() = runBlocking {
        val source = GatedSource(cachedContextJson())
        // A concurrent "fresh fix" that will hang: exactly what a cold-GPS request looks like.
        val slowFix = async { runCatching { source.requestFreshFix() } }
        source.fixStarted.await()

        // The snapshot must complete while the fix is still blocked. If it awaited the fix, this times out.
        val snapshot = withTimeout(1_000L) { snapshotStartContext(source) }

        val ctx = requireNotNull(snapshot)
        assertEquals(34.0522, ctx.latitude!!, 1e-9)
        assertEquals(1, source.buildCalls.get())
        // The snapshot itself never asked for a fresh fix; only the explicit independent call did.
        assertEquals(1, source.fixCalls.get())

        source.release.complete(Unit)
        slowFix.await()
        Unit
    }

    /** Same cached input: a fix that is fast and one that is stalled yield the SAME frozen snapshot. */
    @Test
    fun fastAndStalledFixProduceTheSameStartSnapshot() = runBlocking {
        val fast = GatedSource(cachedContextJson()).apply { release.complete(Unit) }
        val stalled = GatedSource(cachedContextJson())

        val fastSnapshot = withTimeout(1_000L) { snapshotStartContext(fast) }
        val stalledSnapshot = withTimeout(1_000L) { snapshotStartContext(stalled) }

        assertEquals(fastSnapshot, stalledSnapshot)
    }

    // ── HIGH-3: the background geocode merge ────────────────────────────────────────────────────────────────

    @get:Rule
    val tmp = TemporaryFolder()

    private fun repo(notesDir: File) = NotesRepositoryImpl(
        store = NoteStore(notesDir),
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
    )

    private fun note(uid: String, ctx: RecordingContext?, title: String? = null) = Note(
        uid = uid,
        origin = NoteOrigin.Phone,
        createdAt = Instant.ofEpochMilli(1_700_000_000_000),
        durationMs = 0L,
        title = title,
        tags = emptyList(),
        status = NoteStatus.QUEUED,
        audioPath = null,
        transcript = null,
        error = null,
        recordingContext = ctx,
    )

    private fun frozen() = RecordingContext(
        latitude = 34.0522, longitude = -118.2437, locationFixUtcMs = 1_790_399_700_000, approximate = true,
    )

    private fun enriched(address: String) = frozen().copy(
        nearbyAddress = address, geocodingProvider = "android-geocoder", geocodedAtUtcMs = 1_790_400_500_000,
    )

    /** A title edit that lands DURING the geocode survives the merge; only the address is written. */
    @Test
    fun aConcurrentTitleEditSurvivesTheDelayedGeocodeMerge() = runBlocking {
        val dir = tmp.newFolder("notes")
        val r = repo(dir)
        r.upsert(note("rec-1", frozen(), title = null))

        val expected = frozen()
        // The geocode is slow; in that window the user renames the note.
        r.setTitle("rec-1", "Standup notes")

        val merged = r.applyNearbyAddress("rec-1", expected, enriched("1st St, Springfield"))
        assertTrue(merged)

        val current = requireNotNull(r.find("rec-1"))
        assertEquals("Standup notes", current.title)
        assertEquals("1st St, Springfield", current.recordingContext?.nearbyAddress)
        assertEquals(34.0522, current.recordingContext?.latitude!!, 1e-9)
    }

    /** A note deleted DURING the geocode is not resurrected on disk or in the index. */
    @Test
    fun aNoteDeletedDuringTheGeocodeIsNotResurrected() = runBlocking {
        val dir = tmp.newFolder("notes")
        val r = repo(dir)
        r.upsert(note("rec-2", frozen()))
        val expected = frozen()

        r.delete("rec-2", alsoOnDevice = false)

        val merged = r.applyNearbyAddress("rec-2", expected, enriched("Somewhere"))
        assertFalse(merged)
        assertNull(r.find("rec-2"))
        // No note.json re-created for the deleted uid.
        val resurrected = NoteStore(dir).loadAll().any { it.uid == "rec-2" }
        assertFalse("deleted note must not be rewritten to disk", resurrected)
    }

    /** If the context changed (a different frozen fix), the stale lookup is refused rather than mislabelled. */
    @Test
    fun aGeocodeAgainstADifferentFixIsRefused() = runBlocking {
        val dir = tmp.newFolder("notes")
        val r = repo(dir)
        r.upsert(note("rec-3", frozen()))

        val otherFix = RecordingContext(latitude = 40.0, longitude = -74.0, locationFixUtcMs = 1L)
        val merged = r.applyNearbyAddress("rec-3", otherFix, enriched("Wrong place"))
        assertFalse(merged)
        assertNull(requireNotNull(r.find("rec-3")).recordingContext?.nearbyAddress)
    }

    /** Merging twice is idempotent: an already-addressed note is left alone. */
    @Test
    fun anAlreadyAddressedNoteIsNotReMerged() = runBlocking {
        val dir = tmp.newFolder("notes")
        val r = repo(dir)
        r.upsert(note("rec-4", enriched("Original")))

        val merged = r.applyNearbyAddress("rec-4", frozen(), enriched("Overwrite attempt"))
        assertFalse(merged)
        assertEquals("Original", requireNotNull(r.find("rec-4")).recordingContext?.nearbyAddress)
    }

    /** A decoded note with no context object is distinct from one with all-null fields (legacy safety). */
    @Test
    fun aLegacyNoteHasNoContextObject() {
        assertNull(NoteCodec.recordingContextObject(JSONObject("{}")).latitude)
        assertNull(NoteCodec.recordingContextFrom(JSONObject("{}")))
    }
}
