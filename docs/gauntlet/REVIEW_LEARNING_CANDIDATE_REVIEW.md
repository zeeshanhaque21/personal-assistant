# Independent Critic Review - Review & Correction-Learning Candidate

Reviewer: CodeReviewer (independent critic, separate worktree)
Tree: `docs/review-learning-candidate-gauntlet` @ `d8750cd`
Candidate under review: `feat/note-review-learning` @ `d8750cd` (PR #19)
Reference plan: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` (approved, PR #16 / a06e846)
Gate matrix: `git show 24cfb45:docs/gauntlet/ACCEPTANCE_GATES.md` Track A
Baseline for regression: `95b2dfa` (feat/two-mode-stack)
Review date: 2026-10-02

## Verdict: FAIL (software gates pass; two reproducible robustness/data-integrity defects)

The review+learning feature is substantially correct: every Track A software gate I could
exercise against the real compiled classes passes, the builder's own 181 tests pass, and the
app assembles. It fails this gate because `CorrectionMemory.learn` crashes and corrupts state
on an out-of-range correction offset, and `entries()`/`hints()` throw on a partially written
row. Both are in the same class, both are reproducible against the compiled artifact, and one
of them silently persists an entry the user never reviewed.

## How this was verified

I did not trust the builder's tests. I compiled an independent harness in package
`app.notebuddy.core.notes` against the compiler-produced classes
(`app/android/core/build/intermediates/runtime_library_classes_dir/debug/bundleLibRuntimeToDirDebug/`)
using `-Xfriend-paths` so internal symbols were reachable, on JDK 17, then ran it:

- Harness source (scratch, gitignored): `build/gauntlet/{Adversarial,Hostile,Focus,Gaps,Repro}.kt`
- Results transcript: `build/gauntlet/RESULTS.txt`
- 71 adversarial cases total (60 pass / 11 fail); 6 of the failures are the real defect, 5 are
  harness-assertion mistakes I corrected (documented below) and are NOT product faults.

Required build evidence (this tree, this tip):

| Command | Result |
|---|---|
| `:core:testDebugUnitTest` | BUILD SUCCESSFUL - 27 classes, 169 tests, 0 failures, 0 errors, 2 skipped |
| `:app:testLiveDebugUnitTest` | BUILD SUCCESSFUL - 2 classes, 12 tests, 0 failures |
| `:app:assembleLiveDebug` | BUILD SUCCESSFUL - `app/build/outputs/apk/live/debug/app-live-debug.apk` (77 MB) |

`--rerun-tasks` was used for the tests so 48 tasks executed rather than reporting UP-TO-DATE.

---

## BLOCKER 1 (HIGH) - `learn` throws and persists an unreviewed entry on a far offset

**Where:** `app/android/core/src/main/kotlin/app/notebuddy/core/llm/CorrectionMemory.kt:57-64`,
reached from `app/android/core/src/main/kotlin/app/notebuddy/core/notes/NotesRepositoryImpl.kt:191`.

```kotlin
// CorrectionMemory.kt
57  val id = UUID.nameUUIDFromBytes("$person:$from:$to".toByteArray(Charsets.UTF_8)).toString()
58  val row = rows.firstOrNull { it.getString("id") == id }
59      ?: JSONObject().put("id", id).put("original", from).put("replacement", to)
60          .put("personId", person).put("evidence", JSONArray()).also { rows += it }   // <- mutates cached rows
61  val raw = segment.rawText ?: segment.text
62  val context = raw.substring(maxOf(0, change.start - 60), minOf(raw.length, change.end + 60)) // <- throws
```

**Two coupled faults:**
1. Line 60 appends the provisional row to the shared `rows` list (hence `cached`) BEFORE line 62
   can fail. The mutation is not rolled back.
2. Line 62 is unguarded: when `change.start - 60 > raw.length`, the computed begin index exceeds
   the end index and `String.substring` throws `StringIndexOutOfBoundsException`.

**Exact trigger boundary (measured):** for `raw.length = 10`, the first failing `change.start` is
**71 = raw.length + 61**. Anything `start > raw.length + 60` throws.

**Reproduction (harness `Repro.kt`, real compiled classes):**
```
CASE|REPRO_learn_throws_on_far_offset|expected=true|observed=true|VERDICT_PASS
NOTE|REPRO_exception=java.lang.StringIndexOutOfBoundsException -> begin 440, end 3, length 3
CASE|REPRO_abandoned_entry_leaks_into_cached|expected=true|observed=true|VERDICT_PASS
CASE|REPRO_abandoned_entry_persisted_to_snapshot|expected=false|observed=true|VERDICT_FAIL
CASE|REPRO_abandoned_entry_present_after_cold_reload|expected=false|observed=true|VERDICT_FAIL
NOTE|REPRO_snapshot={"entries":[
  {"original":"abc","evidence":[],"personId":"p-bad","id":"84ef21da...","replacement":"XYZ"},
  {"original":"mundo","evidence":[],"personId":"p-good","id":"c21abf66...","replacement":"world"}],
  "version":1}
CASE|REPRO_boundary_is_len_plus_61|expected=true|observed=true|VERDICT_PASS
```

**Impact chain:**
- The abandoned entry (`abc -> XYZ`, person `p-bad`) survives an unrelated later `save()` and is
  present after a cold reload. A correction the user never saw, from a note whose review threw, is
  now offered as an approved hint on FUTURE notes via `hints()`. That is the exact opposite of the
  plan's guarantee ("Individually accepted and manual corrections inform later notes without
  unreviewed ... changes entering the learning store", plan line 339).
- The exception escapes `learn`. In `finishTranscriptReview`
  (`NotesRepositoryImpl.kt:185-195`) `learn` is NOT wrapped, only `refreshAfterReview` is
  (`runCatching { refreshAfterReview(uid) }` at line 193). So one malformed correction turns the
  whole `finishTranscriptReview` Result into a failure: the review is persisted as approved
  (line 190) but never learned, and the caller sees failure. The user cannot tell the difference.

**Reachability:** corrections are persisted through `NoteStore.reviewFrom`
(`NoteStore.kt:89-111`) which reads `start`/`end` with `getInt` and `decision` with a
`valueOf` fallback, and never clamps offsets. A note written by an earlier build whose segment text
was longer, a hand-edited or partially-written store, or any future change to how `rawText` is
populated relative to `text`, can all deliver offsets that cross the boundary. This is not purely
hypothetical: the codec deliberately tolerates unknown decision strings, so it already assumes the
store can carry records the current code did not write.

**Minimum responsible fix** (in `CorrectionMemory.learn`, one line plus a guard):
```kotlin
// Move the cached-row mutation to AFTER a bounds check, and clamp the context window.
val raw = segment.rawText ?: segment.text
if (change.start !in 0..raw.length || change.end !in change.start..raw.length) continue
val context = raw.substring(maxOf(0, change.start - 60), minOf(raw.length, change.end + 60))
```
The `continue` (rather than throw) matches the surrounding style: every other rejectable condition
in this loop (lines 48, 51, 52, 55) already `continue`s. With the guard moved before line 59, the
`rows += it` mutation can no longer happen for a correction that will be rejected. Add a regression
test that learns a note whose single correction has `start > raw.length + 60` and asserts
`entries()` stays empty and no exception escapes.

**Builder test gap that let this through:** `CorrectionMemoryTest` and `ReviewLearningFlowTest` only
exercise valid or whole-turn offsets (`start = 0, end = raw.length`). No test drives an offset past
the segment length, so line 62's range assumption was never challenged.

---

## BLOCKER 2 (LOW-MEDIUM) - `entries()` and `hints()` throw on a row missing a key

**Where:** `CorrectionMemory.kt:36` (`row.getString("original")`), `CorrectionMemory.kt:76` and
`CorrectionMemory.kt:81` (`row.getString("original")` / `getString("replacement")`).

**Reproduction (harness `Gaps.kt`):** a snapshot row written without an `original` key makes both
read paths throw instead of skipping the bad row:
```
CASE|hints_missing_original_field|expected=no-throw|observed=JSONException|VERDICT_FAIL
CASE|entries_missing_original_field|expected=no-throw|observed=JSONException|VERDICT_FAIL
```

**Impact:** the Learned-corrections screen (`learnedCorrections()` -> `entries()`) and the hint path
(`hints()`, called from every enrichment pass) share this read. One malformed row bricks both, and
`hints()` throwing would fail enrichment for an otherwise-healthy note. `load()` already isolates
journal-record corruption (`apply` returns on a record that will not parse,
`CorrectionMemory.kt:141`), so the snapshot path is the inconsistent one.

**Minimum fix:** read defensively, e.g. `val original = row.optString("original"); if (original.isBlank()) continue`
in both `entries()` and `hints()`, mirroring the tolerance already present in `apply`.

---

## Gates I independently confirmed PASS (software)

Every case below ran against the compiled classes in this tree.

- **A1/A2 decisions** - `decide` flips exactly one correction to ACCEPTED/REJECTED and clears
  `approved`; `editTranscriptTurn` recomputes that segment and marks changes MANUAL.
- **A3 explicit completion** - `approve` throws while any correction is PENDING (repro:
  `approve_refuses_pending -> IllegalArgumentException`); approval is only reachable via the
  explicit call, and `acceptAll` alone leaves the note unapproved.
- **A4 bulk labelling** - `acceptAll` produces `BULK_ACCEPTED`, distinct from ACCEPTED/MANUAL
  (repro: `acceptAll_labels_BULK_ACCEPTED -> BULK_ACCEPTED`).
- **A5 learning gate** - learned iff `approved == true` AND decision in {ACCEPTED, MANUAL} AND a
  CONFIRMED speaker scopes the segment AND 1 <= len(original/replacement) <= 80 AND replacement has
  a letter AND original != replacement. Confirmed: ACCEPTED learns, MANUAL learns, BULK_ACCEPTED
  does NOT, REJECTED does NOT, unapproved does NOT, UNKNOWN-identity speaker does NOT.
- **A5b hint scoping** - an entry with a blank personId is offered to every note; a person-scoped
  entry is offered only when that personId is in the note's confirmed set (repro: p-bob does not see
  p-anna's entry; an empty confirmed set excludes the scoped entry and keeps the blank one).
- **A8 deletion** - `removeSource` removes a source's evidence and keeps the vocabulary entry
  visible (repro: `A8_vocabulary_survives_delete`, entry still present, count 1).
- **Durability** - journal replay reconstructs state across fresh instances; a corrupt snapshot
  (`version != 1`) and a malformed snapshot both reject; a trailing partial journal line is dropped
  without crashing; multibyte journal content replays intact (`journal_drift_5_distinct_entries`).
- **Bounded diff** - a >250k-product turn collapses to one whole-turn correction (repro:
  `lcs_long_turn_single_whole_review` with bounds 0..3391).
- **Review text rebuild safety** - `rebuild` `require`s that a correction's `original` still matches
  `raw`, so a drifted correction fails loudly rather than silently mis-correcting (repro:
  `rebuild_mismatched_original -> IllegalArgumentException`).
- **Backward compatibility** - the domain diff vs `95b2dfa` is purely additive with defaults on every
  new `Note`/`Transcript`/`Speaker` field and every new `NotesRepository` method, so no existing
  caller breaks. 181 tests green.

## Observed, not (yet) a defect - worth a decision

- **`ReviewNotifier` "second pass replaces" is not what the code does.**
  `ReviewNotifier.kt:45` returns early once a uid is in the ledger, so a note re-enriched into a NEW
  review round is never announced again. The docstring (lines 20-22) claims the same notification id
  "replaces rather than stacks" on a second pass, but `sent.add` short-circuits before any re-post.
  Low impact (the durable Needs-review badge still shows) but the comment overstates the behavior.
  Either re-post on a new PENDING set, or correct the comment.
- **`removeSource` writes one journal record per stored entry** regardless of whether that entry has
  evidence from the deleted source (measured: 49 extra records for a 50-entry store). It is reclaimed
  by the next `save()` truncation, so it is bounded, but it is O(entries) work per deletion.
- **Evidence is journal-resident until the next compaction.** After `learn`, the snapshot's
  `evidence` array for the new entry is `[]` and the evidence lives only in the journal until a
  later `save()` folds it in. Cold reload replays it correctly (verified), so this is soundness, not
  a bug, but any external tool reading only the snapshot will under-count evidence.
- **Confirmed speaker with a blank `personId` learns under the empty-person key.** Per
  `CorrectionMemory.kt:56`, `person = speaker.personId.orEmpty()`; a CONFIRMED speaker with no
  personId yields `person = ""`, so two such speakers with the same wording collapse to one entry.
  The plan's confirmed-person scoping arguably wants a non-empty personId; worth confirming intent.

## Gates that remain PENDING (cannot be settled off-device)

These need a device and equal-viewport artifacts, which this review did not have. I am not claiming
them either way:

- Actual notification behavior (one notification, no repeat, correct body count) on device.
- Real word-timing rendering of corrected turns (A6/A7) against the UI.
- The manual-edit / re-enrichment race (A9) end to end under a live queue, not just the unit-level
  `reviewDirty` bookkeeping that `ReviewLearningFlowTest.reviewEditDuringEnrichmentIsNotClobbered`
  pins.
- The Learned-corrections screen and review UI against real content.
- Any iOS/other-harness or cloud-LLM path (plan discourages cloud transcripts; not exercised).

## Single biggest remaining gap

Runtime ownership of `CorrectionMemory` is under-tested exactly where its inputs are untrusted.
`learn`, `entries` and `hints` all read a persisted store whose writers include older builds and a
decision-tolerant codec, yet none of the three validates a single field before use. The crash is the
symptom; the gap is that the class trusts its own on-disk format as if the current process wrote it.
Fix the two blockers, then add one test per read path that feeds a deliberately malformed store and
asserts the call degrades (skip/continue) rather than throws.

## Regression check vs baseline 95b2dfa

No regression observed. The candidate adds 31 files (2609 insertions / 65 deletions) across the
android tree; the only edits to pre-existing domain surface are additive-with-defaults. All core
and app unit tests pass, and the live-debug APK assembles.

## Harness self-corrections (disclosed)

Early harness FAILs below were my assertions, not product faults, and were fixed or discarded:
- `A5b_other_person_does_not_see_scoped` / `A5b_blank_person_sees_entry`: I used one correction for
  both the scoped and unscoped entries, so the hint text could not distinguish them. Re-ran with
  distinct wording; product correct.
- `durability_two_entries`: I used the same person+from+to for both learns, so they matched one id by
  design. Re-ran with distinct wording; product correct.
- `journal_drift_originals_intact` (set of identical strings) and `evidence_two_sources_in_snapshot`
  (evidence is journal-resident by design) were bad assertions; the underlying counts passed.
- `legacy_correction_offset_throws_in_learn` used offsets that did not cross the boundary and was
  discarded rather than reported as a finding.
