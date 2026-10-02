# Handoff: transcript review and correction learning

Branch: `feat/note-review-learning` (based on `feat/note-context-speaker-library`, base commit `c2bf524`)
Worktree: `.treehouse/.treehouse/personal-assistant-4ce813/3/personal-assistant`
Parent issue: #14. Integration PR: #15 (draft).

## What landed

Mandatory transcript review, raw/corrected codec state, approved-only correction learning, the review UI, the
Learned corrections screen, and the one-time review notification and badge.

### Core

- `core/util/Journal.kt` - replay-safe append+fsync journal with `size()` and `truncateLeading`, backing the
  correction memory so a crash mid-write cannot corrupt it.
- `domain/Model.kt` - `titleProvisional`, `summaryStale`, `actionsStale`, `tagsManuallyAdded`, `reviewDirty`;
  `TranscriptReview.approvedText`; `LearnedCorrection`.
- `core/store/NoteStore.kt` - full review round-trip plus legacy defaults for every new field.
- `core/llm/TranscriptReviewEditor.kt` - `propose` (raw vs corrected diff per segment), `decide`, `acceptAll`,
  `edit`, `approve`; approval is revoked when a later edit changes the approved text; raw timings never change.
- `core/llm/TranscriptEnricher.kt` - now calls `TranscriptReviewEditor.propose` so enrichment surfaces
  corrections for review instead of silently applying them; accepts approved-review hints as contextual
  guidance in the correction prompt.
- `core/llm/CorrectionMemory.kt` - journal+snapshot durability; learning gated on `approved` and on
  `ACCEPTED`/`MANUAL` only (bulk acceptance excluded); scoped to confirmed people; hints scoped to confirmed
  people; `forget`/`edit`/`removeSource`.
- `core/notes/NotesRepositoryImpl.kt` - `reviewCorrection`, `acceptAllCorrections`, `editTranscriptTurn`,
  `finishTranscriptReview`, `learnedCorrections`, `forgetCorrection`, `editLearnedCorrection`, `addTag`,
  `removeTag`, enrichment begin/end/`markReviewRefreshed`, `sourceKey`, delete to `removeSource`.
- `core/queue/ProcessingQueueImpl.kt` - enrichment race handling (a review edit during enrichment is not
  clobbered), `merge` preserves manual title/tags and settled action states, review-dirty re-suggest, and
  passes approved correction hints into the correction pass.
- `core/actions/ReviewNotifier.kt` - one completion notification per note, ledger-backed so it never repeats;
  review state wins over the suggestions notification.
- `core/NoteBuddyCore.kt` - wires `CorrectionMemory` and picks the single completion notification.

### UI

- `ui/components/Status.kt` - `DisplayStatus.NEEDS_REVIEW`, `Note.needsReview()`, `Note.displayStatus()`.
- `ui/note/Review.kt` - `TurnReviewBlock` (original struck through beside highlighted replacements, per-change
  accept/reject, edit turn), `ChangeRow`, `StaleBadge`, `ProvisionalBadge`.
- `ui/note/NoteDetailScreen.kt` - review banner with Accept all and Finish review, review-aware turn rendering,
  provisional title badge. Opening a note never approves it; only Finish review does.
- `ui/note/Suggestions.kt` - stale badges on out-of-date summary and actions.
- `ui/settings/LearnedCorrectionsScreen.kt` + route/entry - inspect, edit and forget learned corrections.
- `ui/home/HomeScreen.kt` + `ui/components/Status.kt` - persistent Needs review badge and filter.

## Verification

