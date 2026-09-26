package app.amarnote.core.queue

import android.content.Context
import android.util.Log
import app.amarnote.core.align.Aligner
import app.amarnote.core.diar.Diarizer
import app.amarnote.core.diar.WavReader
import app.amarnote.core.model.ModelRepositoryImpl
import app.amarnote.core.notes.NotesRepositoryImpl
import app.amarnote.core.store.MarkdownExport
import app.amarnote.core.stt.ChunkedTranscriber
import app.amarnote.core.stt.SttEngine
import app.amarnote.domain.Note
import app.amarnote.domain.NoteStatus
import app.amarnote.domain.ProcessingProgress
import app.amarnote.domain.ProcessingQueue
import app.amarnote.domain.ProcessingStage
import app.amarnote.domain.SyncState
import app.amarnote.domain.Transcript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val onNoteReady: suspend (Note) -> Unit,
) : ProcessingQueue {

    private val _active = MutableStateFlow<ProcessingProgress?>(null)
    override val active: StateFlow<ProcessingProgress?> = _active.asStateFlow()

    private val _backlog = MutableStateFlow(0)
    override val backlog: StateFlow<Int> = _backlog.asStateFlow()

    private val channel = Channel<String>(capacity = Channel.UNLIMITED)
    private val enqueued = LinkedHashSet<String>()
    private val lock = Mutex()

    private var stt: ChunkedTranscriber? = null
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
        if (audio == null || !audio.isFile) {
            fail(note, "audio file missing")
            return
        }

        try {
            _active.value = ProcessingProgress(uid, ProcessingStage.TRANSCRIBE, null)
            notes.upsert(note.copy(status = NoteStatus.TRANSCRIBING, error = null))

            val wav = withContext(Dispatchers.IO) { WavReader.read(audio) }
            val engine = ensureStt()
            val sttResult = engine.transcribe(wav.samples, wav.sampleRate)

            _active.value = ProcessingProgress(uid, ProcessingStage.DIARIZE, null)
            notes.upsert(note.copy(status = NoteStatus.DIARIZING))

            // Guard: if ASR produced speech but diarization produced nothing usable, rerun on a safer config
            // rather than shipping a transcript with no speaker labels and no explanation. See DiarizerGuard.
            val guarded = withContext(Dispatchers.IO) {
                diar.run(wav.samples, sttResult.words.isNotEmpty())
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
            val ready = note.copy(
                status = NoteStatus.READY,
                transcript = transcript,
                error = null,
                sync = if (note.sync is SyncState.Off) SyncState.Off else SyncState.Pending,
            )
            notes.upsert(ready)
            Log.i(
                TAG,
                "note $uid ready: ${words.size} words, ${speakers.size} speakers, " +
                    "asr=${sttResult.decodeMs}ms diar=${diarResult?.diarizeMs ?: 0}ms " +
                    "accel=$accelerator config=${guarded.configLabel} retry=${guarded.retryReason ?: "none"}",
            )
            onNoteReady(ready)
        } catch (t: Throwable) {
            Log.w(TAG, "processing $uid failed", t)
            fail(note, t.message ?: t.javaClass.simpleName)
        } finally {
            _active.value = null
        }
    }

    private suspend fun fail(note: Note, message: String) {
        notes.upsert(note.copy(status = NoteStatus.FAILED, error = message))
    }

    private suspend fun ensureStt(): ChunkedTranscriber {
        stt?.let { return it }
        return withContext(Dispatchers.IO) {
            ChunkedTranscriber.create(context.assets, models.dir).also { stt = it }
        }
    }

    companion object {
        private const val TAG = "AmarQueue"
    }
}
