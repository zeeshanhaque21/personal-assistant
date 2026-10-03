package app.notebuddy.core.queue

import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.diar.DiarizationResult
import app.notebuddy.core.diar.SpeakerRun
import app.notebuddy.core.llm.ActionSuggester
import app.notebuddy.core.llm.TranscriptEnricher
import app.notebuddy.core.model.ModelRepositoryImpl
import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.core.stt.SttResult
import app.notebuddy.core.stt.SttStreamState
import app.notebuddy.core.stt.SttTranscriber
import app.notebuddy.core.stt.SttWord
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.SttEngine
import app.notebuddy.domain.Transcript
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INDEPENDENT REPRODUCTION for the reviewer's queue-merge findings, driving the REAL queue loop
 * ([ProcessingQueueImpl.process]) end to end on the JVM through the narrow injected STT and SUGGEST seams.
 *
 * This is a true mid-queue fake: the STT engine and the SUGGEST result are faked, but everything between them
 * (the checkpoint, the ALIGN stage, the transcript write, the merge, the review refresh) is the shipped code.
 *
 * Falsifier 1 (the reviewer's central finding): the merge decided "did the user edit?" from `reviewDirty`, a
 * flag no every edit path sets. A speaker rename or a correction accept/reject does not set it, so an edit made
 * between SUGGESTING and beginEnrichment (or during the run) was silently replaced by the model transcript.
 * The fix compares the note's transcript revision against the revision the run started from.
 *
 * Falsifier 2: `markReviewRefreshed` took the mutex and then called `upsert`, which takes the same (non
 * reentrant) mutex, so the refresh-after-enrichment path self-deadlocked. It now uses the lock-taking
 * `upsertStatus`; this test would hang (caught by `withTimeout`) if the deadlock returned.
 */
class QueueMergeRevisionTest {

    @Test fun resuggestPropagatesCancellationAfterPreservingTheNoteAndCleaningState() = runBlocking {
        kotlinx.coroutines.withTimeout(5_000L) {
            val root = File("build/queue-cancellation-fixtures/${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val store = NoteStore(root)
            val notes = repo(store)
            notes.load()
            val original = seeded(store, "cancel", machineTranscript())
            notes.upsert(original)
            val audio = File(original.audioPath!!).readBytes()
            var calls = 0
            val q = queue(store, notes, onSuggest = {
                calls++
                throw kotlinx.coroutines.CancellationException("provider cancelled")
            })
            try {
                q.resuggest("cancel", false)
                org.junit.Assert.fail("queue must propagate cancellation")
            } catch (_: kotlinx.coroutines.CancellationException) { }
            val current = notes.find("cancel")!!
            assertEquals(NoteStatus.READY, current.status)
            assertEquals(original.transcript, current.transcript)
            org.junit.Assert.assertArrayEquals(audio, File(current.audioPath!!).readBytes())
            assertNull(q.active.value)
            assertFalse(notes.isEnriching("cancel"))
            assertEquals("cancellation must not initiate a refresh", 1, calls)
        }
    }

    @Test fun cancelledParentStillClearsEnrichmentRegistrationAndActiveProgress() = runBlocking {
        kotlinx.coroutines.withTimeout(5_000L) {
            val root = File("build/queue-cancellation-fixtures/${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val store = NoteStore(root)
            val notes = repo(store)
            notes.load()
            val original = seeded(store, "cancel-job", machineTranscript())
            notes.upsert(original)
            lateinit var request: kotlinx.coroutines.Deferred<Unit>
            val q = queue(store, notes, onSuggest = {
                request.cancel()
                throw kotlinx.coroutines.CancellationException("parent cancelled")
            })
            request = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                q.resuggest("cancel-job", false)
            }
            request.start()
            try { request.await(); org.junit.Assert.fail("cancelled parent must propagate") }
            catch (_: kotlinx.coroutines.CancellationException) { }
            assertFalse(notes.isEnriching("cancel-job"))
            assertNull(q.active.value)
            assertEquals(NoteStatus.READY, notes.find("cancel-job")!!.status)
            assertEquals(original.transcript, notes.find("cancel-job")!!.transcript)
        }
    }

    private fun wavBytes(seed: Int): ByteArray {
        val frames = 4_000
        val data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putShort((((i % 50) * 400) + seed).toShort())
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()); head.putInt(36 + data.capacity())
        head.put("WAVE".toByteArray()); head.put("fmt ".toByteArray())
        head.putInt(16); head.putShort(1); head.putShort(1); head.putInt(16000); head.putInt(32000)
        head.putShort(2); head.putShort(16); head.put("data".toByteArray()); head.putInt(data.capacity())
        return head.array() + data.array()
    }

    private fun seeded(store: NoteStore, uid: String, transcript: Transcript?): Note {
        val dir = store.dir(NoteOrigin.Phone, uid).apply { mkdirs() }
        val audio = File(dir, "audio.wav").apply { writeBytes(wavBytes(uid.hashCode())) }
        return Note(
            uid = uid,
            origin = NoteOrigin.Phone,
            createdAt = Instant.ofEpochMilli(1_700_000_000_000L),
            durationMs = 4_000,
            title = null,
            tags = emptyList(),
            status = NoteStatus.QUEUED,
            audioPath = audio.absolutePath,
            transcript = transcript,
            error = null,
        )
    }

    /** A concatenated "hi there" ASR result, one speaker, long enough to survive alignment. */
    private fun machineTranscript() = Transcript(
        text = "machine text",
        words = listOf(
            app.notebuddy.domain.Word("machine", 0, 500, 0),
            app.notebuddy.domain.Word("text", 500, 900, 0),
        ),
        segments = listOf(app.notebuddy.domain.SpeakerSegment(0, 0, 900, "machine text", "machine text")),
        speakers = listOf(app.notebuddy.domain.Speaker(0, "Speaker 1")),
        asrModel = "fake",
        diarizationModel = "fake",
        processingMs = 1,
    )

    /** Drives the real STT stage deterministically: fills the stream state and returns one word list. */
    private class FakeStt : SttTranscriber {
        override val label = "fake"
        override suspend fun transcribeStream(
            reader: WindowedWavReader,
            state: SttStreamState,
            onWindow: (SttStreamState) -> Unit,
        ): SttResult {
            state.totalFrames = reader.numFrames
            state.sampleRate = reader.sampleRate
            state.vadDone = true
            state.done = true
            state.words += app.notebuddy.core.stt.SttChunkWord(0, "machine", 0f, 0.5f)
            state.words += app.notebuddy.core.stt.SttChunkWord(0, "text", 0.5f, 0.9f)
            onWindow(state)
            return SttResult("machine text", listOf(SttWord("machine", 0f, 0.5f), SttWord("text", 0.5f, 0.9f)), 1)
        }
    }

    /**
     * Builds a queue whose STT and SUGGEST stages are deterministic. [onSuggest] runs as the SUGGEST stage, so
     * a test can perform a concurrent user edit in the middle of the run (the exact mid-queue window).
     */
    private fun queue(
        store: NoteStore,
        notes: NotesRepositoryImpl,
        diar: () -> Unit = {},
        onSuggest: (Note) -> ActionSuggester.Result = { machineResult(it) },
    ): ProcessingQueueImpl = ProcessingQueueImpl(
        context = null, // never touched: the STT, diarize and SUGGEST stages are injected
        models = ModelRepositoryImpl(
            store.dir(NoteOrigin.Phone, "x").parentFile!!.resolve("models").apply { mkdirs() },
            null,
            CoroutineScope(Dispatchers.Unconfined),
        ),
        notes = notes,
        scope = CoroutineScope(Dispatchers.Unconfined),
        settings = { ProcessingSettings(false, false, sttEngine = SttEngine.PARAKEET) },
        sttFactory = { FakeStt() },
        // One speaker run covering the whole clip, so ALIGN labels every word speaker 0. [diar] lets a test hook
        // the DIARIZE stage to land a concurrent edit in the exact pre-READY window.
        diarize = { _, _ ->
            diar()
            GuardedDiarization(
                DiarizationResult(
                    runs = listOf(SpeakerRun(0, 0, 400)),
                    accelerator = "fake", gpuFallbackReason = null,
                    loadMs = 0, diarizeMs = 0, frameCount = 400, configLabel = "fake",
                ),
                null,
            )
        },
        suggester = { note, _ -> onSuggest(note) },
        // Speaker-voice stage bypassed: identity is orthogonal to the transcript merge under test.
        voiceExtract = { _, _, t -> t },
    )

    private fun machineResult(note: Note): ActionSuggester.Result {
        val enriched = TranscriptEnricher.Result(
            transcript = machineTranscript(),
            title = "Model title",
            tags = listOf("model"),
            summary = "Model summary",
            warnings = emptyList(),
        )
        return ActionSuggester.Result("Model summary", emptyList(), "fake", enriched)
    }

    /** A note with a transcript the user has ALREADY approved, so the refresh-after-enrichment path is armed. */
    private fun approvedTranscript(): Transcript {
        val base = machineTranscript().copy(
            text = "We need the report.",
            segments = listOf(
                app.notebuddy.domain.SpeakerSegment(0, 0, 900, "We need the report.", "We need teh report."),
            ),
            words = listOf(app.notebuddy.domain.Word("We", 0, 100, 0)),
            review = app.notebuddy.domain.TranscriptReview(
                approved = true,
                approvedText = "We need the report.",
                corrections = listOf(
                    app.notebuddy.domain.TranscriptCorrection(
                        id = "c1", segment = 0, start = 8, end = 11,
                        original = "teh", replacement = "the",
                        decision = app.notebuddy.domain.CorrectionDecision.ACCEPTED,
                    ),
                ),
            ),
        )
        return base
    }

    private fun repo(store: NoteStore) = NotesRepositoryImpl(
        store = store,
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
    )

    /**
     * The reviewer's central falsifier: a speaker rename during SUGGEST (which never sets reviewDirty) must not
     * be replaced by the model transcript, and the merged note must still carry the rename.
     */
    @Test
    fun aSpeakerRenameDuringSuggestMustNotBeReplacedByTheModelTranscript() = runBlocking {
        val root = Files.createTempDirectory("qmerge-rename").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        val seed = seeded(store, "rn", approvedTranscript().copy(speakers = listOf(app.notebuddy.domain.Speaker(0, "Speaker 1"))))
        notes.load()
        notes.upsert(seed.copy(status = NoteStatus.READY))

        val q = queue(store, notes) { note ->
            // Mid-run: the user renames the speaker. This path does NOT set reviewDirty.
            // It runs synchronously here because the suggester seam is invoked inside the SUGGEST stage.
            runBlocking { notes.renameSpeaker(note.uid, 0, "Ada").getOrThrow() }
            machineResult(note)
        }

        // A note already READY is enriched via resuggest, the same production path a mid-review edit takes;
        // re-transcribing via enqueue would legitimately replace a stale transcript before SUGGEST even runs.
        q.resuggest("rn", remote = false)

        val after = notes.find("rn")!!
        val t = after.transcript!!
        assertEquals("a mid-run speaker rename must win over the model transcript", "Ada",
            t.speakers.single().label)
        assertEquals("the model transcript must not replace the user's approved transcript", "We need the report.", t.text)
        assertEquals(NoteStatus.READY, after.status)
    }

    /**
     * The flag-free case that motivated the fix: a correction accept/reject during the run (which also does not
     * set reviewDirty through any dedicated field) must be preserved, not clobbered.
     */
    @Test
    fun aCorrectionDecisionDuringSuggestIsPreserved() = runBlocking {
        val root = Files.createTempDirectory("qmerge-decide").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        val withPending = approvedTranscript().let { t ->
            val review = t.review!!
            t.copy(review = review.copy(approved = false, approvedText = null,
                corrections = review.corrections.map { it.copy(decision = app.notebuddy.domain.CorrectionDecision.PENDING) }))
        }
        notes.load()
        notes.upsert(seeded(store, "dec", withPending).copy(status = NoteStatus.READY))

        val q = queue(store, notes) { note ->
            runBlocking { notes.reviewCorrection(note.uid, "c1", accept = false).getOrThrow() }
            machineResult(note)
        }
        q.resuggest("dec", remote = false)

        val after = notes.find("dec")!!
        val rejected = after.transcript!!.review!!.corrections.single().decision
        assertEquals("a mid-run correction rejection must survive the merge",
            app.notebuddy.domain.CorrectionDecision.REJECTED, rejected)
        // The model must not have replaced the user's transcript with the machine text.
        assertFalse(after.transcript!!.text.contains("machine"))
    }

    /**
     * Deadlock regression: a transcript that changed during the run and is approved forces the
     * refresh-after-enrichment path (`markReviewRefreshed`). If the old nested-lock form returned, the queue's
     * worker would deadlock and `awaitIdle` would time out.
     */
    @Test
    fun refreshAfterEnrichmentDoesNotDeadlock() = runBlocking {
        val root = Files.createTempDirectory("qmerge-refresh").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        notes.load()
        notes.upsert(seeded(store, "rf", approvedTranscript()))

        // SUGGEST edits the transcript (approval preserved) so the settled note is different from the run input,
        // which arms the refresh path after the run.
        val q = queue(store, notes) { note ->
            runBlocking {
                notes.editTranscriptTurn(note.uid, 0, "We need the reports now.").getOrThrow()
                notes.finishTranscriptReview(note.uid).getOrThrow()
            }
            machineResult(note)
        }
        q.start()
        q.enqueue("rf")
        // Would hang forever on the old `mutex.withLock { upsert(...) }` deadlock; a bounded wait turns that
        // into a test failure instead of a stuck suite.
        val idle = awaitIdleWithTimeout(q, 15_000L)
        assertTrue("the refresh path must not deadlock the queue", idle)
        val after = notes.find("rf")!!
        assertTrue("the user's edited transcript must survive", after.transcript!!.text.contains("reports now"))
    }

    /** A whole-note status write from a stale snapshot must still not erase an address merged mid-pipeline. */
    @Test
    fun statusWritesStillPreserveAnAddressMergedMidRun() = runBlocking {
        val root = Files.createTempDirectory("qmerge-addr").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        notes.load()
        val ctx = app.notebuddy.domain.RecordingContext(
            contextSyncedAtUtcMs = 1_790_000_000_000L,
            latitude = 34.0522, longitude = -118.2437,
            locationFixUtcMs = 1_790_000_000_000L, approximate = true,
        )
        notes.upsert(seeded(store, "ad", null).copy(recordingContext = ctx))

        val q = queue(store, notes) { note ->
            // Geocode lands mid-run, before the READY write.
            runBlocking {
                val enriched = ctx.copy(nearbyAddress = "1st St", geocodingProvider = "fake", geocodedAtUtcMs = 1L)
                notes.applyNearbyAddress(note.uid, ctx, enriched)
            }
            machineResult(note)
        }
        q.start()
        q.enqueue("ad")
        awaitIdle(q)

        val after = notes.find("ad")!!
        assertEquals("1st St", after.recordingContext!!.nearbyAddress)
        assertEquals(NoteStatus.READY, after.status)
    }

    /**
     * Privacy: an unexpected SUGGEST failure must not persist the raw throwable message into the note. The
     * failure is one an upstream backend could raise carrying a path, key or transcript fragment; only the fixed
     * user-facing text may be persisted.
     */
    @Test
    fun anUnexpectedFailureDoesNotPersistTheRawThrowableMessage() = runBlocking {
        val root = Files.createTempDirectory("qmerge-priv").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        notes.load()
        notes.upsert(seeded(store, "priv", approvedTranscript()).copy(status = NoteStatus.READY))

        val q = queue(store, notes) { _ ->
            // A hostile/leaky upstream message: exactly what must never reach note.json.
            throw IllegalStateException("boom at /data/user/0/priv/audio.wav key=sk-secret transcript=hi")
        }
        // resuggest reaches SUGGEST without re-transcribing; the failure is caught there.
        q.resuggest("priv", remote = false)

        val after = notes.find("priv")!!
        val error = after.enrichmentError.orEmpty()
        assertFalse("no file path, key or transcript text may leak into the persisted error", error.contains("priv"))
        assertFalse("no key may leak", error.contains("sk-secret"))
        assertFalse("no transcript text may leak", error.contains("transcript=hi"))
        assertEquals("Transcript enrichment failed: Processing failed. Try again.", error)
        assertEquals(NoteStatus.READY, after.status)
    }

    /**
     * Reviewer falsifier A (round two): reprocess of an already-transcribed note must still apply the ENRICHMENT's
     * corrected transcript. The bug: `suggestNow` was given the PRE-run transcript as its enrichment baseline, so
     * after the READY write installed the new machine transcript, the merge saw "current != run input" and kept the
     * machine READY transcript, discarding the enrichment's corrected text.
     */
    @Test
    fun reprocessAppliesTheEnrichmentCorrectedTranscript() = runBlocking {
        val root = Files.createTempDirectory("qmerge-reproc").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        notes.load()
        notes.upsert(seeded(store, "rp", approvedTranscript()))
        val q = queue(store, notes) { note ->
            ActionSuggester.Result(
                "sum", emptyList(), "fake",
                TranscriptEnricher.Result(
                    transcript = machineTranscript().copy(text = "CORRECTED text"),
                    title = "T", tags = emptyList(), summary = "sum", warnings = emptyList(),
                ),
            )
        }
        q.start()
        q.enqueue("rp")
        assertTrue("the queue must settle", awaitIdle(q))

        assertEquals(
            "the enrichment's corrected transcript must be applied to the READY note",
            "CORRECTED text", notes.find("rp")!!.transcript!!.text,
        )
    }

    /**
     * Reviewer falsifier C (round two): an edit landing between a pre-check read and the READY write must survive.
     * The fix compares revisions INSIDE the `upsertStatus` transform, so there is no window between the check and
     * the write. A latched concurrent writer holds the repository lock open across the whole STT stage, then lands
     * its rename exactly when the READY transform is about to run.
     */
    @Test
    fun anEditBetweenAnyReadAndTheReadyWriteSurvives() = runBlocking {
        val root = Files.createTempDirectory("qmerge-window").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        notes.load()
        notes.upsert(seeded(store, "wn", approvedTranscript()))
        val releaseEdit = java.util.concurrent.CountDownLatch(1)
        val editLanded = java.util.concurrent.CountDownLatch(1)
        val atDiarize = java.util.concurrent.CountDownLatch(1)
        // A concurrent rename, released to land while the run is in the DIARIZE stage (after runRevision is
        // seeded, before the READY write) so it exercises the exact pre-write window.
        val editor = Thread {
            runBlocking {
                atDiarize.await()
                notes.upsertStatus("wn") { cur ->
                    releaseEdit.await()
                    editLanded.countDown()
                    cur.copy(
                        transcript = cur.transcript!!.copy(
                            speakers = cur.transcript!!.speakers.map {
                                it.copy(label = "Ada", identity = app.notebuddy.domain.SpeakerIdentity.LABELED)
                            },
                        ),
                    )
                }
            }
        }
        editor.start()
        val q = queue(store, notes, diar = { atDiarize.countDown() })
        q.start()
        q.enqueue("wn")
        // The rename is held open until we release it; land it, then let the run finish its READY write.
        releaseEdit.countDown()
        editor.join(5_000)
        assertTrue("the concurrent edit must have landed", editLanded.count == 0L)
        assertTrue("the queue must settle", awaitIdle(q))

        assertEquals(
            "a rename that landed mid-run must not be replaced by the READY machine transcript",
            "Ada", notes.find("wn")!!.transcript!!.speakers.single().label,
        )
    }

    /**
     * Reviewer falsifier D (round two): a repository review write must derive its new transcript from the CURRENT
     * note inside the lock, never from a snapshot read before the lock. A rename landing after the earlier read
     * must survive a `reviewCorrection` that started before it.
     */
    @Test
    fun aReviewWriteDoesNotEraseARenameThatLandedAfterItsRead() = runBlocking {
        val root = Files.createTempDirectory("qmerge-review").toFile()
        val store = NoteStore(root)
        val notes = repo(store)
        notes.load()
        val pending = approvedTranscript().let { t ->
            val review = t.review!!
            t.copy(review = review.copy(approved = false, approvedText = null,
                corrections = review.corrections.map { it.copy(decision = app.notebuddy.domain.CorrectionDecision.PENDING) }))
        }
        notes.upsert(seeded(store, "rv", pending))
        val held = java.util.concurrent.CountDownLatch(1)
        val landed = java.util.concurrent.CountDownLatch(1)
        val editor = Thread {
            runBlocking {
                notes.upsertStatus("rv") { cur ->
                    held.countDown()
                    Thread.sleep(400)
                    landed.countDown()
                    cur.copy(transcript = cur.transcript!!.copy(
                        speakers = cur.transcript!!.speakers.map {
                            it.copy(label = "Ada", identity = app.notebuddy.domain.SpeakerIdentity.LABELED)
                        },
                    ))
                }
            }
        }
        editor.start()
        held.await()
        // The review write starts while the rename holds the lock; it must re-derive under the lock.
        notes.reviewCorrection("rv", "c1", accept = true).getOrThrow()
        editor.join(5_000)
        assertEquals("the rename must have landed", 0L, landed.count)

        val after = notes.find("rv")!!.transcript!!
        assertEquals(app.notebuddy.domain.CorrectionDecision.ACCEPTED, after.review!!.corrections.single().decision)
        assertEquals("the rename must survive the review write", "Ada", after.speakers.single().label)
    }

    private suspend fun awaitIdle(q: ProcessingQueueImpl, timeoutMs: Long = 10_000L): Boolean =
        awaitIdleWithTimeout(q, timeoutMs)

    private suspend fun awaitIdleWithTimeout(q: ProcessingQueueImpl, timeoutMs: Long): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            while (q.backlog.value > 0 || q.active.value != null) kotlinx.coroutines.delay(5)
            true
        } ?: false
}