Command (from the worktree's `app/android`):

```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug \
  --console=plain --max-workers=1 --project-dir "<worktree>/app/android"
```

Always pass `--project-dir`; otherwise the build resolves to a different worktree.

Result (after the gauntlet fix): core 173 tests, app 12 tests, 0 failures, 0 errors; `app-live-debug.apk`
builds. The `--rerun-tasks` pass was used to confirm real execution, not a cached result.

New tests: `ReviewLearningFlowTest` (end-to-end review to approval to learn to next-note hints, bulk exclusion,
edit-then-revoke, delete keeps vocabulary, long-transcript timings, enrichment race, malformed-correction
isolation), `CorrectionMemoryTest`, `TranscriptReviewEditorTest`, `TranscriptEnricherTest` additions,
`NoteCodecTest` additions, `ReviewDisplayTest`.

## Gauntlet fix: malformed correction anchors and damaged rows

The independent critic (docs commit `ab8ab2b`) reported two `CorrectionMemory` data-integrity defects. Both are
fixed at the narrowest responsible seams; the main review, bulk-exclusion, context-hint, race, raw-timing,
idempotency and journal behaviour is unchanged.

### Defect 1 (HIGH): cached row mutated before anchors were validated

Repro: a note whose approved review holds a correction with an out-of-range anchor (for example `start = 440`
on an 18-character turn). The old `learn` inserted the row into the cached list before computing the context
substring, so `raw.substring(...)` threw, the in-memory list was left mutated, and the never-reviewed entry
survived the next `save` and a cold reload.

Fix:
- `CorrectionMemory.learn` validates `start in 0..raw.length`, `end in start..raw.length`, and that
  `raw.substring(start, end) == original` before touching the cached rows. A malformed correction is skipped
  like every other rejectable change, so no partial mutation escapes and valid corrections in the same note
  still learn (row isolation).
- `NoteStore.reviewFrom` drops a correction whose anchor lies outside its turn or whose anchored text no
  longer matches raw. This keeps the loud invariant in `TranscriptReviewEditor.rebuild` intact (it is never
  reached with bad data) and stops a record written by another build from failing an otherwise valid review.
- `NotesRepositoryImpl.finishTranscriptReview` keeps calling `learn` directly: with validation at both the
  decode and learn seams a malformed correction can no longer throw, and a genuine IO failure still surfaces
  through the returned `Result` rather than being swallowed.

### Defect 2 (LOW-MEDIUM): one damaged row bricked the whole memory

Repro: a store row missing `original`/`replacement`, or with a wrong-typed key, made `getString` throw and
failed every subsequent `entries`/`hints`/`edit`/`forget`/`removeSource` call.

Fix: `entries`, `hints`, `apply`, `forget`, `edit` and `removeSource` read rows with `optString`/`optJSONArray`
and skip a damaged row instead of throwing. Valid rows are preserved, remain reachable from the inspect and
forget UI, and approved vocabulary is never silently rewritten or wiped.

### Tests added

- `CorrectionMemoryTest`: `farOffsetIsRejectedWithoutThrowingAndNeverLearns` (out-of-range anchor, then a
  valid note, then a cold `CorrectionMemory(dir)` reload sees only the valid entry),
  `reversedZeroLengthAndOversizedRangesAreRejected`, `anchorThatDoesNotMatchRawIsRejected`,
  `validCorrectionStillLearnsWhenAnotherCorrectionIsMalformed` (row isolation),
  `missingOrBlankKeysAreSkippedNotThrownAcrossEveryReadPath` (missing/blank/wrong-type keys interspersed with
  valid rows across `entries`, `hints`, `edit`, `forget`).
- `ReviewLearningFlowTest.malformedCorrectionDoesNotPoisonFinishReviewOrLeakVocabulary`: a real repository
  `finishTranscriptReview` over a note seeded with one valid and one out-of-range correction returns success,
  keeps the review approved, preserves the raw and approved wording, learns only the valid change, and a cold
  reload sees no leaked entry.

Fixed SHAs: latest on `feat/note-review-learning` (see `git log -1`); scoped WIP pushed before the long suite.

## Physical gates still pending (lead owns)

No device work was done here. Still to run on hardware:

- Install and launch `app-live-debug.apk`; confirm a real enrichment produces a review with struck-through
  originals and highlighted replacements.
- Confirm the single completion notification fires once and the Needs review badge persists; opening a note
  does not clear it.
- Confirm Finish review refreshes title/tags/summary/actions without rewriting approved wording, and that a
  later edit revokes approval and marks metadata stale.
- Confirm a deleted note drops excerpts while its vocabulary still hints later notes.

## Notes for the integrator

- Other builders own sharing, recording context and speakers in separate worktrees; this branch does not touch
  their files.
- Do not merge or release the treehouse lease; the worktree stays leased for follow-up.
- Base is `feat/note-context-speaker-library`, not `main`; retarget the PR when that branch lands.
