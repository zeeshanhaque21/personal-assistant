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
    private val context: Context,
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
    private val diar = DiarizerGuard(context, models)
    private var workerStarted = false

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
                    diar.runStream(reader, sttResult.words.isNotEmpty()) { f ->
                        _active.value = ProcessingProgress(uid, ProcessingStage.DIARIZE, f)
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
                val ready = notes.upsertStatus(uid) { current ->
                    current.copy(
                        status = NoteStatus.READY,
                        transcript = transcript,
                        error = null,
                    )
                } ?: return
                // READY means the transcript is durable; the checkpoint has no further use.
                withContext(Dispatchers.IO) { ckptFile.delete() }
                Log.i(
                    TAG,
                    "note $uid ready: ${words.size} words, ${speakers.size} speakers, " +
                        "asr=${sttResult.decodeMs}ms diar=${diarResult?.diarizeMs ?: 0}ms " +
                        "accel=$accelerator config=${guarded.configLabel} retry=${guarded.retryReason ?: "none"}",
                )
                // SUGGEST runs after the transcript is durable, and is best-effort: a missing model or a bad
                // remote URL must leave a READY note, not a FAILED one (plan Q2).
                suggestNow(ready, forceRemote = false)
            } finally {
                withContext(Dispatchers.IO) { runCatching { reader.close() } }
            }
        } catch (t: Throwable) {
            // The checkpoint is deliberately left in place: a process kill or a transient failure resumes from it.
            Log.w(TAG, "processing $uid failed", t)
            fail(note, t.message ?: t.javaClass.simpleName)
        } finally {
            _active.value = null
        }
    }

    private suspend fun fail(note: Note, message: String) {
        notes.upsertStatus(note.uid) { it.copy(status = NoteStatus.FAILED, error = message) }
    }

    /**
     * The SUGGEST stage (plan Q2/Q13). Sets SUGGESTING, runs the map-reduce over transcript windows, stores
     * the summary and the deduped actions, then notifies. A failure is logged and the note stays READY: a
     * suggestion is an addition to a note, never a reason for the note to be unusable.
     */
    private suspend fun suggestNow(note: Note, forceRemote: Boolean) {
        if (note.transcript == null) return
        _active.value = ProcessingProgress(note.uid, ProcessingStage.SUGGEST, null)
        notes.upsertStatus(note.uid) { it.copy(status = NoteStatus.SUGGESTING) } ?: return
        notes.beginEnrichment(note.uid)
        try {
            val result = withContext(Dispatchers.IO) {
                ActionSuggester(
                    context = context,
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
                ).suggest(note, forceRemote)
            }
            val enrichedTranscript = result.enrichment?.transcript ?: note.transcript
            // Speaker identity is independent of the LLM: it runs even when enrichment failed, so a usable
            // transcript still gets voices and a pending-identification prompt.
            val identifiedTranscript = withContext(Dispatchers.IO) {
                val base = requireNotNull(enrichedTranscript)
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
                merge(current, result, identifiedTranscript)
            } ?: run {
                Log.i(TAG, "note ${note.uid} removed before suggestions; nothing to persist")
                notes.endEnrichment(note.uid)
                _active.value = null
                return
            }
            // Correction learning is IO and must not run inside the repository lock; the merged note is durable.
            if (result.enrichment?.transcript != null) {
                runCatching { correctionMemory?.learn(updated, notes.sourceKey(updated)) }
            }
            onSuggestions(updated)
            Log.i(TAG, "suggested for ${note.uid}: ${result.suggestions.size} actions via ${result.backend}")
        } catch (t: Throwable) {
            Log.w(TAG, "SUGGEST failed for ${note.uid}", t)
            // NonCancellable: the usual reason to land here is cancellation (the caller went away mid-run), and
            // a suspend call in a cancelled scope throws before it persists anything. Without this the note stays
            // SUGGESTING for good - the note list shows it as still transcribing, with no Re-suggest button to
            // recover from, and only "Reprocess" clears it. Applied to the CURRENT note so a status write never
            // erases a context address or concurrent edit that landed during the run.
            withContext(NonCancellable) {
                notes.upsertStatus(note.uid) { it.copy(status = NoteStatus.READY, error = null,
                    enrichmentError = "Transcript enrichment failed: ${t.message ?: t.javaClass.simpleName}") }
            }
        } finally {
            notes.endEnrichment(note.uid)
            _active.value = null
        }
        // A transcript change landed while enrichment ran: refresh once, now that the edit is settled.
        val settled = notes.find(note.uid)
        if (settled?.reviewDirty == true && settled.transcript?.review?.approved == true) {
            notes.markReviewRefreshed(note.uid)
            resuggest(note.uid, remote = false)
        }
    }
    /**
     * Folds a SUGGEST result back into the note without rewriting transcript wording. A manual title and
     * manual tags win; completed or dismissed action states survive a refresh; correction memory is fed from
     * an approved review and its hints are attached to the enrichment result for future passes.
     *
     * [current] is the note as it stands NOW (read under the repository lock). All input-side decisions (user
     * title/tags, keep-transcript, action state) are judged against [current], so an edit or a merged address
     * that landed during the run is never overwritten; the run's own outputs (transcript, summary, suggestions)
     * are applied on top.
     */
    private fun merge(current: Note, result: ActionSuggester.Result, transcript: app.notebuddy.domain.Transcript?): Note {
        // Changes made while enrichment ran are newer than the run's input; keep the note's transcript in that case.
        val keepNoteTranscript = current.reviewDirty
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
        suggestNow(note, forceRemote = remote)
    }

    /**
     * The engine named in the settings (plan Q4). Re-created when the setting changes, so the picker takes effect
     * on the next note without a restart; closed first because the Parakeet recognizer owns native memory.
     */
    private suspend fun ensureStt(): SttTranscriber {
        val want = settings().sttEngine
        stt?.let { if (sttEngine == want) return it else it.close() }
        return withContext(Dispatchers.IO) {
            SttTranscribers.create(context, context.assets, models.dir, want).also {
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
