package app.amarnote.core.notes

import app.amarnote.core.store.MarkdownExport
import app.amarnote.core.store.NoteStore
import app.amarnote.domain.Note
import app.amarnote.domain.NotesRepository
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
) : NotesRepository {

    private val _notes = MutableStateFlow<List<Note>>(emptyList())
    override val notes: StateFlow<List<Note>> = _notes.asStateFlow()

    private val mutex = Mutex()

    /** Loads the index once at startup. */
    suspend fun load() {
        val all = store.loadAll().sortedByDescending { it.createdAt }
        _notes.value = all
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
        it.copy(title = title?.trim()?.takeIf { t -> t.isNotEmpty() })
    }

    override suspend fun setTags(uid: String, tags: List<String>): Result<Unit> = mutate(uid) {
        it.copy(tags = tags.map { t -> t.trim() }.filter { t -> t.isNotEmpty() }.distinct())
    }

    override suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit> = mutate(uid) { n ->
        val t = n.transcript ?: return@mutate n
        val clean = label.trim().ifEmpty { "Speaker ${speakerId + 1}" }
        n.copy(transcript = t.copy(speakers = t.speakers.map { s -> if (s.id == speakerId) s.copy(label = clean) else s }))
    }

    override suspend fun reprocess(uid: String): Result<Unit> = runCatching {
        val n = requireNote(uid)
        onReprocess(n)
    }

    override suspend fun delete(uid: String, alsoOnDevice: Boolean): Result<Unit> = runCatching {
        val n = requireNote(uid)
        if (alsoOnDevice) onDeleteOnDevice(n)
        withContext(Dispatchers.IO) { store.delete(n) }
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

    fun current(): List<Note> = _notes.value

    private suspend fun requireNote(uid: String): Note =
        find(uid) ?: throw IllegalArgumentException("note $uid not found")

    private suspend fun mutate(uid: String, block: (Note) -> Note): Result<Unit> = runCatching {
        val updated = block(requireNote(uid))
        upsert(updated)
        onNoteChanged(updated)
    }
}
