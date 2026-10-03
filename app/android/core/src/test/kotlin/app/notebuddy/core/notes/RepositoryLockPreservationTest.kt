package app.notebuddy.core.notes

import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.domain.TranscriptReview
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Word
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT REPRODUCTION for the reviewer's repository-lock finding (item 3): the review/mutate paths must
 * operate on the CURRENT retained note under the repository lock, never on a whole snapshot captured earlier,
 * so a concurrent geocode merge (or a title/tag edit) is not erased, and a concurrent delete is never
 * resurrected.
 */
class RepositoryLockPreservationTest {

    private fun note(uid: String, ctx: RecordingContext? = null, title: String? = "T"): Note = Note(
        uid = uid,
        origin = NoteOrigin.Phone,
        createdAt = Instant.ofEpochMilli(1_700_000_000_000L),
        durationMs = 4000,
        title = title,
        tags = emptyList(),
        status = NoteStatus.READY,
        audioPath = null,
        transcript = Transcript(
            text = "We need the report.",
            words = listOf(Word("We", 0, 100, 0)),
            segments = listOf(SpeakerSegment(0, 0, 900, "We need the report.", "We need teh report.")),
            speakers = listOf(Speaker(0, "Speaker 1")),
            asrModel = "asr", diarizationModel = "diar", processingMs = 1,
            review = TranscriptReview(
                approved = false,
                corrections = listOf(
                    TranscriptCorrection("c1", 0, 8, 11, "teh", "the", CorrectionDecision.PENDING),
                ),
            ),
        ),
        error = null,
        recordingContext = ctx,
    )

    private fun repo(store: NoteStore) = NotesRepositoryImpl(
        store = store,
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {}, onReprocess = {}, onNoteChanged = {},
    )

    /** setTitle must not erase an address merged before it, because it merges into the current note. */
    @Test
    fun setTitlePreservesAnAddressMergedEarlier() = runBlocking {
        val root = Files.createTempDirectory("lock-title").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L, latitude = 34.0, longitude = -118.0,
            locationFixUtcMs = 1_790_000_000_000L, approximate = true,
        )
        r.upsert(note("t1", ctx))
        // Geocode lands first (a real merge), then a title edit built from a pre-merge snapshot must not erase it.
        r.applyNearbyAddress("t1", ctx, ctx.copy(nearbyAddress = "1st St", geocodingProvider = "fake", geocodedAtUtcMs = 1L))
        r.setTitle("t1", "Renamed").getOrThrow()
        val after = r.find("t1")!!
        assertEquals("Renamed", after.title)
        assertEquals("1st St", after.recordingContext!!.nearbyAddress)
    }

    /** A correction decision must not erase an address merged before it. */
    @Test
    fun reviewCorrectionPreservesAnAddressMergedEarlier() = runBlocking {
        val root = Files.createTempDirectory("lock-review").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L, latitude = 34.0, longitude = -118.0,
            locationFixUtcMs = 1_790_000_000_000L, approximate = true,
        )
        r.upsert(note("t2", ctx))
        r.applyNearbyAddress("t2", ctx, ctx.copy(nearbyAddress = "2nd St", geocodingProvider = "fake", geocodedAtUtcMs = 1L))
        r.reviewCorrection("t2", "c1", accept = true).getOrThrow()
        val after = r.find("t2")!!
        assertEquals(CorrectionDecision.ACCEPTED, after.transcript!!.review!!.corrections.single().decision)
        assertEquals("2nd St", after.recordingContext!!.nearbyAddress)
    }

    /** A geocode merge must not erase a user title that landed first. */
    @Test
    fun applyAddressPreservesAUserTitleEditedFirst() = runBlocking {
        val root = Files.createTempDirectory("lock-addr").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        val ctx = RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L, latitude = 34.0, longitude = -118.0,
            locationFixUtcMs = 1_790_000_000_000L, approximate = true,
        )
        r.upsert(note("t3", ctx))
        r.setTitle("t3", "User Title").getOrThrow()
        r.applyNearbyAddress("t3", ctx, ctx.copy(nearbyAddress = "3rd St", geocodingProvider = "fake", geocodedAtUtcMs = 1L))
        val after = r.find("t3")!!
        assertEquals("User Title", after.title)
        assertEquals("3rd St", after.recordingContext!!.nearbyAddress)
    }

    /** A late pipeline status write after a delete must not resurrect the note. */
    @Test
    fun aLateWriteAfterDeleteDoesNotResurrectTheNote() = runBlocking {
        val root = Files.createTempDirectory("lock-del").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("t4"))
        r.delete("t4", alsoOnDevice = false).getOrThrow()
        val late = r.upsertStatus("t4") { it.copy(status = NoteStatus.READY) }
        assertNull("a write for a deleted note must be refused, not resurrect it", late)
        assertTrue(r.find("t4") == null)
    }

    /** markReviewRefreshed must not deadlock (non-reentrant mutex) and must return false for a deleted note. */
    @Test
    fun markReviewRefreshedDoesNotDeadlockAndRefusesDeleted() = runBlocking {
        val root = Files.createTempDirectory("lock-refresh").toFile()
        val store = NoteStore(root)
        val r = repo(store)
        r.load()
        r.upsert(note("t5"))
        assertTrue(r.markReviewRefreshed("t5"))
        r.delete("t5", alsoOnDevice = false).getOrThrow()
        assertFalse("a deleted note is not marked refreshed", r.markReviewRefreshed("t5"))
    }
}
