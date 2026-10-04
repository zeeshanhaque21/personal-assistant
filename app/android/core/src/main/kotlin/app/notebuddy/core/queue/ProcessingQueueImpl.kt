package app.notebuddy.core.queue

import android.content.Context
import android.util.Log
import app.notebuddy.core.align.Aligner
import app.notebuddy.core.diar.Diarizer
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.llm.ActionSuggester
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.model.ModelRepositoryImpl
import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.core.speaker.SpeakerVoices
import app.notebuddy.core.store.MarkdownExport
import app.notebuddy.core.stt.SttStreamState
import app.notebuddy.core.stt.SttTranscriber
import app.notebuddy.core.stt.SttTranscribers
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.ProcessingProgress
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.ProcessingStage
import app.notebuddy.domain.ProcessingQueue
import app.notebuddy.domain.SttEngine
import app.notebuddy.domain.Transcript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Serial note pipeline: transcribe with Parakeet, diarize with Nemotron, align, then persist a READY note.
 *
 * Models are loaded lazily on first use and kept for the process lifetime. A failed stage marks the note
 * FAILED with the exact message and leaves the WAV on disk so [NotesRepository.reprocess] can retry.
 */
internal class ProcessingQueueImpl(
    /** Android Context for the real STT/suggester backends; null only when tests inject both seams. */
    private val context: Context?,
    private val models: ModelRepositoryImpl,
    private val notes: NotesRepositoryImpl,
    private val scope: CoroutineScope,
    /** Live settings; read at each SUGGEST run so a backend change applies without a restart. */
    private val settings: () -> app.notebuddy.domain.ProcessingSettings = {
        app.notebuddy.domain.ProcessingSettings(false, false)
    },
    private val secrets: app.notebuddy.core.secret.SecretStore? = null,
    /** Called after suggestions land, to post the notification (plan Q25). */
    private val onSuggestions: (Note) -> Unit = {},
    private val speakerLibrary: app.notebuddy.core.speaker.SpeakerLibrary? = null,
    private val correctionMemory: app.notebuddy.core.llm.CorrectionMemory? = null,
    /**
     * Test seam: replaces the on-device STT engine so a JVM test can drive the real queue loop end to end
     * without an Android Context or model files. Production leaves this null and [ensureStt] builds the engine
     * named by the settings.
     */
    private val sttFactory: ((SttEngine) -> SttTranscriber)? = null,
    /**
     * Test seam: replaces the guarded diarization pass. Production leaves this null and uses [DiarizerGuard]
     * against the real model; a JVM test injects a deterministic result so the queue loop runs without a Context,
     * model files or a GPU. Returning null is the "diarizer unavailable" case.
     */
    private val diarize: ((WindowedWavReader, Boolean) -> GuardedDiarization?)? = null,
    /**
     * Test seam: replaces the SUGGEST stage's LLM call so the merge path can be exercised with a deterministic
     * result. Production leaves this null and [ActionSuggester] runs against the real backend.
     */
    private val suggester: ((Note, Boolean) -> app.notebuddy.core.llm.ActionSuggester.Result)? = null,
    /** Test seam: replaces the on-device speaker-voice extraction used after SUGGEST. */
    private val voiceExtract: ((File, File, app.notebuddy.domain.Transcript) -> app.notebuddy.domain.Transcript)? = null,
) : ProcessingQueue {

    private val _active = MutableStateFlow<ProcessingProgress?>(null)
    override val active: StateFlow<ProcessingProgress?> = _active.asStateFlow()

    private val _backlog = MutableStateFlow(0)
    override val backlog: StateFlow<Int> = _backlog.asStateFlow()

    private val channel = Channel<String>(capacity = Channel.UNLIMITED)
    private val enqueued = LinkedHashSet<String>()
    private val lock = Mutex()

    private var stt: SttTranscriber? = null
    private var sttEngine: SttEngine? = null
    // Lazy so a JVM test that injects the STT, diarize and SUGGEST seams never needs a real Android Context or
    // model files; production touches it on the first DIARIZE stage exactly as before.
    private val diar by lazy { DiarizerGuard(requireNotNull(context), models) }
    private var workerStarted = false

    /**
     * The transcript revision each in-flight run was launched against, keyed by uid. Used by
     * [seedTranscriptRevisions] / [clearTranscriptRevision] so a user edit made before enrichment even began is
     * still comparable. Guarded by [lock]; bounded to the notes that actually have a run in flight.
     */
    private val runRevisions = HashMap<String, String>()

    private suspend fun seedTranscriptRevisions(uid: String, note: Note, revision: String) {
        lock.withLock { runRevisions[uid] = revision }
    }

    private suspend fun clearTranscriptRevision(uid: String) {
        lock.withLock { runRevisions.remove(uid) }
    }

    /** A pipeline failure that carries a caller-safe message; the raw cause is never persisted or surfaced. */
    internal class PipelineFailure(val userMessage: String, cause: Throwable? = null) : Exception(userMessage, cause)

    fun start() {
        if (workerStarted) return
        workerStarted = true
        scope.launch {
            for (uid in channel) {
                process(uid)
                lock.withLock { enqueued.remove(uid) }
                _backlog.value = lock.withLock { enqueued.size }
            }
        }
    }

    /** Queues every note that has audio but no transcript, oldest first. */
    suspend fun enqueuePending() {
        val pending = notes.current()
            .filter { it.audioPath != null && it.transcript == null && it.status != NoteStatus.FAILED }
            .sortedBy { it.createdAt }
        for (n in pending) enqueue(n.uid)
    }

    suspend fun enqueue(uid: String) {
        val added = lock.withLock {
            if (enqueued.add(uid)) true else false
        }
        if (added) {
            _backlog.value = lock.withLock { enqueued.size }
            channel.send(uid)
        }
    }

    private suspend fun process(uid: String) {
        val note = notes.find(uid) ?: return
        val audio = note.audioPath?.let { File(it) }
        val audioDir = audio?.parentFile
        if (audio == null || !audio.isFile || audioDir == null) {
            fail(note, "audio file missing")
            return
        }

        // One pipeline run. The revision pinned here is the note's transcript BEFORE the STT/SUGGEST pass; the
        // merge later refuses to overwrite a transcript the user changed during the run. A fixed revision
        // captured at the very start (rather than a dirty flag checked at merge time) also covers a rename,
        // identify or accept/reject that lands between SUGGESTING and beginEnrichment without setting a flag.
        val runRevision = NotesRepositoryImpl.transcriptRevision(note.transcript)
        seedTranscriptRevisions(uid, note, runRevision)

        // Checkpoint lives beside the audio, inside the note's own directory; the store owns that directory and
        // deletes it with the note, so a checkpoint can never outlive the audio it describes.
        val ckptFile = PipelineCheckpoint.file(audioDir)
        val audioBytes = audio.length()
        val audioModified = audio.lastModified()

        try {
            val engine = ensureStt()
            val reader = withContext(Dispatchers.IO) { WindowedWavReader.open(audio) }
            try {
                val ckpt = withContext(Dispatchers.IO) { PipelineCheckpoint.read(ckptFile, audioBytes, audioModified) }
                if (ckpt != null) {
                    Log.i(TAG, "resuming $uid with ${ckpt.stt?.words?.size ?: 0} decoded words")
                } else {
                    notes.upsertStatus(uid) { it.copy(status = NoteStatus.TRANSCRIBING, error = null) }
                }

                // ---- STT. The reader is the only source of audio: no stage ever holds the file. A checkpoint
                // written during diarization carries the *finished* STT state (done = true), and feeding it back
                // through transcribeStream is a no-op that returns the same result, so a kill in the diarization
                // stage never re-decodes an hour of speech.
                val state = ckpt?.stt ?: SttStreamState()
                _active.value = ProcessingProgress(uid, ProcessingStage.TRANSCRIBE, state.progress())
                var lastSaveMs = System.currentTimeMillis()
                val sttResult = withContext(Dispatchers.IO) {
                    engine.transcribeStream(reader, state) { s ->
                        _active.value = ProcessingProgress(uid, ProcessingStage.TRANSCRIBE, s.progress())
                        // Per-window persistence, throttled: the checkpoint grows with the transcript, and a
                        // 77-minute note has ~300 windows, so writing every one costs more flash than it is worth.
                        val now = System.currentTimeMillis()
                        if (s.done || now - lastSaveMs >= CHECKPOINT_INTERVAL_MS) {
                            lastSaveMs = now
                            PipelineCheckpoint(audioBytes, audioModified, s).save(ckptFile)
                        }
                    }
                }

                // The last STT checkpoint already says transcription is done (`stt.done`), so a kill during
                // diarization resumes with the words intact and does not re-decode an hour of speech.

                // ---- Diarization. A second pass over the same reader (DiarizerGuard rewinds it and feeds
                // DiarStreamSession), not a tee of the STT pass: the reader is a cursor, so a second pass costs
                // one more decode and keeps both stages independent and restartable.
                //
                // Restarted from zero on resume, not from a saved cursor: the offline pass over the whole file is
                // deterministic (P0 proved the streamed steps are bit-identical), so a rerun yields the same runs,
                // while resuming a GPU stream mid-file would need its hidden state. Zero is a bounded earlier
                // point, and tmp/dp_check4 shows the rerun reproduces the uninterrupted runs exactly.
                _active.value = ProcessingProgress(uid, ProcessingStage.DIARIZE, null)
                notes.upsertStatus(uid) { it.copy(status = NoteStatus.DIARIZING) }

                // Guard: if ASR produced speech but diarization produced nothing usable, rerun on a safer config
                // rather than shipping a transcript with no speaker labels and no explanation. See DiarizerGuard.
                val guarded = withContext(Dispatchers.IO) {
                    val injected = diarize
                    if (injected != null) {
                        injected(reader, sttResult.words.isNotEmpty())
                            ?: GuardedDiarization(null, "diarizer unavailable")
                    } else {
                        diar.runStream(reader, sttResult.words.isNotEmpty()) { f ->
                            _active.value = ProcessingProgress(uid, ProcessingStage.DIARIZE, f)
                        }
                    }
                }
                val diarResult = guarded.result
                val runs = diarResult?.runs.orEmpty()
                val accelerator = diarResult?.accelerator ?: "none"
                if (diarResult?.gpuFallbackReason != null) {
                    Log.w(TAG, "diarization fell back to CPU: ${diarResult.gpuFallbackReason}")
                }
                guarded.retryReason?.let { Log.w(TAG, "diarization retried: $it") }

                _active.value = ProcessingProgress(uid, ProcessingStage.ALIGN, null)
                val words = Aligner.align(sttResult.words, runs)
                val segments = Aligner.segments(words)
                val speakers = Aligner.speakers(words)

                val totalMs = (sttResult.decodeMs) + (diarResult?.diarizeMs ?: 0L)
                val transcript = Transcript(
                    text = sttResult.text,
                    words = words,
                    segments = segments,
                    speakers = speakers,
                    asrModel = MarkdownExport.ASR_MODEL,
                    diarizationModel = guarded.diarizationModelLabel,
                    processingMs = totalMs,
                )
                // Gate on the transcript actually changing: if the user edited the transcript while STT ran, the
                // stale machine transcript must not replace the edit. The revision compare happens INSIDE the
                // upsertStatus transform, against the CURRENT note under the repository mutex, so an edit that
                // lands between a pre-check read and this write can never slip through: there is no window.
                val ready = notes.upsertStatus(uid) { current ->
                    val editedDuringRun = current.transcript?.let {
                        NotesRepositoryImpl.transcriptRevision(it) != runRevision
                    } == true
                    if (editedDuringRun) {
                        current.copy(status = NoteStatus.READY, error = null, reviewDirty = true)
                    } else {
                        current.copy(
                            status = NoteStatus.READY,
                            transcript = transcript,
                            error = null,
                        )
                    }
                } ?: return
                // READY means the transcript is durable; the checkpoint has no further use.
                withContext(Dispatchers.IO) { ckptFile.delete() }
                Log.i(
                    TAG,
                    "note $uid ready: ${words.size} words, ${speakers.size} speakers, " +
                        "asr=${sttResult.decodeMs}ms diar=${diarResult?.diarizeMs ?: 0}ms " +
                        "accel=$accelerator config=${guarded.configLabel} retry=${guarded.retryReason ?: "none"}",
                )
                // SUGGEST runs after the transcript is durable. The enrichment baseline is the pass's OWN output
                // transcript (the machine transcript this run produced), so:
                //  - when no edit landed, READY installed exactly this transcript, current == baseline and the
                //    enrichment's corrected transcript is applied on top (a reprocess must still enrich);
                //  - when a user edit landed before READY, READY kept the user's transcript, so current != this
                //    machine baseline and the merge keeps the user's edit instead of replacing it.
                // Using the machine transcript (not `ready.transcript`, which is the user's when an edit landed) is
                // what disambiguates these two cases; passing the user's transcript as the baseline would make a
                // mid-run edit look like the pass's own input and silently discard it.
                val machineRevision = NotesRepositoryImpl.transcriptRevision(transcript)
                seedTranscriptRevisions(uid, ready, machineRevision)
                suggestNow(ready, machineRevision, transcript, forceRemote = false)
            } finally {
                withContext(Dispatchers.IO) { runCatching { reader.close() } }
            }
        } catch (t: Throwable) {
            // The checkpoint is deliberately left in place: a process kill or a transient failure resumes from it.
            Log.w(TAG, "processing $uid failed", t)
            fail(note, failureMessage(t))
        } finally {
            _active.value = null
            clearTranscriptRevision(uid)
        }
    }

    /** A user-facing message for an unexpected pipeline failure that never leaks the raw exception text. */
    private fun failureMessage(t: Throwable): String =
        if (t is PipelineFailure) t.userMessage else "Processing failed. Try again."

    private suspend fun fail(note: Note, message: String) {
        notes.upsertStatus(note.uid) { it.copy(status = NoteStatus.FAILED, error = message) }
    }

    /**
     * The SUGGEST stage (plan Q2/Q13). Sets SUGGESTING, runs the map-reduce over transcript windows, stores
     * the summary and the deduped actions, then notifies. A failure is logged and the note stays READY: a
     * suggestion is an addition to a note, never a reason for the note to be unusable.
     */
    private suspend fun suggestNow(
        note: Note,
        runRevision: String,
        runInputTranscript: app.notebuddy.domain.Transcript?,
        forceRemote: Boolean,
        /**
         * True for the internal refresh pass after a mid-run user edit: enrichment runs to fold the edit into the
         * title/summary/actions, but the note's OWN transcript is authoritative and must never be replaced by the
         * fresh machine transcript (which predates the user's edit). Without this the refresh loop would silently
         * undo the very edit that triggered it.
         */
        preserveTranscript: Boolean = false,
    ) {
        if (note.transcript == null) return
        _active.value = ProcessingProgress(note.uid, ProcessingStage.SUGGEST, null)
        notes.upsertStatus(note.uid) { it.copy(status = NoteStatus.SUGGESTING) } ?: return
        notes.beginEnrichment(note.uid)
        // The input transcript this pass is enriching. If the note's transcript differs from this at merge time,
        // the user changed it during the run (via any edit path, with or without a flag) and the edit wins.
        val enrichmentInput = runInputTranscript ?: note.transcript
        try {
            val result = withContext(Dispatchers.IO) {
                val fake = suggester
                if (fake != null) return@withContext fake(note, forceRemote)
                ActionSuggester(
                    context = requireNotNull(context) { "no Android Context for the real suggester" },
                    settings = settings,
                    secrets = secrets,
                    correctionHints = {
                        // Plan: feed approved wording from earlier reviews back into correction, scoped to the
                        // people confirmed on this note (unconfirmed turns learn nothing and inherit nothing).
                        val people = note.transcript?.speakers
                            ?.filter { it.identity == app.notebuddy.domain.SpeakerIdentity.CONFIRMED }
                            ?.mapNotNull { it.personId }
                            ?.toSet().orEmpty()
                        val text = note.transcript?.let { t -> t.segments.joinToString("\n") { it.rawText ?: it.text } }.orEmpty()
                        if (text.isBlank()) null else runBlocking { correctionMemory?.hints(text, people) }
                    },
                    onProgress = { doneMs, totalMs ->
                        _active.value = ProcessingProgress(
                            note.uid,
                            ProcessingStage.SUGGEST,
                            if (totalMs > 0) (doneMs.toFloat() / totalMs).coerceIn(0f, 1f) else null,
                            doneMs,
                            totalMs,
                        )
                    },
                ).suggest(note, forceRemote, kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
            }
            val enrichedTranscript = result.enrichment?.transcript ?: note.transcript
            // Speaker identity is independent of the LLM: it runs even when enrichment failed, so a usable
            // transcript still gets voices and a pending-identification prompt.
            val identifiedTranscript = withContext(Dispatchers.IO) {
                val base = requireNotNull(enrichedTranscript)
                val extract = voiceExtract
                if (extract != null) return@withContext extract(File(requireNotNull(note.audioPath)),
                    models.path(ModelCatalog.SPEAKER_VOICE.files.single().name), base)
                try {
                    val voices = SpeakerVoices().extract(
                        File(requireNotNull(note.audioPath)),
                        models.path(ModelCatalog.SPEAKER_VOICE.files.single().name),
                        base,
                    )
                    voices.copy(speakers = voices.speakers.map { speaker ->
                        // A user-confirmed remembered voice or an explicit per-note label is authoritative and
                        // is never replaced by a fresh suggestion.
                        val settled = note.transcript?.speakers?.firstOrNull {
                            it.id == speaker.id && (it.identity == app.notebuddy.domain.SpeakerIdentity.CONFIRMED ||
                                it.identity == app.notebuddy.domain.SpeakerIdentity.LABELED)
                        }
                        settled?.let { c -> speaker.copy(label = c.label, personId = c.personId, identity = c.identity) }
                            ?: speakerLibrary?.match(speaker) ?: speaker
                    })
                } catch (t: Exception) {
                    Log.w(TAG, "Voice identity unavailable for ${note.uid}", t)
                    base.copy(speakers = base.speakers.map {
                        if (it.identity == app.notebuddy.domain.SpeakerIdentity.CONFIRMED ||
                            it.identity == app.notebuddy.domain.SpeakerIdentity.LABELED) it else
                            it.copy(identity = app.notebuddy.domain.SpeakerIdentity.UNAVAILABLE)
                    })
                }
            }
            val updated = notes.upsertStatus(note.uid) { current ->
                merge(current, result, identifiedTranscript, enrichmentInput, preserveTranscript)
            } ?: run {
                Log.i(TAG, "note ${note.uid} removed before suggestions; nothing to persist")
                notes.endEnrichment(note.uid)
                _active.value = null
                return
            }
            // Correction learning is IO and must not run inside the repository lock; the merged note is durable.
            if (result.enrichment?.transcript != null) {
                runCatching {
                    val source = notes.sourceKey(updated)
                    correctionMemory?.learn(updated, source)
                    if (notes.find(updated.uid) == null) correctionMemory?.removeSource(source)
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
            onSuggestions(updated)
            Log.i(TAG, "suggested for ${note.uid}: ${result.suggestions.size} actions via ${result.backend}")
        } catch (t: Throwable) {
            val cancelled = t is kotlinx.coroutines.CancellationException
            Log.w(TAG, if (cancelled) "SUGGEST cancelled for ${note.uid}" else "SUGGEST failed for ${note.uid}")
            // NonCancellable: the usual reason to land here is cancellation (the caller went away mid-run), and
            // a suspend call in a cancelled scope throws before it persists anything. Without this the note stays
            // SUGGESTING for good - the note list shows it as still transcribing, with no Re-suggest button to
            // recover from, and only "Reprocess" clears it. Applied to the CURRENT note so a status write never
            // erases a context address or concurrent edit that landed during the run. The reason is a fixed
            // message, never the raw throwable text, so no transcript key or arbitrary upstream string persists.
            withContext(NonCancellable) {
                notes.upsertStatus(note.uid) { it.copy(status = NoteStatus.READY, error = null,
                    enrichmentError = if (cancelled) "Transcript enrichment cancelled"
                        else "Transcript enrichment failed: ${failureMessage(t)}") }
            }
            if (cancelled) throw t
        } finally {
            withContext(NonCancellable) {
                try { notes.endEnrichment(note.uid) } finally { _active.value = null }
            }
        }
        // A transcript change landed while enrichment ran: refresh once, now that the edit is settled.
        val settled = notes.find(note.uid)
        val settledChanged = settled?.transcript?.let {
            NotesRepositoryImpl.transcriptRevision(it) != runRevision
        } == true
        if (settled != null && settledChanged && settled.transcript?.review?.approved == true) {
            if (notes.markReviewRefreshed(note.uid)) {
                // Re-run enrichment on the settled (user) transcript to fold the missed edit into the title,
                // summary and actions, while never replacing that transcript with the stale machine one.
                val refreshed = notes.find(note.uid) ?: return
                val rev = NotesRepositoryImpl.transcriptRevision(refreshed.transcript)
                seedTranscriptRevisions(note.uid, refreshed, rev)
                try {
                    suggestNow(refreshed, rev, refreshed.transcript, forceRemote = false, preserveTranscript = true)
                } finally {
                    clearTranscriptRevision(note.uid)
                }
            }
        }
    }
    /**
     * Folds a SUGGEST result back into the note without rewriting transcript wording. A manual title and
     * manual tags win; completed or dismissed action states survive a refresh; correction memory is fed from
     * an approved review and its hints are attached to the enrichment result for future passes.
     *
     * [current] is the note as it stands NOW (read under the repository lock). Whether the transcript changed
     * during the run is decided by comparing [current]'s transcript revision to the run's [runInputTranscript],
     * NOT by a dirty flag: a speaker rename/identify or a correction accept/reject that lands mid-run (and sets
     * no flag) still makes the user's transcript win over the model's. All other input-side decisions (user
     * title/tags, action state) are judged against [current] too, so an edit or a merged address that landed
     * during the run is never overwritten; the run's own outputs are applied on top.
     */
    private fun merge(
        current: Note,
        result: ActionSuggester.Result,
        transcript: app.notebuddy.domain.Transcript?,
        runInputTranscript: app.notebuddy.domain.Transcript?,
        preserveTranscript: Boolean = false,
    ): Note {
        // A user edit newer than the run's input: keep the note's transcript and any settled review state. The
        // refresh pass additionally always preserves the note's own transcript: it re-runs enrichment only to fold
        // a mid-run edit into the surrounding fields, and the fresh machine transcript it produces predates that
        // edit.
        val keepNoteTranscript = preserveTranscript ||
            NotesRepositoryImpl.transcriptRevision(current.transcript) !=
            NotesRepositoryImpl.transcriptRevision(runInputTranscript)
        return current.copy(
            status = NoteStatus.READY,
            title = if (current.titleIsUserEdited) current.title else result.enrichment?.title ?: current.title,
            titleProvisional = if (current.titleIsUserEdited) false else result.enrichment?.title == null,
            tags = mergeTags(current, result.enrichment?.tags.orEmpty()),
            transcript = if (keepNoteTranscript) current.transcript else transcript,
            enrichmentError = result.enrichment?.warnings?.takeIf { it.isNotEmpty() }?.joinToString("; "),
            summary = result.summary ?: current.summary,
            summaryStale = result.summary == null,
            suggestions = mergeSuggestions(current.suggestions, result.suggestions),
            actionsStale = false,
            error = null,
        )
    }

    private fun mergeTags(note: Note, generated: List<String>): List<String> {
        // A tag the user added or removed stays as they left it, except model tags they never touched.
        val user = note.tagsManuallyAdded.toSet()
        val removed = note.tags.filterNot { it.lowercase() in generated.map(String::lowercase) || it in user }
        val kept = note.tags.filter { it in user || it.lowercase() in generated.map(String::lowercase) }
        return (kept + generated + removed).distinctBy { it.lowercase() }.take(12)
    }

    private fun mergeSuggestions(
        previous: List<app.notebuddy.domain.SuggestedAction>,
        fresh: List<app.notebuddy.domain.SuggestedAction>,
    ): List<app.notebuddy.domain.SuggestedAction> = fresh.map { action ->
        val settled = previous.firstOrNull { it.id == action.id }
        if (settled != null && settled.state in setOf(app.notebuddy.domain.ActionState.DONE, app.notebuddy.domain.ActionState.DISMISSED)) {
            action.copy(state = settled.state)
        } else {
            action
        }
    }

    /** Manual "Re-suggest" (plan Q2) and per-note "Re-run on remote" (plan Q3). */
    suspend fun resuggest(uid: String, remote: Boolean) {
        val note = notes.find(uid) ?: return
        if (note.transcript == null) return
        val revision = NotesRepositoryImpl.transcriptRevision(note.transcript)
        seedTranscriptRevisions(uid, note, revision)
        try {
            suggestNow(note, revision, note.transcript, forceRemote = remote)
        } finally {
            clearTranscriptRevision(uid)
        }
    }

    /**
     * The engine named in the settings (plan Q4). Re-created when the setting changes, so the picker takes effect
     * on the next note without a restart; closed first because the Parakeet recognizer owns native memory.
     */
    private suspend fun ensureStt(): SttTranscriber {
        val want = settings().sttEngine
        stt?.let { if (sttEngine == want) return it else it.close() }
        return withContext(Dispatchers.IO) {
            val created = sttFactory?.invoke(want)
                ?: SttTranscribers.create(requireNotNull(context), requireNotNull(context).assets, models.dir, want)
            created.also {
                stt = it
                sttEngine = want
            }
        }
    }

    companion object {
        private const val TAG = "NoteBuddyQueue"

        /** How often the STT checkpoint is written to disk while decoding windows. */
        private const val CHECKPOINT_INTERVAL_MS = 10_000L
    }
}
