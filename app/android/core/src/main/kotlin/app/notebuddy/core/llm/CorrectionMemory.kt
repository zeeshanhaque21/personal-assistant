package app.notebuddy.core.llm

import app.notebuddy.core.util.Journal
import app.notebuddy.core.util.readText
import app.notebuddy.core.util.strictIntOrNull
import app.notebuddy.core.util.strictString
import app.notebuddy.core.util.writeTextAtomic
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.LearnedCorrection
import app.notebuddy.domain.Note
import app.notebuddy.domain.SpeakerIdentity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Approved wording kept as contextual hints, never as replacement rules. No audio or voiceprints live here.
 *
 * Durability: every mutation appends to a journal; the snapshot plus the journal after it reconstruct the
 * current state. A kill between snapshot and append loses at most the in-flight change. The journal is
 * truncated only when the in-memory state is the fully replayed state, so a crash cannot drop a record that
 * was written but not yet reflected in a load.
 *
 * [writeLive] is the one injectable seam over the durable live-snapshot replacement. Production atomically
 * writes then verifies the bytes landed; a test can substitute a writer that reports failure for exactly one
 * target without touching disk, so a failed-replacement recovery path is exercised without changing the shared
 * atomic-write helper.
 */
internal class CorrectionMemory(
    private val dir: File,
    private val writeLive: suspend (File, String) -> Boolean = ::writeVerifiedOnDisk,
) {
    private val mutex = Mutex()
    private val snapshotFile = File(dir, "correction-memory.json")
    private val journalFile = File(dir, "correction-memory.log")
    private val journal = Journal(journalFile)

    /** Currently loaded entries, or null when the state has never been read. */
    private var cached: MutableList<JSONObject>? = null
    private var journalOffset = 0L

    /**
     * Sources the user has deleted. A delete can race a queued re-enrichment that calls [learn] for the same
     * source after the delete landed (the repository upserts the finished review, the delete removes it, the
     * enrichment still completes). Without this, that late [learn] re-adds the raw excerpt of a note the user
     * removed (critic M2). The tombstone is durable: it is journaled like every other op and replayed on load,
     * so the rejection survives a restart. A note key is `<origin>:<uid>` and a deleted note's uid is not
     * reused for a new recording, so the tombstone does not block a legitimate future note.
     */
    private val deletedSources = linkedSetOf<String>()

    /**
     * Whether a mutation may rewrite the store at all. False while a damaged snapshot is un-preservable, so a
     * write can never overwrite the operator's only copy.
     */
    private var writable = true

    /**
     * Whether the store may ADOPT new learning. Separate from [writable] and from [recoveryBlocked]: a store
     * can refuse new learning yet still be allowed to run deletion cleanup (critic N1). The two authorities
     * answer different questions: "may I take in new information?" and "may I act to remove private data?".
     */
    private var privacyEnabled = true

    /**
     * True when the snapshot's deletion metadata could not be recovered (a malformed `deletedSources`), so the
     * store cannot know which sources were deleted. Learning is refused while set, otherwise a late enrichment
     * could re-add a deleted note's excerpt. The flag is persisted as a content-free marker in the snapshot and
     * re-read on the next start, so the refusal survives a restart instead of silently lifting (critic M3).
     */
    private var recoveryBlocked = false

    /**
     * False once the journal has been quarantined or otherwise established as untrustworthy, so it is no longer
     * replayed. A blocked store must not reconstruct known-note evidence rows from a journal it cannot vouch
     * for, and it must not let a stale journal line resurrect a deleted excerpt (critic N1).
     */
    private var journalTrusted = true

    /** Set during replay when a journal evidence line for a tombstoned source is skipped; forces a journal scrub. */
    private var skippedTombstonedEvidence = false

    suspend fun entries(): List<LearnedCorrection> = mutex.withLock {
        load().mapNotNull { row ->
            // Wording must be an actual JSON string: a number or boolean must not be coerced into a rule.
            val original = row.strictString("original") ?: return@mapNotNull null
            val replacement = row.strictString("replacement") ?: return@mapNotNull null
            // A row missing its wording cannot be used or shown; skip it rather than throw, so one damaged
            // record never hides the rest of the user's approved vocabulary.
            if (original.isBlank() || replacement.isBlank()) return@mapNotNull null
            val id = row.strictString("id") ?: return@mapNotNull null
            LearnedCorrection(id, original, replacement,
                row.strictString("personId")?.takeIf { it.isNotBlank() })
        }
    }

    suspend fun learn(note: Note, source: String) = mutex.withLock {
        val transcript = note.transcript ?: return@withLock
        val review = transcript.review ?: return@withLock
        if (!review.approved) return@withLock
        val rows = load()
        // Fail closed: never record or adopt learning while a damaged snapshot is unpreservable, while the
        // deletion metadata is unrecoverable (the store cannot know which sources were deleted), or while a
        // canonical blocked marker is present (M2, M3, N1). Adoption and deletion are separate authorities;
        // this gate is adoption only.
        if (!privacyEnabled) return@withLock
        // A source the user deleted must never re-enter learning from a late, race-losing enrichment (M2).
        if (source in deletedSources) return@withLock
        var changed = false
        for (change in review.corrections) {
            if (change.decision != CorrectionDecision.ACCEPTED && change.decision != CorrectionDecision.MANUAL) continue
            val from = change.original.trim()
            val to = change.replacement.trim()
            if (from.length !in 1..80 || to.length !in 1..80 || from == to || !to.any(Char::isLetter)) continue
            val segment = transcript.segments.getOrNull(change.segment) ?: continue
            // Validate the anchors before touching the cached rows. A correction whose offsets do not lie
            // inside its turn, or whose anchored text no longer matches the raw turn, is skipped like every
            // other rejectable change above: the row is never created or updated, so no unreviewed entry can
            // leak, and one malformed correction never blocks the valid ones.
            val raw = segment.rawText ?: segment.text
            if (change.start !in 0..raw.length || change.end !in change.start..raw.length) continue
            if (raw.substring(change.start, change.end) != change.original) continue
            val speaker = transcript.speakers.firstOrNull {
                it.id == segment.speakerId && it.identity == SpeakerIdentity.CONFIRMED
            }
            // Unconfirmed labels never scope a person's private patterns.
            val person = speaker?.personId.orEmpty()
            val id = UUID.nameUUIDFromBytes("$person:$from:$to".toByteArray(Charsets.UTF_8)).toString()
            // Bounded, valid context; every index is now inside the turn.
            val context = raw.substring(maxOf(0, change.start - 60), minOf(raw.length, change.end + 60))
            // Build the durable record once and apply it to the in-memory rows immediately, so the snapshot,
            // the journal and this instance's serving state all carry the same evidence. Staging it under a
            // transient key that save() strips (the previous shape) left the excerpt only in the journal; the
            // running instance never saw it, so removeSource found nothing to drop and the excerpt survived
            // and resurrected on the next process start (F1, F2).
            //
            // The record is self-contained: it carries the row's wording and person scope, not just the
            // evidence. Replay is "snapshot then every journal line", and a crash between the two halves of
            // save() (snapshot written, journal not yet truncated) can leave a journal line whose row is not
            // in the snapshot. A record that assumed a pre-existing row would be ignored on replay, so the
            // excerpt would survive in the journal and removeSource could never reach it (critic M1).
            val record = JSONObject().put("op", "evidence").put("id", id).put("source", source)
                .put("context", context).put("original", from).put("replacement", to).put("personId", person)
            append(record)
            apply(rows, record.toString())
            changed = true
        }
        if (changed) save(rows)
    }

    /** Hints that are relevant to [text], optionally scoped to the confirmed people on the note. */
    suspend fun hints(text: String, confirmedPeople: Set<String>): String = mutex.withLock {
        val lower = text.lowercase()
        val candidates = load().mapNotNull { row ->
            val original = row.strictString("original") ?: return@mapNotNull null
            val replacement = row.strictString("replacement") ?: return@mapNotNull null
            // A damaged row cannot be offered as a hint; skip it rather than fail the whole correction pass.
            if (original.isBlank() || replacement.isBlank()) return@mapNotNull null
            val person = row.strictString("personId").orEmpty()
            val applicable = person.isBlank() || person in confirmedPeople
            val relevant = lower.contains(original.lowercase()) || lower.contains(replacement.lowercase())
            val evidence = row.optJSONArray("evidence")
            val contexts = (0 until (evidence?.length() ?: 0)).mapNotNull {
                evidence?.optJSONObject(it)?.strictString("context")
            }
            // Shared examples require surrounding subject overlap, not just the misspelled token. The overlap
            // is decided here, locally, against the stored excerpts; the excerpts themselves are never
            // serialized. Only the approved/confused vocabulary leaves this instance.
            //
            // A shared row with NO evidence is not a blanket substitution rule. Once its only source is deleted
            // its excerpt context is gone, and treating "no contexts" as contextual would promote the row to an
            // arbitrary global substitute for every caller (critic: ungated shared hint). Only a person-scoped
            // row (consent already narrows it) or a row with a context that actually overlaps this text may be
            // served. With the source removed there is nothing to match, so the shared row goes quiet.
            val excluded = contextWords("$original $replacement")
            val words = contextWords(text) - excluded
            val contextual = person.isNotBlank() || (contexts.isNotEmpty() &&
                contexts.any { (contextWords(it) - excluded).any(words::contains) })
            if (applicable && relevant && contextual) original to replacement else null
        }.take(20)
        JSONArray().apply {
            candidates.forEach { (original, replacement) ->
                // hint payload: heard/approved only. Raw other-note excerpts (contexts) are evidence for local
                // gating, not content to ship to the selected (possibly remote) LLM backend (F6).
                put(JSONObject().put("heard", original).put("approved", replacement))
            }
        }.toString()
    }

    private fun contextWords(text: String): Set<String> = Regex("[\\p{L}\\p{N}]+")
        .findAll(text.lowercase()).map { it.value }
        .filter { it.length > 2 && it !in setOf("the", "and", "for", "that", "this", "with", "from", "please", "have", "was", "are", "you", "our", "their", "them") }
        .toSet()

    /**
     * A deleted note loses its excerpts and source-specific evidence; the approved vocabulary entry survives
     * so names and jargon learned from it stay useful on other recordings.
     *
     * Deleting is also a durable tombstone for the source key: a queued enrichment can finish AFTER the delete
     * and call [learn] for the same source. The deletion is recorded in BOTH the journal (for crash replay) and
     * the snapshot (so a later unrelated save that truncates the journal does not lose it), so the rejection
     * survives a restart either way (critic R1/R2).
     */
    suspend fun removeSource(source: String) = mutex.withLock {
        val rows = load()
        if (source.isBlank()) return@withLock
        // Deletion is governed by [privacyEnabled], not [writable]: a blocked store must still forget a source
        // and scrub its excerpt from every file. Only an un-preservable snapshot ([writable] false) stops the
        // operator destroying their own copy (critic N1).
        if (!privacyEnabled && !writable) return@withLock
        // Idempotent tombstone: journal the deletion even when no live row references this source, otherwise a
        // late learn would find nothing to reject and re-add the excerpt.
        deletedSources += source
        // Journal the tombstone whenever the journal is a faithful record (trusted) and a rewrite is allowed at
        // all. A blocked-but-writable store keeps this durable marker so the deletion survives replay and the
        // next start (critic N1). The block itself is not lifted by the append.
        if (journalTrusted && writable) {
            append(JSONObject().put("op", "forget-source").put("id", "").put("source", source).put("tombstone", true))
        }
        for (row in rows) {
            // Strip the source from EVERY row, not only rows with a live string id: a row reconstructed by a
            // self-contained journal line may lack a usable id, and a tombstoned source must never survive in
            // it (critic R1).
            val evidence = row.optJSONArray("evidence") ?: continue
            val kept = JSONArray()
            for (i in 0 until evidence.length()) {
                val item = evidence.optJSONObject(i) ?: continue
                if (item.strictString("source") != source) kept.put(item)
            }
            row.put("evidence", kept)
        }
        // Persist the tombstone when a rewrite is allowed. A blocked store is writable (the snapshot exists and
        // is canonical), so this reaches the snapshot and the deletion is durable even though learning stays
        // refused; the blocked marker is preserved by [save].
        if (writable) save(rows)
    }

    suspend fun forget(id: String) = mutex.withLock {
        val rows = load()
        if (!writable) return@withLock
        append(JSONObject().put("op", "forget").put("id", id))
        save(rows.filterNot { it.strictString("id") == id })
    }

    suspend fun edit(id: String, replacement: String) = mutex.withLock {
        val value = replacement.trim()
        require(value.length in 1..80) { "Enter approved wording of at most 80 characters" }
        val rows = load()
        val row = rows.firstOrNull { it.strictString("id") == id } ?: error("Correction no longer exists")
        // An edit changes the approved wording only. It must NOT clear the contextual evidence: a shared row
        // with its contexts dropped would be permanently muted (an evidence-less shared row is never served),
        // so the user's edit would silently disable a useful hint they can still see in the Learned list
        // (critic R4). The contexts keep the row served only where the approved/confused pattern actually
        // appears, so the edit cannot promote it to a global substitute either.
        row.put("replacement", value)
        if (!writable) return@withLock
        append(JSONObject().put("op", "edit").put("id", id).put("replacement", value))
        save(rows)
    }

    /**
     * Replaces the live snapshot with [text] through the injected [writeLive] seam. Production uses
     * [writeVerifiedOnDisk], which writes atomically and verifies the replacement landed; a test can substitute a
     * writer that reports failure without touching disk. Used only by the damaged-snapshot replacement path.
     */
    private suspend fun writeVerified(target: File, text: String): Boolean = writeLive(target, text)

    private suspend fun save(rows: List<JSONObject>) {
        // Fail closed: if a damaged snapshot could not be preserved, writing here would overwrite the user's
        // only recoverable copy. Refuse the write and leave the original untouched instead.
        if (!writable) return
        // Inert placeholder rows (a non-object snapshot element decoded to an empty object) carry no wording
        // and no id; drop them so a damaged element does not become a permanent blank row once written back.
        val durable = rows.filter { it.strictString("id")?.isNotBlank() == true || it.strictString("original")?.isNotBlank() == true }
        // The deleted-source tombstone list is persisted in the snapshot too, not only the journal. A later
        // unrelated save truncates the journal; without the snapshot copy the tombstone would be lost and a
        // late learn for the deleted source would re-add its excerpt (critic R2).
        val tombstones = JSONArray().also { arr -> deletedSources.forEach { arr.put(it) } }
        val doc = JSONObject().put("version", 1).put("entries", JSONArray(durable)).put("deletedSources", tombstones)
        // A content-free marker recording that deletion metadata was unrecoverable. It carries no transcript
        // text, only the fact that recovery is blocked, and it re-arms the refusal on the next start so the
        // block cannot be lifted by simply restarting (critic M3).
        if (recoveryBlocked) doc.put("recoveryBlocked", true)
        writeTextAtomic(snapshotFile, doc.toString())
        cached = durable.toMutableList()
        journal.truncateLeading(journalOffset)
        journalOffset = 0
    }

    /** Fully replayed state: snapshot at open, then every journal record. */
    private suspend fun load(): MutableList<JSONObject> {
        cached?.let { return it }
        val snapshot = readSnapshot()
        // A corrupt-snapshot quarantine is the one write that must not proceed: it would overwrite the
        // operator's only copy. `loaded` is true for a canonical blocked store, which is a legitimate state,
        // not a corrupt one, so writes (deletion cleanup, canonical preservation) are allowed there.
        writable = snapshot.loaded
        // Adoption and deletion are separate authorities: a blocked store refuses learning but must still be
        // able to forget. `privacyEnabled` is false while blocked or while the snapshot is un-preservable.
        recoveryBlocked = snapshot.recoveryBlocked
        privacyEnabled = !snapshot.recoveryBlocked && snapshot.loaded
        // A damaged or blocked store's journal is not a trustworthy source of claims: it is not replayed, so a
        // stale evidence line can never resurrect a deleted excerpt or reconstruct a row the store cannot vouch
        // for. It is quarantined once at the transition that made it untrusted (critic N1).
        journalTrusted = snapshot.journalTrusted
        val rows = snapshot.rows
        // The tombstones the snapshot carried (recovered even when its entries were incompatible).
        val snapshotTombstones = snapshot.deletedSources
        deletedSources += snapshotTombstones
        val tombstoneCountBefore = deletedSources.size
        // Recovered tombstones and the recovery-blocked marker are known only in memory after readSnapshot; they
        // must reach the on-disk snapshot, or a restart with no intervening mutation drops them and a late learn
        // re-adds a deleted excerpt (critic TB2). Track that a durable rewrite is owed.
        var tombstoneNeedsPersist = !snapshot.persisted
        journalOffset = journal.size()
        // A journal line can carry an excerpt for a source the snapshot already tombstoned (a crash after the
        // snapshot was written but before the journal was truncated). `apply` skips such a line so it never
        // reaches the in-memory rows, but the raw bytes would otherwise stay in the journal file on disk. Track
        // that case so the load rewrites the journal and drops the excerpt from EVERY file, not only memory
        // (critic N1).
        skippedTombstonedEvidence = false
        if (journalTrusted) for (record in journal.read()) apply(rows, record)
        // After replay, every tombstone is known (from the snapshot or a journal line). Rewrite the snapshot
        // when a strip removed something, when replay learned a tombstone the snapshot did not yet carry, when a
        // journal line held a tombstoned source's excerpt, or when a snapshot tombstone or the recovery-blocked
        // marker still needs to become durable, so the excerpt bytes and the tombstone list are gone from EVERY
        // file and the deletion survives a restart with no mutation (critic R1, N1, TB2). A canonical blocked
        // store needs neither: it is already clean, and rewriting it on every open is the runaway-quarantine
        // file growth critic N3 flagged.
        var scrubbed = deletedSources.size > tombstoneCountBefore || skippedTombstonedEvidence || tombstoneNeedsPersist
        for (source in deletedSources) if (stripSource(rows, source)) scrubbed = true
        cached = rows
        if (scrubbed && writable) save(rows)
        return rows
    }

    /** Removes every evidence item whose source is [source] from every row. Returns true when anything changed. */
    private fun stripSource(rows: List<JSONObject>, source: String): Boolean {
        var changed = false
        for (row in rows) {
            val evidence = row.optJSONArray("evidence") ?: continue
            val kept = JSONArray()
            var dropped = false
            for (i in 0 until evidence.length()) {
                val item = evidence.optJSONObject(i) ?: continue
                if (item.strictString("source") == source) dropped = true else kept.put(item)
            }
            if (dropped) { row.put("evidence", kept); changed = true }
        }
        return changed
    }

    private fun apply(rows: MutableList<JSONObject>, record: String) {
        val op = runCatching { JSONObject(record) }.getOrNull() ?: return
        val opId = op.strictString("id") ?: return
        when (op.strictString("op")) {
            "evidence" -> {
                val source = op.strictString("source") ?: return
                // A deleted source's tombstone wins even over a later evidence line: a crash can interleave the
                // two, and the excerpt of a removed note must never be reconstructed on replay (M1/M2). The line
                // still holds the raw excerpt, so flag the load to rewrite the journal and drop it from disk
                // (critic N1).
                if (source in deletedSources) { skippedTombstonedEvidence = true; return }
                // Self-contained record: reconstruct the row when the snapshot does not already carry it, so a
                // journal-only tail (a crash between save()'s snapshot and truncation) still replays to a row
                // that removeSource can reach. The wording is required for the row to be usable.
                val from = op.strictString("original") ?: return
                val to = op.strictString("replacement") ?: return
                if (from.isBlank() || to.isBlank()) return
                val row = rows.firstOrNull { it.strictString("id") == opId }
                    ?: JSONObject().put("id", opId).put("original", from).put("replacement", to)
                        .put("personId", op.strictString("personId").orEmpty()).put("evidence", JSONArray())
                        .also { rows += it }
                val evidence = JSONArray()
                val current = row.optJSONArray("evidence") ?: JSONArray()
                for (i in 0 until current.length()) {
                    val item = current.optJSONObject(i) ?: continue
                    if (item.strictString("source") != source) evidence.put(item)
                }
                evidence.put(JSONObject().put("source", source).put("context", op.strictString("context").orEmpty()))
                row.put("evidence", evidence)
            }
            "forget-source" -> {
                val source = op.strictString("source") ?: return
                // A tombstone record (no row id) is the durable deletion of a source key; it is registered for
                // the whole replay and suppresses any evidence line for it, so a late-learned excerpt cannot
                // reappear after a restart.
                deletedSources += source
                // Strip the source from EVERY row. A blank-id tombstone previously returned here without
                // stripping, so a row reconstructed from a self-contained evidence line kept the excerpt (R1).
                stripSource(rows, source)
            }
            "forget" -> rows.removeAll { it.strictString("id") == opId }
            "edit" -> {
                val replacement = op.strictString("replacement") ?: return
                if (replacement.isBlank()) return
                // Match `edit`: change the approved wording only and keep the contextual evidence, so an edit
                // does not silently mute a shared row (critic R4).
                rows.firstOrNull { it.strictString("id") == opId }?.put("replacement", replacement)
            }
        }
    }

    /**
     * Snapshot read with an explicit, fail-closed corruption policy, so one bad byte never bricks the whole
     * memory and a damaged store is never silently replaced with an empty one:
     *
     * - File absent: a normal first run, empty state.
     * - Root unparseable, not a JSON object, an unsupported/absent/future version, or `entries` present but
     *   not an array: the file is NOT interpreted as empty. Its exact bytes are preserved aside first; if
     *   preservation cannot be verified the store is marked unavailable so a later save fails closed instead
     *   of overwriting the original.
     * - `entries` absent: a permitted empty snapshot (a valid write from this code never omits it, but an
     *   older reader may have; there is nothing recoverable to preserve).
     * - `entries` array with `null`/non-object elements: those elements are skipped, valid neighbours kept.
     */
    private suspend fun readSnapshot(): Snapshot {
        if (!snapshotFile.isFile) return Snapshot(rows = mutableListOf(), loaded = true)
        val text = readText(snapshotFile)
        val root = runCatching { JSONObject(text) }.getOrNull()
        val version = root?.strictIntOrNull("version")
        val entries = root?.opt("entries")
        val entriesValid = when {
            entries == null && root != null && !root.has("entries") -> true // absent: permitted empty
            entries is JSONArray -> true
            else -> false
        }
        // The deleted-source tombstones are privacy-critical and are recovered INDEPENDENTLY of the entries.
        // A snapshot whose entries are incompatible can still carry valid tombstone keys; dropping them would
        // let a late learn re-add a deleted note's excerpt (critic T1g). Recovery never guesses: an array
        // contributes each string element and a bare string is itself one key. A `deletedSources` that is a
        // number, object or boolean carries no key we can trust, so the store cannot know which sources were
        // deleted; recovery is BLOCKED (learning refused) rather than silently losing every deletion, and the
        // block is persisted as a content-free marker so it survives a restart (critic M3).
        val tombstones = linkedSetOf<String>()
        // N2: a present marker of ANY value other than boolean false or JSON null blocks. Coercion
        // (`optBoolean`) would silently lift the block for a damaged marker such as 1, "yes", an object or an
        // array. Presence is what matters, not the value's type. Only boolean `false` and JSON `null` leave the
        // store unblocked, matching the documented contract and the round-6 critic matrix.
        var recoveryBlocked = false
        if (root != null && root.has("recoveryBlocked")) {
            when (val marker = root.opt("recoveryBlocked")) {
                is Boolean -> recoveryBlocked = marker
                null -> recoveryBlocked = false
                else -> recoveryBlocked = true
            }
        }
        if (root != null && root.has("deletedSources")) {
            when (val tombValue = root.opt("deletedSources")) {
                is JSONArray -> for (i in 0 until tombValue.length()) {
                    (tombValue.opt(i) as? String)?.takeIf { it.isNotBlank() }?.let(tombstones::add)
                }
                is String -> tombValue.takeIf { it.isNotBlank() }?.let(tombstones::add)
                else -> recoveryBlocked = true
            }
        }
        // A snapshot whose shape is incompatible is moved aside: the original is replaced by a sanitized copy,
        // so no excerpt survives in `snapshotFile`. When the file parsed, its recovered tombstones are valid
        // keys and the store stays writable: a later load writes a clean canonical snapshot carrying them, so
        // the deletion survives a restart (critic M2/TB2, and Q1 requires the store usable after quarantine).
        // A file that did not parse, or one whose deletion metadata is malformed, is genuinely unrecoverable:
        // the store is blocked (learning refused) so a late enrichment cannot re-add a deleted excerpt
        // (critic M3, TB6).
        val unparseable = root == null
        val shapeIncompatible = unparseable || version != 1 || !entriesValid
        // A clean canonical blocked store: a v1 document with an EMPTY entries array and the blocked marker
        // already present. A blocked store never carries live rows, so an empty `entries` is what distinguishes
        // a stable terminal state from a still-contaminated document that merely parses (a malformed
        // `deletedSources` alongside live rows still holds excerpts and must be quarantined, critic B1). Only
        // the genuinely clean form skips quarantine and rewrite, so its re-open is a no-op (critic N3).
        val entriesEmpty = (entries as? JSONArray)?.length() == 0
        val canonicalBlocked = !shapeIncompatible && recoveryBlocked && entriesEmpty
        if (canonicalBlocked) {
            return Snapshot(mutableListOf(), loaded = true, deletedSources = tombstones, recoveryBlocked = true,
                persisted = true, journalTrusted = false)
        }
        if (shapeIncompatible || recoveryBlocked) {
            // The transition away from a damaged snapshot. One rule overrides every branch: the LIVE snapshot is
            // only ever REPLACED by an atomic, verified write, never unlinked first. A removal followed by a
            // failed write (a swallowed exception, or a pre-existing `.tmp` directory that blocks the atomic
            // rename) would otherwise leave NO live snapshot: a restart then reads a fresh, unblocked store and
            // the journal replay resurrects the excerpt (critic N4). The same removal-before-replace bug hit the
            // non-blocked quarantine branch when the canonical rewrite failed and lost the recovered tombstones
            // (critic N5/U2, executed).
            //
            // `block` is decided before any write: an unparseable or malformed-deletion-metadata document is
            // blocked; a merely shape-incompatible one is not (it is quarantined and replaced by a canonical
            // snapshot that keeps its recovered tombstones), matching round 4.
            var block = recoveryBlocked || unparseable
            // A sanitized quarantine copy is taken for the operator. It NEVER unlinks the original: the
            // `.corrupt-` copy is a side-record, and the live snapshot is superseded later only by an atomic,
            // verified replacement (or left untouched). `preserved=false` means the operator's only copy could
            // not even be copied aside, so nothing may proceed to overwrite it.
            val preserved = quarantineSnapshot()
            // The live snapshot is replaced by an atomic, verified write here. The verification is the
            // injectable seam (REPLACE-SEAM): production verifies the bytes landed on disk; a test can force this
            // one write to fail while every other write path stays healthy, without touching the generic helper.
            val replacement = if (block) blockedDocument(tombstones) else canonicalDocument(tombstones)
            val replaced = if (preserved) writeVerified(snapshotFile, replacement) else false
            // Journal privacy cleanup runs REGARDLESS of the replacement outcome. It touches only the separate
            // journal file, never the snapshot, so it cannot destroy the operator's only copy; the journal holds
            // raw evidence lines that must not survive the transition on the live path (critic N1). This is a
            // privacy cleanup, not recovery: it does not lift the block and does not adopt learning.
            val journalClean = quarantineJournalFile()
            // Fail closed on ANY un-verified replacement: keep the original on disk (never unlinked) and return
            // loaded=false so the store is neither writable nor able to adopt learning. A later start retries.
            if (!preserved || !replaced) {
                return Snapshot(rows = mutableListOf(), loaded = false, deletedSources = tombstones,
                    recoveryBlocked = true, persisted = false, journalTrusted = false)
            }
            // `persisted` means the live snapshot already carries the replacement, so `load` need not rewrite
            // it. Only a verified blocked replacement records the block durably.
            return Snapshot(rows = mutableListOf(), loaded = true, deletedSources = tombstones,
                recoveryBlocked = block, persisted = true, journalTrusted = !journalClean && !block)
        }
        val array = entries as? JSONArray ?: return Snapshot(mutableListOf(), true, tombstones, false, persisted = false)
        val rows = MutableList(array.length()) { array.optJSONObject(it) ?: JSONObject() }
        // The decoded tombstones and marker are already exactly what `save` would write when the snapshot
        // carried them in the canonical shape (an array, and the marker only when set): then no durable rewrite
        // is owed and a clean open stays a no-op. A bare-string list is not canonical and does owe one rewrite
        // (critic TB3, and the N1 no-op requirement).
        val tombstonesCanonical = root.opt("deletedSources") is JSONArray &&
            (root.optJSONArray("deletedSources")?.length() ?: 0) == tombstones.size
        return Snapshot(rows, true, tombstones, false, persisted = tombstonesCanonical)
    }

    /**
     * Removes the journal from the live path when a store becomes blocked, so its excerpt bytes are never
     * replayed by a later open. The journalled records are raw evidence lines; they must not survive the
     * transition, because a `.corrupt-` sibling holding a raw excerpt is itself an on-disk leak (the same
     * rule the snapshot quarantine obeys). Each record is parsed and scrubbed of every `context`/`evidence`
     * value, the sanitized content is written to a `.corrupt-` journal, verified, and only then is the live
     * journal removed. Returns true when the live journal path is gone.
     *
     * This is a privacy cleanup, not data recovery: the sanitized record list is left for the operator, and it
     * carries no transcript text. Replay never runs against a blocked store regardless.
     */
    private fun quarantineJournalFile(): Boolean {
        val file = journalFile
        if (!file.isFile) return true
        val original = runCatching { file.readBytes() }.getOrNull() ?: return false
        val sanitized = stripJournalExcerpts(original)
        for (attempt in 0 until 1000) {
            val target = File(dir, "correction-memory.journal-corrupt-${System.currentTimeMillis()}-$attempt.log")
            if (target.exists()) continue
            val wrote = runCatching { target.writeBytes(sanitized) }.isSuccess &&
                runCatching { target.isFile && target.readBytes().contentEquals(sanitized) }.getOrDefault(false)
            if (!wrote) { runCatching { target.delete() }; continue }
            // Delivery first: remove the live journal so no excerpt survives there, then leave the sanitized
            // copy. The sanitized copy is content-free, so keeping it is safe; the raw excerpt must not linger.
            if (runCatching { file.delete() }.getOrDefault(false)) return true
            return false
        }
        return false
    }

    /**
     * Scrubs a journal payload of every transcript excerpt while keeping the op shape, so a `.corrupt-` journal
     * is inspectable without retaining any `context` text. A record that does not parse is replaced by a fixed
     * content-free placeholder rather than copied verbatim. Records are newline-delimited.
     */
    private fun stripJournalExcerpts(bytes: ByteArray): ByteArray {
        val out = StringBuilder()
        for (line in String(bytes, Charsets.UTF_8).split('\n')) {
            if (line.isBlank()) continue
            val obj = runCatching { JSONObject(line) }.getOrNull()
            if (obj == null) { out.append(JOURNAL_UNPARSEABLE_PLACEHOLDER).append('\n'); continue }
            scrubObject(obj)
            out.append(obj.toString()).append('\n')
        }
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Moves a damaged snapshot aside under a unique, collision-safe name. Returns true only when a usable copy
     * is verified present at the new path; the original is never deleted without that copy. If preservation
     * cannot be verified the caller must fail closed.
     *
     * Privacy: the quarantined copy must never retain a deleted source's raw excerpts. The copy is written with
     * every `context` excerpt stripped: parseable JSON has its `evidence` arrays removed, and unparseable bytes
     * have their `"context":"..."` values textually blanked. The approved vocabulary, ids and person scope are
     * kept, so the quarantined file is still a useful recovery record without the transcript text.
     *
     * The original live snapshot is NEVER unlinked here (critic N4/N5): the `.corrupt-` copy is only a
     * side-record for the operator, and the live path is superseded exclusively by an atomic, verified
     * replacement in [readSnapshot]. Removing the original before that replacement exists would lose it when the
     * replacement fails, and a restart would then read a fresh, unblocked store.
     */
    private fun quarantineSnapshot(): Boolean {
        val bytes = runCatching { snapshotFile.readBytes() }.getOrNull() ?: return false
        val quarantineBytes = stripExcerpts(bytes)
        for (attempt in 0 until 1000) {
            val target = File(dir, "correction-memory.corrupt-${System.currentTimeMillis()}-$attempt.json")
            if (target.exists()) continue
            // Write the sanitized copy first, verify it byte-for-byte. A rename would move unsanitized bytes
            // into place, leaving the excerpt in the quarantined file.
            val wrote = runCatching { target.writeBytes(quarantineBytes) }.isSuccess &&
                runCatching { target.isFile && target.readBytes().contentEquals(quarantineBytes) }.getOrDefault(false)
            if (wrote) return true
            runCatching { target.delete() }
        }
        return false
    }

    /**
     * The canonical content-free blocked document: version 1, an empty `entries` array, the recovered tombstones
     * and the `recoveryBlocked` marker. It carries no transcript text, so it is safe to be the live snapshot.
     */
    private fun blockedDocument(tombstones: Set<String>) = JSONObject().put("version", 1)
        .put("entries", JSONArray())
        .put("deletedSources", JSONArray().also { arr -> tombstones.forEach { arr.put(it) } })
        .put("recoveryBlocked", true)
        .toString()

    /**
     * The canonical v1 document for a non-blocked replacement: the recovered tombstone list, no blocked marker.
     * Used to REPLACE a shape-incompatible snapshot atomically so its recovered deletions stay durable (critic
     * N5/U2) without ever unlinking the original first.
     */
    private fun canonicalDocument(tombstones: Set<String>) = JSONObject().put("version", 1)
        .put("entries", JSONArray())
        .put("deletedSources", JSONArray().also { arr -> tombstones.forEach { arr.put(it) } })
        .toString()

    /**
     * Returns the snapshot content to quarantine: every transcript excerpt removed, at any depth and in any
     * JSON shape, for a document we can actually parse.
     *
     * A parseable document (valid `JSONObject`) is walked and every `context` value and `evidence` array is
     * removed wherever they appear, so an unknown/damaged shape is still scrubbed (critic R3). The approved
     * vocabulary, ids and person scope are preserved, so the quarantined copy stays a useful recovery record.
     *
     * A document that cannot be parsed has no trustworthy structure. Rather than guess at keys with a scanner
     * (whose quote/escape parity could itself leak, critic P1/P2/P3), the quarantine gets a FIXED content-free
     * diagnostic: no original bytes, no excerpts and no guessed vocabulary are retained. Losing the vocabulary
     * of an unparseable file is the accepted, documented policy (a damaged blob cannot be trusted to yield the
     * user's real rules, and retaining it verbatim would retain the transcript text).
     */
    private fun stripExcerpts(bytes: ByteArray): ByteArray {
        val text = String(bytes, Charsets.UTF_8)
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return UNPARSEABLE_QUARANTINE.toByteArray(Charsets.UTF_8)
        // A root JSONArray parses as a JSONObject in json-java only when wrapped; JSONObject(text) throws for a
        // bare array, so a root array also takes the content-free path above. Everything reaching here is an
        // object we can walk.
        scrubJson(root)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /** Recursively removes every `context` value and `evidence` array from a parsed JSON document. */
    private fun scrubJson(value: Any?): JSONObject {
        val root = value as? JSONObject ?: JSONObject()
        scrubObject(root)
        return root
    }

    private fun scrubObject(obj: JSONObject) {
        // Copy the keys first: removing while iterating a JSONObject is undefined.
        val keys = obj.keys().asSequence().toList()
        for (key in keys) {
            when (key) {
                "context", "evidence" -> obj.remove(key)
                else -> scrubValue(obj.opt(key))?.let { obj.put(key, it) }
            }
        }
    }

    /** Scrubs a nested value in place and returns it (scalars are returned unchanged). */
    private fun scrubValue(value: Any?): Any? = when (value) {
        is JSONObject -> { scrubObject(value); value }
        is JSONArray -> {
            for (i in 0 until value.length()) scrubValue(value.opt(i))
            value
        }
        else -> value
    }

    /** The snapshot state, whether it may be written back, and its persisted deleted-source tombstones. */
    private data class Snapshot(
        val rows: MutableList<JSONObject>,
        val loaded: Boolean,
        val deletedSources: Set<String> = emptySet(),
        val recoveryBlocked: Boolean = false,
        /** True when the tombstone list and block marker are already on disk in the canonical shape. */
        val persisted: Boolean = true,
        /** False when the journal was quarantined or the store is blocked, so replay must not run. */
        val journalTrusted: Boolean = true,
    )

    private companion object {
        /**
         * The quarantine content written in place of a snapshot whose bytes cannot be parsed. It is FIXED and
         * content-free: no original bytes, no transcript excerpts and no guessed vocabulary are retained, so an
         * unparseable blob cannot leak the transcript text it may have held. It parses as an empty v1 document so
         * the file remains inspectable.
         */
        const val UNPARSEABLE_QUARANTINE =
            "{\"version\":1,\"entries\":[],\"deletedSources\":[],\"quarantine\":\"snapshot-unparseable\"}"

        /**
         * The line written in place of a journal record that cannot be parsed, in the sanitized journal copy.
         * Fixed and content-free: a damaged record cannot be trusted to yield the user's real wording, and
         * retaining its bytes would retain any transcript excerpt it held.
         */
        const val JOURNAL_UNPARSEABLE_PLACEHOLDER = "{\"quarantine\":\"journal-record-unparseable\"}"

        /**
         * Production writer/verifier for a durable live-snapshot replacement: atomically write the text, then
         * require the file to exist and read back exactly that text. A rename that did not land, or a stale
         * file, would otherwise pass. The default [CorrectionMemory.writeLive] seam points here; a test may
         * inject a writer that reports failure without touching disk.
         */
        suspend fun writeVerifiedOnDisk(target: File, text: String): Boolean {
            val wrote = runCatching { writeTextAtomic(target, text) }.isSuccess
            return wrote && runCatching { target.isFile && target.readText() == text }.getOrDefault(false)
        }
    }

    private fun append(record: JSONObject) {
        if (!writable) return
        if (journalOffset == 0L) journalOffset = journal.size()
        journal.append(record.toString())
    }
}
