Refs #14

Draft worker PR for the mandatory transcript review and correction learning slice of the note
enrichment pipeline. Based on `feat/note-context-speaker-library`.

## Scope

- Raw/corrected codec state and legacy defaults; review round-trips through `NoteStore`.
- `TranscriptReviewEditor`: propose, decide, accept all, edit, approve; approval revoked on later edit.
- `TranscriptEnricher` now proposes corrections for review instead of silently applying them, and accepts
  approved-review hints as contextual guidance for later passes.
- `CorrectionMemory`: journal+snapshot durability, approved-and-individually-accepted learning only (bulk
  excluded), confirmed-person scoping, forget/edit/remove-source.
- `NotesRepositoryImpl` review, tag and learned-correction methods; enrichment race protection.
- `ProcessingQueueImpl` merge preserving manual title/tags and settled action states; review-dirty re-suggest.
- Review UI: struck-through originals beside highlighted replacements, per-change accept/reject, edit turn,
  Finish review banner, provisional and stale badges, persistent Needs review badge and filter.
- Learned corrections screen for inspecting, editing and forgetting entries.
- One completion notification per note, ledger-backed so it never repeats.

## Verification

From the worktree's `app/android`:

```
./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug \
  --console=plain --max-workers=1 --project-dir "<worktree>/app/android"
```

Result: core 169 tests, app 12 tests, 0 failures; `app-live-debug.apk` builds.

## Physical gates (pending, lead owns)

Device install, real enrichment producing a review, one-time notification, badge persistence, Finish review
refresh without rewriting approved wording, and delete-keeps-vocabulary. No device work done here.

Handoff: `docs/handoffs/review-learning.md`.
