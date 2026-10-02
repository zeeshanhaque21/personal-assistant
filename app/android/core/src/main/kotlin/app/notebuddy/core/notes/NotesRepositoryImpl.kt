package app.notebuddy.core.notes

import app.notebuddy.core.record.RecorderHub
import app.notebuddy.core.record.WavWriter
import app.notebuddy.core.store.MarkdownExport
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.NotesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * In-memory index over [NoteStore]'s directory-per-note files, exposed as a StateFlow and kept in sync by
 * every mutation. The store remains the source of truth; the index just avoids re-reading on every frame.
 */
internal class NotesRepositoryImpl(
    private val store: NoteStore,
    private val scope: CoroutineScope,
    private val onDeleteOnDevice: suspend (Note) -> Unit,
    private val onReprocess: suspend (Note) -> Unit,
    private val onNoteChanged: suspend (Note) -> Unit,
    /** Re-runs only the SUGGEST stage; wired to the queue by NoteBuddyCore. */
    private val onResuggest: suspend (String, Boolean) -> Unit = { _, _ -> },
    private val speakerLibrary: app.notebuddy.core.speaker.SpeakerLibrary? = null,
) : NotesRepository {

    private val _notes = MutableStateFlow<List<Note>>(emptyList())
    override val notes: StateFlow<List<Note>> = _notes.asStateFlow()

    private val mutex = Mutex()

    /** Loads the index once at startup. */
    suspend fun load() {
        val all = store.loadAll()
        val recovered = all.map { n ->
            // A live recording is still being written; leave it alone.
            if (n.status != NoteStatus.RECORDING || RecorderHub.session?.noteUid == n.uid) {
                return@map n
            }
            // A recording that was live when the process died stays marked RECORDING on disk forever: nothing
            // else clears it, so it would never reach the queue. The WAV header is refreshed as data lands, so
            // whatever bytes exist are playable — queue them, and only fail a recording that captured nothing.
            val bytes = n.audioPath?.let { File(it).length() } ?: 0L
            val fixed = if (bytes > WavWriter.HEADER.toLong()) {
                n.copy(status = NoteStatus.QUEUED)
            } else {
                n.copy(status = NoteStatus.FAILED, error = "Recording was interrupted before any audio was captured")
            }
            store.save(fixed)
            fixed
        }.sortedByDescending { it.createdAt }
        _notes.value = recovered
    }

    override fun note(uid: String): Flow<Note?> = notes.map { list -> list.firstOrNull { it.uid == uid } }

    override fun search(query: String): Flow<List<Note>> {
        val q = query.trim().lowercase()
        return notes.map { list ->
            if (q.isEmpty()) list else list.filter { n ->
                (n.title?.lowercase()?.contains(q) == true) ||
                    (n.transcript?.text?.lowercase()?.contains(q) == true) ||
                    n.tags.any { it.lowercase().contains(q) } ||
                    (n.transcript?.speakers?.any { it.label.lowercase().contains(q) } == true)
            }
        }
    }

    override suspend fun setTitle(uid: String, title: String?): Result<Unit> = mutate(uid) {
        it.copy(title = title?.trim()?.takeIf { t -> t.isNotEmpty() }, titleIsUserEdited = !title.isNullOrBlank())
    }

    override suspend fun setTags(uid: String, tags: List<String>): Result<Unit> = mutate(uid) {
        it.copy(tags = tags.map { t -> t.trim() }.filter { t -> t.isNotEmpty() }.distinct())
    }

    override suspend fun knownSpeakers(): List<app.notebuddy.domain.SpeakerPerson> =
        withContext(Dispatchers.IO) { speakerLibrary?.people().orEmpty() }

    override suspend fun forgetPerson(id: String): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) { speakerLibrary?.forgetPerson(id) }
        // Unlink matching notes but keep their labels: forgetting a profile must not erase what was said.
        for (other in current()) {
            val t = other.transcript ?: continue
            if (t.speakers.none { it.personId == id }) continue
            upsert(other.copy(transcript = t.copy(speakers = t.speakers.map {
                if (it.personId == id) it.copy(personId = null, identity = app.notebuddy.domain.SpeakerIdentity.UNKNOWN) else it
            })))
        }
    }

    override suspend fun forgetPersonVoices(id: String): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) { speakerLibrary?.forgetVoices(id) }
    }

    override suspend fun clearSpeakerLibrary(): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) { speakerLibrary?.clear() }
        for (other in current()) {
            val t = other.transcript ?: continue
            if (t.speakers.none { it.personId != null }) continue
            upsert(other.copy(transcript = t.copy(speakers = t.speakers.map {
                if (it.personId != null) it.copy(personId = null, identity = app.notebuddy.domain.SpeakerIdentity.UNKNOWN) else it
            })))
        }
    }

    override suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit> {
        val existing = notes.value.firstOrNull { it.uid == uid }?.transcript?.speakers?.firstOrNull { it.id == speakerId }
        return identifySpeaker(uid, speakerId, existing?.personId, label)
    }

    override suspend fun identifySpeaker(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> = runCatching {
        val note = requireNote(uid)
        val transcript = note.transcript ?: error("No transcript yet")
        val speaker = transcript.speakers.firstOrNull { it.id == speakerId } ?: error("Speaker not found")
        val identified = withContext(Dispatchers.IO) {
            speakerLibrary?.confirm(speaker, sourceKey(note), personId, name)
                ?: speaker.copy(label = name.trim(), identity = app.notebuddy.domain.SpeakerIdentity.CONFIRMED)
        }
        upsert(note.copy(transcript = transcript.copy(speakers = transcript.speakers.map {
            if (it.id == speakerId) identified else it
        })))
        // A stable person's name follows their references, never unrelated per-note speaker numbers.
        if (identified.personId != null) for (other in current()) {
            val t = other.transcript ?: continue
            if (t.speakers.any { it.personId == identified.personId && it.label != identified.label }) {
                upsert(other.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.personId == identified.personId) it.copy(label = identified.label) else it
                })))
            }
        }
    }

    override suspend fun reprocess(uid: String): Result<Unit> = runCatching {
        val n = requireNote(uid)
        onReprocess(n)
    }

    override suspend fun resuggest(uid: String, remote: Boolean): Result<Unit> = runCatching {
        requireNote(uid)
        onResuggest(uid, remote)
    }

    override suspend fun delete(uid: String, alsoOnDevice: Boolean): Result<Unit> = runCatching {
        val n = requireNote(uid)
        if (alsoOnDevice) onDeleteOnDevice(n)
        withContext(Dispatchers.IO) {
            store.delete(n)
            // Deleting a note removes its voice examples but keeps the person's name and other recordings.
            speakerLibrary?.removeSource(sourceKey(n))
        }
        _notes.value = _notes.value.filter { it.uid != uid }
    }

    override suspend fun exportMarkdown(uid: String): Result<String> = runCatching {
        MarkdownExport.render(requireNote(uid))
    }

    /** Replaces the note in the index and persists it. Used by the queue and sync. */
    suspend fun upsert(note: Note) {
        mutex.withLock {
            store.save(note)
            val next = _notes.value.toMutableList()
            val i = next.indexOfFirst { it.uid == note.uid }
            if (i >= 0) next[i] = note else next += note
            next.sortByDescending { it.createdAt }
            _notes.value = next
        }
    }

    suspend fun find(uid: String): Note? = _notes.value.firstOrNull { it.uid == uid }

    /** Absolute path of the note's WAV, whether or not it exists yet. Used by in-app recording. */
    fun audioFile(origin: NoteOrigin, uid: String): File = store.audioFile(origin, uid)

    fun current(): List<Note> = _notes.value

    private suspend fun requireNote(uid: String): Note =
        find(uid) ?: throw IllegalArgumentException("note $uid not found")

    /** Stable per-recording key for a note's voice examples; two notes never share one. */
    private fun sourceKey(note: Note): String =
        "${app.notebuddy.core.store.NoteCodec.originKey(note.origin)}:${note.uid}"

    private suspend fun mutate(uid: String, block: (Note) -> Note): Result<Unit> = runCatching {
        val updated = block(requireNote(uid))
        upsert(updated)
        onNoteChanged(updated)
    }
}
