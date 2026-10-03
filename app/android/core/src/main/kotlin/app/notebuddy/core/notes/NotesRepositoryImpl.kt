package app.notebuddy.core.notes

import app.notebuddy.core.record.RecorderHub
import app.notebuddy.core.record.WavWriter
import app.notebuddy.core.llm.TranscriptReviewEditor
import app.notebuddy.core.store.MarkdownExport
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.LearnedCorrection
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.NotesRepository
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.TranscriptReview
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
    private val correctionMemory: app.notebuddy.core.llm.CorrectionMemory? = null,
) : NotesRepository {

    private val _notes = MutableStateFlow<List<Note>>(emptyList())
    override val notes: StateFlow<List<Note>> = _notes.asStateFlow()

    private val mutex = Mutex()
    /** One serialized transition at a time for review edits and refreshes (see README on the race). */
    private val reviewLock = Mutex()
    /** Note uids whose enrichment is currently running, so edits are not overwritten mid-flight. */
    private val enriching = mutableSetOf<String>()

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
        val clean = tags.map { t -> t.trim() }.filter { t -> t.isNotEmpty() }.distinct()
        // Anything the user did to the tag set is theirs; a later model pass must not silently remove it.
        it.copy(tags = clean, tagsManuallyAdded = it.tagsManuallyAdded + clean)
    }

    override suspend fun addTag(uid: String, tag: String): Result<Unit> = setTags(uid, find(uid)?.tags.orEmpty() + tag)

    override suspend fun removeTag(uid: String, tag: String): Result<Unit> = setTags(uid, find(uid)?.tags.orEmpty() - tag)

    override suspend fun knownSpeakers(): List<app.notebuddy.domain.SpeakerPerson> =
        withContext(Dispatchers.IO) { speakerLibrary?.people().orEmpty() }

    override suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit> {
        val existing = notes.value.firstOrNull { it.uid == uid }?.transcript?.speakers?.firstOrNull { it.id == speakerId }
        return identifySpeaker(uid, speakerId, existing?.personId, label)
    }

    override suspend fun identifySpeaker(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> = runCatching {
        val note = requireNote(uid)
        val transcript = note.transcript ?: error("No transcript yet")
        val speaker = transcript.speakers.firstOrNull { it.id == speakerId } ?: error("Speaker not found")
        val identified = withContext(Dispatchers.IO) {
            speakerLibrary?.confirm(speaker, "${app.notebuddy.core.store.NoteCodec.originKey(note.origin)}:${note.uid}", personId, name)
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
        withContext(Dispatchers.IO) { store.delete(n) }
        _notes.value = _notes.value.filter { it.uid != uid }
        // A deleted note loses its transcripts and source-specific evidence; vocabulary entries survive.
        correctionMemory?.removeSource(sourceKey(n))
    }

    override suspend fun reviewCorrection(uid: String, correctionId: String, accept: Boolean): Result<Unit> = runCatching {
        reviewLock.withLock {
            val note = requireNote(uid)
            val transcript = note.transcript ?: error("No transcript yet")
            apply(note, TranscriptReviewEditor.decide(transcript, correctionId, accept), edited = false)
        }
    }

    override suspend fun acceptAllCorrections(uid: String): Result<Unit> = runCatching {
        reviewLock.withLock {
            val note = requireNote(uid)
            val transcript = note.transcript ?: error("No transcript yet")
            apply(note, TranscriptReviewEditor.acceptAll(transcript), edited = false)
        }
    }

    override suspend fun editTranscriptTurn(uid: String, segment: Int, text: String): Result<Unit> = runCatching {
        reviewLock.withLock {
            val note = requireNote(uid)
            val transcript = note.transcript ?: error("No transcript yet")
            require(segment in transcript.segments.indices) { "That turn no longer exists" }
            apply(note, TranscriptReviewEditor.edit(transcript, segment, text), edited = true)
        }
    }

    /**
     * Explicit review completion. Refreshes title/tags/summary/actions from the approved text without
     * rewriting that text (the refresh reads the note, it never re-corrects), preserves a manual title and
     * manual tags, and preserves completed or dismissed action states.
     */
    override suspend fun finishTranscriptReview(uid: String): Result<Unit> = runCatching {
        reviewLock.withLock {
            val note = requireNote(uid)
            val transcript = note.transcript ?: error("No transcript yet")
            val approved = TranscriptReviewEditor.approve(transcript)
            val saved = upsert(note.copy(transcript = approved, reviewDirty = true))
            // Malformed corrections are rejected inside `learn` (offset and anchor checks), so an approved
            // review always reaches this point and no unreviewed entry can be persisted. A real IO failure is
            // still surfaced through the Result rather than hidden.
            correctionMemory?.learn(saved, sourceKey(saved))
            // The refresh is best-effort: a failed enrichment still leaves an approved, approvable note.
            runCatching { refreshAfterReview(uid) }
        }
    }

    override suspend fun learnedCorrections(): List<LearnedCorrection> =
        withContext(Dispatchers.IO) { correctionMemory?.entries().orEmpty() }

    override suspend fun forgetCorrection(id: String): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) { correctionMemory?.forget(id) }
    }

    override suspend fun editLearnedCorrection(id: String, replacement: String): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) { correctionMemory?.edit(id, replacement) }
    }

    /** Called by the queue: enrichment for [uid] is running, so review edits must not be clobbered. */
    suspend fun beginEnrichment(uid: String) = mutex.withLock { enriching.add(uid) }
    suspend fun endEnrichment(uid: String) = mutex.withLock { enriching.remove(uid) }
    suspend fun isEnriching(uid: String): Boolean = mutex.withLock { uid in enriching }

    /** Enrichment folded in the changes it missed; nothing is left to refresh. Returns true when it did. */
    suspend fun markReviewRefreshed(uid: String): Boolean = mutex.withLock {
        val note = find(uid) ?: return@withLock false
        upsert(note.copy(reviewDirty = false, titleProvisional = false))
        true
    }

    /**
     * Marks a note as read in the review accounting only. Deliberately does not touch review state: opening a
     * note is not approval and must never mark it reviewed.
     */
    suspend fun openNote(uid: String) {
        find(uid) ?: return
    }

    /**
     * Re-runs SUGGEST on the approved text and folds the result back without touching transcript wording.
     * Used by Finish review; exposed so the queue can reuse the exact same refresh path.
     */
    private suspend fun refreshAfterReview(uid: String) {
        onResuggest(uid, false)
    }

    override suspend fun exportMarkdown(uid: String): Result<String> = runCatching {
        MarkdownExport.render(requireNote(uid))
    }

    /** Replaces the note in the index and persists it. Used by the queue and sync. Returns the stored note. */
    suspend fun upsert(note: Note): Note {
        mutex.withLock {
            store.save(note)
            val next = _notes.value.toMutableList()
            val i = next.indexOfFirst { it.uid == note.uid }
            if (i >= 0) next[i] = note else next += note
            next.sortByDescending { it.createdAt }
            _notes.value = next
        }
        return note
    }

    /**
     * Applies a review edit while enrichment may be running. The edit always persists; if enrichment is
     * in flight it only marks the note dirty instead of racing a refresh, and the queue picks the change up
     * after it settles (see [ProcessingQueueImpl]).
     */
    private suspend fun apply(note: Note, transcript: Transcript, edited: Boolean) {
        val stale = edited && (note.summary != null || note.suggestions.isNotEmpty() || note.title != null)
        val updated = note.copy(
            transcript = transcript,
            reviewDirty = note.reviewDirty || (edited && isEnriching(note.uid)),
            titleProvisional = edited || note.titleProvisional,
            summaryStale = stale || note.summaryStale,
            actionsStale = stale || note.actionsStale,
            titleIsUserEdited = note.titleIsUserEdited,
        )
        upsert(updated)
        onNoteChanged(updated)
    }

    /** Key for a note's excerpts inside the correction memory. */
    fun sourceKey(note: Note): String =
        "${app.notebuddy.core.store.NoteCodec.originKey(note.origin)}:${note.uid}"

    suspend fun find(uid: String): Note? = _notes.value.firstOrNull { it.uid == uid }

    /** Absolute path of the note's WAV, whether or not it exists yet. Used by in-app recording. */
    fun audioFile(origin: NoteOrigin, uid: String): File = store.audioFile(origin, uid)

    fun current(): List<Note> = _notes.value

    private suspend fun requireNote(uid: String): Note =
        find(uid) ?: throw IllegalArgumentException("note $uid not found")

    private suspend fun mutate(uid: String, block: (Note) -> Note): Result<Unit> = runCatching {
        val updated = block(requireNote(uid))
        upsert(updated)
        onNoteChanged(updated)
    }
}
