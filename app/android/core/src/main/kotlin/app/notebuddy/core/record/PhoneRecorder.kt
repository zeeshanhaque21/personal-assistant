/*
 * In-app phone recording (P2).
 *
 * [PhoneRecorder] owns the note lifecycle (create RECORDING note, queue it on stop) and [RecorderHub] owns the
 * live session shared with [RecorderService], which is the foreground service that holds the microphone and keeps
 * the process alive with the screen off.
 */
package app.notebuddy.core.record

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.notebuddy.core.device.RecordingContextProvider
import app.notebuddy.core.notes.NotesRepositoryImpl
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.Recorder
import app.notebuddy.domain.RecordingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** One live recording, shared between the UI-facing recorder and the foreground service. */
internal class RecordingSession(
    val noteUid: String,
    val audioFile: File,
    /** Where the streaming model may live, in priority order: app-private models first, sideloaded second. */
    val modelDirs: List<File>,
    val notes: NotesRepositoryImpl,
    /** Queues the finished note for the processing pipeline. */
    val onRecorded: suspend (Note) -> Unit,
)

/** Process-wide recording state; the record screen and the notification both read it. */
internal object RecorderHub {

    private val _state = MutableStateFlow(RecordingState(false, false, 0L, null, "", 0f))
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    @Volatile
    var session: RecordingSession? = null
        private set

    /** The service's audio loop, present only while a recording is actually running. */
    @Volatile
    var loop: RecordingLoop? = null

    fun open(session: RecordingSession) {
        this.session = session
        _state.value = RecordingState(
            active = true, paused = false, elapsedMs = 0L,
            noteUid = session.noteUid, partialText = "", level = 0f,
        )
    }

    fun publish(elapsedMs: Long, partial: String, level: Float, paused: Boolean) {
        val cur = _state.value
        _state.value = cur.copy(active = true, paused = paused, elapsedMs = elapsedMs, partialText = partial, level = level)
    }

    fun closed() {
        session = null
        loop = null
        _state.value = RecordingState(false, false, 0L, null, "", 0f)
    }
}

/** The UI-facing recorder: creates the note, drives the service, and reports failures as values. */
internal class PhoneRecorder(
    private val context: Context,
    private val notes: NotesRepositoryImpl,
    private val modelDirs: List<File>,
    private val onRecorded: suspend (Note) -> Unit,
    private val contextProvider: RecordingContextProvider,
) : Recorder {

    override val state: StateFlow<RecordingState> = RecorderHub.state

    override suspend fun start(): Result<String> = runCatching {
        if (RecorderHub.session != null) throw IllegalStateException("Already recording")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IllegalStateException("Microphone permission is needed to record")
        }
        val uid = "rec-" + java.lang.Long.toString(System.currentTimeMillis(), 36)
        val file = notes.audioFile(NoteOrigin.Phone, uid)
        file.parentFile?.mkdirs()
        // Snapshot time/location at start, not at stop: a fix taken later would misdescribe when this began.
        val recordingContext = buildRecordingContext()
        val note = Note(
            uid = uid,
            origin = NoteOrigin.Phone,
            createdAt = java.time.Instant.now(),
            durationMs = 0L,
            title = null,
            tags = emptyList(),
            status = NoteStatus.RECORDING,
            audioPath = file.absolutePath,
            transcript = null,
            error = null,
            recordingContext = recordingContext,
        )
        notes.upsert(note)
        RecorderHub.open(RecordingSession(uid, file, modelDirs, notes, onRecorded))
        try {
            send(RecorderService.ACTION_START)
        } catch (t: Throwable) {
            // The service never started (foreground-service restriction, permission revoked mid-flight). Leaving
            // the hub open would show a recording that is not capturing anything, so undo it and fail the note.
            RecorderHub.closed()
            notes.upsert(note.copy(status = NoteStatus.FAILED, error = t.message ?: "Could not start recording"))
            throw t
        }
        uid
    }

    override suspend fun pause(): Result<Unit> = runCatching {
        if (RecorderHub.session == null) return@runCatching
        send(RecorderService.ACTION_PAUSE)
    }

    override suspend fun resume(): Result<Unit> = runCatching {
        if (RecorderHub.session == null) return@runCatching
        send(RecorderService.ACTION_RESUME)
    }

    override suspend fun stop(): Result<Unit> = runCatching {
        if (RecorderHub.session == null) return@runCatching
        send(RecorderService.ACTION_STOP)
    }

    /**
     * Best-effort context snapshot for a phone recording. One permitted fresh fix is requested first, bounded by
     * its own timeout, then the cached or time-only context is used. A missing permission or unavailable provider
     * yields a time-only context, never a fabricated location. Never blocks the start of a recording on a network
     * lookup: the fix request has its own short timeout and the geocode runs later, off this path.
     */
    private suspend fun buildRecordingContext(): app.notebuddy.domain.RecordingContext? =
        runCatching {
            contextProvider.requestFreshFix()
            val json = contextProvider.build()
            app.notebuddy.core.store.NoteCodec.recordingContextObject(json)
        }.getOrNull()


    private fun send(action: String) {
        val i = Intent(context, RecorderService::class.java).setAction(action)
        if (action == RecorderService.ACTION_START) {
            ContextCompat.startForegroundService(context, i)
        } else {
            runCatching { context.startService(i) }
                .onFailure { Log.w(TAG, "recorder action $action not delivered", it) }
        }
    }

    private companion object {
        const val TAG = "NoteBuddyRecorder"
    }
}
