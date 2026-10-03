package app.notebuddy.core.notes

import app.notebuddy.core.record.RecorderHub
import app.notebuddy.core.record.WavWriter
import app.notebuddy.core.store.MarkdownExport
import app.notebuddy.core.store.NoteCodec
import app.notebuddy.core.store.NoteStore
import app.notebuddy.core.util.sha256Hex
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.NotesRepository
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.Transcript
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
    /**
     * Recomputes one speaker's voiceprint from finalized audio at explicit consent. Default uses the real
     * on-device extractor + pinned model; a test seam injects a deterministic fixture. Returns null when no valid
     * embedding can be produced, so callers degrade honestly rather than claiming a remembered voice.
     */
    private val voiceRecompute: (suspend (audio: File, model: File?, transcript: Transcript, speakerId: Int) -> Speaker?)? = null,
    /** The pinned speaker model file, or null when it is not downloaded. */
    private val voiceModelFile: () -> File? = { null },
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
        // Identity must be backed by actual library evidence: a note that claims a remembered voice but whose
        // person no longer has any stored example is re-derived honestly rather than rendering a stale claim.
        reconcileIdentities()
    }

    /**
     * Downgrades any speaker that claims [SpeakerIdentity.CONFIRMED] but whose person has no stored example
     * (library cleared elsewhere, legacy note, or evidence removed) to a per-note [SpeakerIdentity.LABELED].
     * Never invents a remembered voice and never re-enrolls.
     */
    private suspend fun reconcileIdentities() {
        val lib = speakerLibrary ?: return
        val backed = lib.people().filter { it.exampleCount > 0 }.map { it.id }.toSet()
        for (n in current()) {
            val t = n.transcript ?: continue
            if (t.speakers.none { it.identity == SpeakerIdentity.CONFIRMED && (it.personId == null || it.personId !in backed) }) continue
            upsert(n.copy(transcript = t.copy(speakers = t.speakers.map {
                if (it.identity == SpeakerIdentity.CONFIRMED && (it.personId == null || it.personId !in backed))
                    it.copy(identity = SpeakerIdentity.LABELED) else it
            })))
        }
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
        mutex.withLock {
            withContext(Dispatchers.IO) { speakerLibrary?.forgetPerson(id) }
            // Unlink matching notes but keep their labels: forgetting a profile must not erase what was said.
            for (other in _notes.value) {
                val t = other.transcript ?: continue
                if (t.speakers.none { it.personId == id }) continue
                save(other.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.personId == id) it.copy(personId = null, identity = SpeakerIdentity.UNKNOWN) else it
                })))
            }
        }
    }

    override suspend fun forgetPersonVoices(id: String): Result<Unit> = runCatching {
        mutex.withLock {
            withContext(Dispatchers.IO) { speakerLibrary?.forgetVoices(id) }
            // Revoke the remembered-voice claim while keeping the person's name as a per-note label: after this
            // the speaker is no longer backed by any stored example, so it must not report a remembered voice.
            for (other in _notes.value) {
                val t = other.transcript ?: continue
                if (t.speakers.none { it.personId == id && it.identity == SpeakerIdentity.CONFIRMED }) continue
                save(other.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.personId == id) it.copy(identity = SpeakerIdentity.LABELED) else it
                })))
            }
        }
    }

    override suspend fun clearSpeakerLibrary(): Result<Unit> = runCatching {
        mutex.withLock {
            withContext(Dispatchers.IO) { speakerLibrary?.clear() }
            for (other in _notes.value) {
                val t = other.transcript ?: continue
                if (t.speakers.none { it.personId != null }) continue
                save(other.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.personId != null) it.copy(personId = null, identity = SpeakerIdentity.UNKNOWN) else it
                })))
            }
        }
    }

    override suspend fun renameSpeaker(uid: String, speakerId: Int, label: String): Result<Unit> {
        val existing = notes.value.firstOrNull { it.uid == uid }?.transcript?.speakers?.firstOrNull { it.id == speakerId }
        return identifySpeaker(uid, speakerId, existing?.personId, label)
    }

    /**
     * Names a speaker for this note only. It never writes a voice example, so a plain rename (or a declined
     * match) can never train the library or promote a provisional match.
     */
    override suspend fun identifySpeaker(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> = runCatching {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Enter a name" }
        mutex.withLock {
            // Re-read under the lock so a concurrent delete is never resurrected by a rename.
            val note = _notes.value.firstOrNull { it.uid == uid } ?: error("note $uid not found")
            val transcript = note.transcript ?: error("No transcript yet")
            val speaker = transcript.speakers.firstOrNull { it.id == speakerId } ?: error("Speaker not found")
            // Keep an existing CONFIRMED remembered-voice identity only if the same person is retained; a rename
            // to a new per-note label downgrades to LABELED so it does not claim a voice it never stored.
            val linked: String? = personId ?: speaker.personId
            val wasRemembered = speaker.identity == SpeakerIdentity.CONFIRMED && linked == speaker.personId
            val relabeled = speaker.copy(
                label = clean,
                personId = linked,
                identity = if (wasRemembered) SpeakerIdentity.CONFIRMED else SpeakerIdentity.LABELED,
            )
            save(note.copy(transcript = transcript.copy(speakers = transcript.speakers.map {
                if (it.id == speakerId) relabeled else it
            })))
            if (linked != null) for (other in _notes.value) {
                if (other.uid == uid) continue
                val t = other.transcript ?: continue
                if (t.speakers.any { it.personId == linked && it.label != clean }) {
                    save(other.copy(transcript = t.copy(speakers = t.speakers.map {
                        if (it.personId == linked) it.copy(label = clean) else it
                    })))
                }
            }
        }
    }

    /**
     * The only enrollment path. Requires an explicit user request to remember this voice. Writes one example
     * keyed by a hash of the validated audio content, so the same recording re-imported under a different uid
     * does not count as independent evidence. With no usable embedding the name is applied as a per-note label
     * only and no person/recognized-voice claim is made.
     */
    override suspend fun rememberSpeakerVoice(uid: String, speakerId: Int, personId: String?, name: String): Result<Unit> = runCatching {
        val captured = requireNote(uid)
        val transcript = captured.transcript ?: error("No transcript yet")
        val speaker = transcript.speakers.firstOrNull { it.id == speakerId } ?: error("Speaker not found")
        // Snapshot the library revision BEFORE any suspension so a forget/clear that lands during recompute is
        // detected and vetoes this consent rather than having its revocation silently undone by the enrollment.
        val capturedRevision = speakerLibrary?.revision() ?: 0L
        // Expensive extraction and audio hashing run OUTSIDE the repository lock, so a slow native model or a
        // large WAV never serializes deletion or other mutations behind it. Only the atomic commit below takes it.
        val use = withContext(Dispatchers.IO) {
            if (app.notebuddy.core.speaker.SpeakerLibrary.valid(speaker.voiceEmbedding) && !speaker.embeddingModel.isNullOrBlank()) {
                speaker
            } else {
                recomputeVoice(captured, transcript, speakerId) ?: speaker
            }
        }
        val contentHash = withContext(Dispatchers.IO) { noteContentHash(captured) }
        commitSpeakerConsent(captured, speakerId, speaker, use, contentHash, personId, name, capturedRevision)
    }

    /** Raised when consent cannot commit because the note was deleted or changed while consent was in flight. */
    class NoteGoneDuringConsentException(uid: String) :
        IllegalStateException("note $uid was deleted or changed before this consent could be applied")

    /**
     * Atomic consent commit. Re-reads the note under the repository lock after every suspension, then in one
     * critical section: (1) aborts if the note was deleted, replaced, or its target speaker changed while
     * consent was in flight - a completed delete or forget always wins and is never resurrected; (2) enrolls
     * the voiceprint (library mutation happens here, never for a note that no longer exists); (3) merges only
     * the identity change into the *latest* note object, preserving any concurrent title/text/review edit;
     * (4) persists and republishes the index. Holding the lock bounds nothing but this cheap work, and delete
     * takes the same lock, so lookup-plus-write is atomic relative to deletion rather than a TOCTOU null check.
     */
    private suspend fun commitSpeakerConsent(
        captured: Note,
        speakerId: Int,
        capturedSpeaker: Speaker,
        use: Speaker,
        contentHash: String?,
        personId: String?,
        name: String,
        capturedRevision: Long,
    ): Unit = mutex.withLock {
        val latest = _notes.value.firstOrNull { it.uid == captured.uid }
            ?: throw NoteGoneDuringConsentException(captured.uid) // deleted during recompute: never resurrect
        // The recording itself must be unchanged since capture: a different finalized audio, or a note that no
        // longer carries this speaker, invalidates the recomputed voiceprint/consent.
        if (latest.audioPath != captured.audioPath || latest.status != captured.status) {
            throw NoteGoneDuringConsentException(captured.uid)
        }
        val latestTranscript = latest.transcript ?: throw NoteGoneDuringConsentException(captured.uid)
        if (latestTranscript.speakers.none { it.id == speakerId }) throw NoteGoneDuringConsentException(captured.uid)
        // A forget/clear that landed while consent was in flight must win: never re-insert the evidence it revoked.
        if ((speakerLibrary?.revision() ?: 0L) != capturedRevision) throw NoteGoneDuringConsentException(captured.uid)
        val result = requireNotNull(speakerLibrary) {
            "Voice library is not available on this build"
        }.enroll(use, sourceKey(latest), contentHash, use.embeddingModel, personId ?: capturedSpeaker.personId, name)
        val identified = result.speaker
        // Merge identity in place on the latest transcript so concurrent edits to text/title are preserved.
        val merged = latest.copy(transcript = latestTranscript.copy(speakers = latestTranscript.speakers.map {
            if (it.id == speakerId) identified else it
        }))
        save(merged)
        // Propagate the settled name to other notes of the same person, still under the lock.
        if (identified.personId != null) {
            val others = _notes.value.filter { it.uid != merged.uid && it.transcript != null }.mapNotNull { other ->
                val t = other.transcript ?: return@mapNotNull null
                if (t.speakers.none { it.personId == identified.personId && it.label != identified.label }) return@mapNotNull null
                other to other.copy(transcript = t.copy(speakers = t.speakers.map {
                    if (it.personId == identified.personId) it.copy(label = identified.label) else it
                }))
            }
            for ((_, updated) in others) save(updated)
        }
    }

    /** Persists and republishes a note without taking the lock; every caller must already hold [mutex]. */
    private suspend fun save(note: Note) {
        store.save(note)
        val next = _notes.value.toMutableList()
        val i = next.indexOfFirst { it.uid == note.uid }
        if (i >= 0) next[i] = note else next += note
        next.sortByDescending { it.createdAt }
        _notes.value = next
    }

    /**
     * Recomputes one speaker's voiceprint from the note's audio using the on-device extractor. Returns null when
     * the model is unavailable, the audio is missing, or the extractor cannot produce a valid embedding, so the
     * caller degrades honestly to a label instead of claiming a remembered voice. Runs the extractor on the
     * whole transcript and picks only the requested speaker, mirroring the pipeline (this is the real seam).
     */
    private suspend fun recomputeVoice(note: Note, transcript: Transcript, speakerId: Int): Speaker? {
        val audio = note.audioPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 } ?: return null
        val model = voiceModelFile()
        val recompute = voiceRecompute
        return runCatching {
            if (recompute != null) recompute(audio, model, transcript, speakerId)
            else defaultVoiceRecompute(audio, model, transcript, speakerId)
        }.getOrNull()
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
        // Deleting must be atomic relative to an in-flight consent commit: taking the same lock means a consent
        // that already passed the note-existence check cannot slip an enroll/persist in after the delete lands.
        mutex.withLock {
            withContext(Dispatchers.IO) {
                store.delete(n)
                // Deleting a note removes its voice examples but keeps the person's name and other recordings.
                speakerLibrary?.removeSource(sourceKey(n))
            }
            _notes.value = _notes.value.filter { it.uid != uid }
        }
    }

    override suspend fun exportMarkdown(uid: String): Result<String> = runCatching {
        MarkdownExport.render(requireNote(uid))
    }

    /** Replaces the note in the index and persists it. Used by the queue and sync. */
    suspend fun upsert(note: Note) {
        mutex.withLock { save(note) }
    }

    suspend fun find(uid: String): Note? = _notes.value.firstOrNull { it.uid == uid }

    /** Absolute path of the note's WAV, whether or not it exists yet. Used by in-app recording. */
    fun audioFile(origin: NoteOrigin, uid: String): File = store.audioFile(origin, uid)

    fun current(): List<Note> = _notes.value

    private suspend fun requireNote(uid: String): Note =
        find(uid) ?: throw IllegalArgumentException("note $uid not found")

    /** Stable per-recording key for a note's voice examples; two notes never share one. */
    private fun sourceKey(note: Note): String =
        "${NoteCodec.originKey(note.origin)}:${note.uid}"

    /**
     * Content hash of the note's audio bytes, used to decide example independence. Returns null when there is no
     * readable, non-empty audio file, so callers degrade to label-only rather than counting a uid as evidence.
     * Hashes in a bounded stream so a long note never loads the whole WAV into memory; caller runs it on IO.
     */
    private fun noteContentHash(note: Note): String? {
        val audio = note.audioPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 } ?: return null
        return runCatching { sha256Hex(audio) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private suspend fun mutate(uid: String, block: (Note) -> Note): Result<Unit> = runCatching {
        val updated = block(requireNote(uid))
        upsert(updated)
        onNoteChanged(updated)
    }

    companion object {
        /**
         * Production recompute: runs the real on-device [app.notebuddy.core.speaker.SpeakerVoices] extractor,
         * which validates silence/short/overlap, the pinned model size + SHA256, and embedding finiteness, and
         * targets only [speakerId]. Returns null when no valid embedding is produced.
         */
        internal fun defaultVoiceRecompute(
            audio: File,
            model: File?,
            transcript: Transcript,
            speakerId: Int,
        ): Speaker? {
            val modelFile = model?.takeIf { it.isFile } ?: return null
            return runCatching {
                val extracted = app.notebuddy.core.speaker.SpeakerVoices().extract(audio, modelFile, transcript)
                extracted.speakers.firstOrNull { it.id == speakerId }
                    ?.takeIf {
                        app.notebuddy.core.speaker.SpeakerLibrary.valid(it.voiceEmbedding) &&
                            !it.embeddingModel.isNullOrBlank()
                    }
            }.getOrNull()
        }
    }
}
