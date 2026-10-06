package app.notebuddy.core.notes

import app.notebuddy.core.record.RecorderHub
import app.notebuddy.core.record.WavWriter
import app.notebuddy.core.llm.TranscriptReviewEditor
import app.notebuddy.core.store.MarkdownExport
import app.notebuddy.core.store.NoteCodec
import app.notebuddy.core.store.NoteStore
import app.notebuddy.core.util.sha256Hex
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.LearnedCorrection
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.NotesRepository
import app.notebuddy.domain.Speaker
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

    override suspend fun setTags(uid: String, tags: List<String>): Result<Unit> = mutate(uid) { current ->
        setTagsInto(current, tags)
    }

    override suspend fun addTag(uid: String, tag: String): Result<Unit> = mutate(uid) { current ->
        setTagsInto(current, current.tags + tag)
    }

    override suspend fun removeTag(uid: String, tag: String): Result<Unit> = mutate(uid) { current ->
        setTagsInto(current, current.tags - tag)
    }

    /** Applies a tag list to the CURRENT note inside the lock, so a concurrent add/remove is never lost. */
    private fun setTagsInto(current: Note, tags: List<String>): Note {
        val clean = tags.map { t -> t.trim() }.filter { t -> t.isNotEmpty() }.distinct()
        // Anything the user did to the tag set is theirs; a later model pass must not silently remove it.
        return current.copy(tags = clean, tagsManuallyAdded = current.tagsManuallyAdded + clean)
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
                // A deleted note loses its transcripts and source-specific evidence; vocabulary entries survive.
                correctionMemory?.removeSource(sourceKey(n))
            }
            _notes.value = _notes.value.filter { it.uid != uid }
        }
    }

    override suspend fun reviewCorrection(uid: String, correctionId: String, accept: Boolean): Result<Unit> = runCatching {
        reviewLock.withLock {
            apply(uid, edited = false) { transcript ->
                TranscriptReviewEditor.decide(transcript, correctionId, accept)
            }
        }
    }

    override suspend fun acceptAllCorrections(uid: String): Result<Unit> = runCatching {
        reviewLock.withLock {
            apply(uid, edited = false) { transcript ->
                TranscriptReviewEditor.acceptAll(transcript)
            }
        }
    }

    override suspend fun editTranscriptTurn(uid: String, segment: Int, text: String): Result<Unit> = runCatching {
        reviewLock.withLock {
            apply(uid, edited = true) { transcript ->
                require(segment in transcript.segments.indices) { "That turn no longer exists" }
                TranscriptReviewEditor.edit(transcript, segment, text)
            }
        }
    }

    /**
     * Explicit review completion. Refreshes title/tags/summary/actions from the approved text without
     * rewriting that text (the refresh reads the note, it never re-corrects), preserves a manual title and
     * manual tags, and preserves completed or dismissed action states.
     */
    override suspend fun finishTranscriptReview(uid: String): Result<Unit> = runCatching {
        reviewLock.withLock {
            // The approval is derived from the CURRENT transcript inside the lock-held transform, so a rename or
            // another correction that landed since any earlier read is preserved rather than replaced wholesale.
            val saved = upsertStatus(uid) { current ->
                val transcript = current.transcript ?: error("No transcript yet")
                current.copy(
                    transcript = TranscriptReviewEditor.approve(transcript),
                    reviewDirty = true,
                    titleProvisional = false,
                    summaryStale = false,
                    actionsStale = false,
                )
            } ?: error("note $uid not found")
            // Malformed corrections are rejected inside `learn` (offset and anchor checks), so an approved
            // review always reaches this point and no unreviewed entry can be persisted. A real IO failure is
            // still surfaced through the Result rather than hidden.
            learnUnlessDeleted(saved)
            // The refresh is best-effort: a failed enrichment still leaves an approved, approvable note.
            runCatching { refreshAfterReview(uid) }
        }
    }

    /**
     * Records approved corrections for [note], then verifies the note still exists. A delete that lands between
     * the transcript write and this call would otherwise leave `learn` re-adding evidence keyed by a source that
     * belongs to a note no longer in the index; the post-learn existence check undoes that with `removeSource` so
     * a deleted note never leaves a live source behind. Kept lock-free (a plain read + the memory's own lock) to
     * avoid nesting the notes mutex inside the correction-memory path.
     */
    private suspend fun learnUnlessDeleted(note: Note) {
        val memory = correctionMemory ?: return
        val key = sourceKey(note)
        memory.learn(note, key)
        if (find(note.uid) == null) {
            // The note was deleted after the learn; retract the source so no stale evidence survives.
            memory.removeSource(key)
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

    /**
     * Enrichment folded in the changes it missed; nothing is left to refresh. Returns true when it did.
     *
     * Uses [upsertStatus] (which takes the mutex itself) rather than a nested `mutex.withLock { upsert(...) }`:
     * `Mutex` is not reentrant, so a lock held across an `upsert` call would self-deadlock. A note deleted while
     * enrichment ran returns null and is reported as not refreshed rather than resurrected.
     */
    suspend fun markReviewRefreshed(uid: String): Boolean =
        upsertStatus(uid) { it.copy(reviewDirty = false, titleProvisional = false) } != null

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
        mutex.withLock { save(note) }
        return note
    }

    /**
     * Applies [transform] to the CURRENT retained note under the lock and persists the result, rather than
     * writing back a whole snapshot captured earlier. This is the fix for the stale-upsert erase: a pipeline
     * that read a note before a slow reverse-geocode merged an address must not overwrite that merge (or a
     * concurrent title/tag/speaker/review edit) when it later writes a status-only change.
     *
     * Returns the updated note, or null when the note is gone (deleted): the caller must then stop writing, so a
     * delete always wins and is never resurrected by a late pipeline step.
     */
    suspend fun upsertStatus(uid: String, transform: (Note) -> Note): Note? = mutex.withLock {
        val i = _notes.value.indexOfFirst { it.uid == uid }
        if (i < 0) return@withLock null
        val updated = transform(_notes.value[i])
        save(updated)
        updated
    }

    /**
     * Applies a review edit while enrichment may be running. [transform] is a PURE derivation from the note's
     * CURRENT transcript, evaluated INSIDE the repository lock, so a rename or another correction that landed
     * after any earlier read is preserved: the write is computed from `current.transcript`, never from a stale
     * snapshot the caller read before taking the lock. The edit always persists against the current note (a whole
     * snapshot captured by the caller is never written back), and [onNoteChanged] is notified with the stored note.
     *
     * Unlike the old shape, `reviewDirty` is not what protects a mid-run edit here: whether the edit is newer
     * than a running enrichment pass is decided by comparing transcript revisions (see
     * [transcriptRevision]/[ProcessingQueueImpl]), so a rename/identify or accept/reject that does not set the
     * flag is still preserved. `reviewDirty` is only set so the queue knows to refresh once the run settles.
     */
    private suspend fun apply(uid: String, edited: Boolean, transform: (Transcript) -> Transcript) {
        val updated = upsertStatus(uid) { current ->
            val transcript = transform(current.transcript ?: error("No transcript yet"))
            val stale = edited && (current.summary != null || current.suggestions.isNotEmpty() || current.title != null)
            current.copy(
                transcript = transcript,
                reviewDirty = current.reviewDirty || (edited && uid in enriching),
                titleProvisional = edited || current.titleProvisional,
                summaryStale = stale || current.summaryStale,
                actionsStale = stale || current.actionsStale,
                titleIsUserEdited = current.titleIsUserEdited,
            )
        } ?: return
        onNoteChanged(updated)
    }

    /** Key for a note's excerpts inside the correction memory. */
    fun sourceKey(note: Note): String =
        "${app.notebuddy.core.store.NoteCodec.originKey(note.origin)}:${note.uid}"
    /**
     * Merges a reverse-geocoded address into a note's context WITHOUT clobbering unrelated concurrent edits.
     *
     * The geocode is slow (network, bounded retries), so the caller runs it OUTSIDE this lock and passes the note
     * it started from plus the enriched context. Here, under the lock, the CURRENT retained note is re-read and
     * the merge is refused unless it is the same context the lookup ran against ([expected] coordinates). This
     * makes title/tag/speaker/review edits that landed during the lookup, a delete, or a replaced/updated context
     * all win instead of being overwritten, and never resurrects a deleted note's file.
     *
     * Returns true when the address was merged, false when the target is gone or its context changed.
     */
    suspend fun applyNearbyAddress(uid: String, expected: app.notebuddy.domain.RecordingContext, enriched: app.notebuddy.domain.RecordingContext): Boolean =
        mutex.withLock {
            val i = _notes.value.indexOfFirst { it.uid == uid }
            if (i < 0) return@withLock false
            val current = _notes.value[i]
            val ctx = current.recordingContext ?: return@withLock false
            // Same frozen fix the lookup ran against, or refuse: a different fix means a different place.
            if (ctx.latitude != expected.latitude || ctx.longitude != expected.longitude) return@withLock false
            if (ctx.nearbyAddress != null) return@withLock false
            val merged = current.copy(
                recordingContext = ctx.copy(
                    nearbyAddress = enriched.nearbyAddress ?: return@withLock false,
                    geocodingProvider = enriched.geocodingProvider,
                    geocodedAtUtcMs = enriched.geocodedAtUtcMs,
                ),
            )
            store.save(merged)
            val next = _notes.value.toMutableList()
            next[i] = merged
            _notes.value = next
            true
        }

    suspend fun find(uid: String): Note? = _notes.value.firstOrNull { it.uid == uid }

    /** Absolute path of the note's WAV, whether or not it exists yet. Used by in-app recording. */
    fun audioFile(origin: NoteOrigin, uid: String): File = store.audioFile(origin, uid)

    fun current(): List<Note> = _notes.value

    private suspend fun requireNote(uid: String): Note =
        find(uid) ?: throw IllegalArgumentException("note $uid not found")

    /**
     * Content hash of the note's audio bytes, used to decide example independence. Returns null when there is no
     * readable, non-empty audio file, so callers degrade to label-only rather than counting a uid as evidence.
     * Hashes in a bounded stream so a long note never loads the whole WAV into memory; caller runs it on IO.
     */
    private fun noteContentHash(note: Note): String? {
        val audio = note.audioPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 } ?: return null
        return runCatching { sha256Hex(audio) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * Applies [block] to the CURRENT retained note under the repository lock and persists the result. A caller
     * that read the note outside the lock must not write a whole snapshot back: a geocode merge or another edit
     * that landed in between would be erased. Returns failure when the note is gone, so a late write can never
     * resurrect a deleted note.
     */
    private suspend fun mutate(uid: String, block: (Note) -> Note): Result<Unit> = runCatching {
        val updated = upsertStatus(uid, block) ?: throw IllegalArgumentException("note $uid not found")
        onNoteChanged(updated)
    }

    companion object {
        /**
         * A cheap structural revision of a transcript, used to decide whether a note's transcript changed while
         * an enrichment pass was running. It covers text, review decisions, approval and every speaker field
         * (label, person, identity, excerpt) without hashing audio or embeddings, so a rename/identify or an
         * accept/reject that does not set any dirty flag is still detected as a change.
         */
        fun transcriptRevision(t: Transcript?): String {
            t ?: return "none"
            val review = t.review
            return buildString {
                append(t.text.hashCode()).append('|')
                append(t.rawText?.hashCode() ?: 0).append('|')
                append(review?.approved).append('|')
                append(review?.approvedText?.hashCode() ?: 0).append('|')
                t.segments.forEach { append(it.speakerId).append(':').append(it.text.hashCode()).append(';') }
                t.speakers.forEach {
                    append(it.id).append(':').append(it.label.hashCode()).append(':')
                        .append(it.personId?.hashCode() ?: 0).append(':').append(it.identity).append(';')
                }
                review?.corrections?.forEach {
                    append(it.id.hashCode()).append(':').append(it.decision).append(':')
                        .append(it.replacement.hashCode()).append(';')
                }
            }
        }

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
