# Handoff: audio + full transcript sharing (worker 4)

Branch: `feat/note-share-audio-transcript` (worktree 4), base `c2bf524`, stacked on
`feat/note-context-speaker-library`.
Draft PR: #17 (Refs #14; not Closes). Do not merge; physical gates are the lead's.
Plan: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` section 9.
Gates: `docs/gauntlet/ACCEPTANCE_GATES.md` Track B (B1-B8).

## Commits

- `009f1fd` wip: audio + full transcript sharing via FileProvider
- `68cf47a` test: prove audio+transcript export bytes and Unicode round-trip
- `ed3dfa9` docs: sharing handoff
- `35e8ac8` fix: status-aware completeness, applied-only appendix, mode-safe confirmation (gauntlet fix loop)

## Gauntlet fix loop (critic SHARING_CANDIDATE_REVIEW.md @ 3a83916)

Candidate fixed at `35e8ac8`. Reproduced blockers and fixes:

- BLOCKER-1 (B7): `hasCompleteTranscript` ignored status. Now requires a durable status via
  `isTranscriptStatusComplete` (READY, SUGGESTING only); TRANSCRIBING/DIARIZING/QUEUED/FAILED/
  ON_DEVICE/TRANSFERRING/RECORDING with partial ASR are never complete. Test iterates every
  `NoteStatus` enum and pins the exact expected verdict; `allNoteStatusesAreClassified` guards new values.
- BLOCKER-2 (B6): appendix printed PENDING as applied. Now only ACCEPTED/MANUAL/BULK_ACCEPTED under
  "Corrections applied"; PENDING in a separate "Proposed corrections (not applied, unreviewed)";
  REJECTED hidden. Tests cover pending/rejected/bulk/accepted/manual and a pending-only appendix.
- BLOCKER-3 (B4): confirmation hard-coded AUDIO_AND_TRANSCRIPT and was sticky. New pure
  `ShareSheetState` remembers the exact requested mode (ZIP stays ZIP), refuses unavailable modes,
  and drops stale confirmations via `syncState` when the note loses its transcript or fails.
  `ShareNoteSheet` delegates to it. 9 unit tests.
- BLOCKER-4 (biggest gap): share entry was gated on `note.transcript != null`, so explicit audio-only
  was unreachable. New `NoteShareExport.hasStableAudio` (path present and status != RECORDING) gates the
  toolbar and MoreSheet row; Markdown-only export stays gated on transcript. `ShareCandidateSmokeTest`
  drives every status through the real planner and asserts the audio-only path.
- BLOCKER-5 (B1-DEP): `ShareContext` documented as an unwired dependency seam; both callers pass null
  on purpose; renderer emits `Recorded: unknown` and omits coordinates rather than inventing them.

Critic-confirmed passes preserved: exact audio bytes, Unicode round-trip, ZIP two-entry readback,
FileProvider scope/grants, no embeddings/personId leak, Markdown regression.

## What landed

Core (pure, JVM-tested, `core/src/main/kotlin/app/notebuddy/core/store/`):

- `NoteShareExport` - renders the reader-facing UTF-8 transcript: title, summary, tags, proposed
  actions + state, speaker labels, turn timestamps, recording time, reader context (timezone,
  coordinates, accuracy, fix age, approximate flag, nearby address + provider). `UNREVIEWED` label
  + warning when `review?.approved != true`. Optional original-and-corrections appendix. Reads only
  reader-facing fields; never serializes `voiceEmbedding`, `personId` or embedding model.
- `NoteSharePlanner` - attachment set + mode selection. No silent omission: no transcript means no
  "complete" share (audio-only is explicit opt-in), ZIP is a user choice, missing/empty audio and
  insufficient space block.
- `ShareFileStager` - byte-complete audio copy (fails on truncation), UTF-8 transcript write,
  two-entry ZIP. Pure, so exported bytes are read back in tests.

Android (`app/`):

- `AndroidManifest.xml` + `res/xml/file_paths.xml` - read-only FileProvider
  (`${applicationId}.share.fileprovider`), `exported="false"`, root scoped to `cache/share-exports/`.
  Private note store is never a provider root.
- `app/.../share/NoteShareManager.kt` - stages each share into an immutable per-share dir off the UI
  thread, maps to content URIs, builds `ACTION_SEND_MULTIPLE` with `ClipData` per-item read grants.
  `pruneOldExports` keeps dirs < 30 min so in-flight deliveries survive.
- `app/.../ui/note/ShareNoteSheet.kt` - share UI: audio + transcript, ZIP (compatibility), audio-only
  (only when no transcript), appendix toggle; unreviewed confirmation.
- `NoteDetailScreen.kt` - minimal edit: toolbar share button + one `MoreSheet` row open
  `ShareNoteSheet`; Markdown-only export kept separate.

## Test evidence

Command (from `app/android`):

```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1
```

Result: `BUILD SUCCESSFUL`. Full suite `:core:testDebugUnitTest :app:testLiveDebugUnitTest`:
197 tests, 0 failures, 0 errors (post-fix, `35e8ac8`).

- `NoteShareExportTest` 21/21, `NoteSharePlanTest` 13/13, `ShareExportSmokeTest` 4/4,
  `ShareSheetStateTest` 9/9, `ShareCandidateSmokeTest` 3/3 pass (app live unit tests).
- Smoke proves: byte-identical audio (SHA-256 + array equality), full CJK/emoji/accents round-trip,
  ZIP exactly two entries with identical bytes, and no voiceprint/personId/embedding-model string in
  any reader-facing artifact. Non-AI-slop run is not claimed; this is the JVM-runnable half.

## Baseline compile fixes (narrow, for lead dedup)

`c2bf524` did not compile (critic C1/C2). Applied only these, no feature work in review files:

1. `NoteBuddyCore.kt` - `app.notebuddy.core.speaker.SpeakerLibrary` was shadowed by the `Context app`
   receiver; now `import` + short class name.
2. `CorrectionMemory.kt` - `transcript.review` cannot smart-cast across modules; bound to a local `val`.

The review worker owns those files; lead should de-duplicate before merge.

## Remaining gates (not mine to prove)

- B1: real WhatsApp receipt of both attachments on a physical Pixel. PENDING. Intent construction is
  not evidence.
- B3: on-device confirmation that only `content://` URIs are granted and the provider is not reachable
  externally. Code is correct but unrun on device.
- B5: re-confirm on the assembled APK that `NoteCodec`'s stored `voiceEmbedding` never reaches an
  export. JVM test proves the renderer/stager; the on-device artifact is PENDING.
- B8: equal-viewport UI screenshots.
- `ShareContext` is a seam only. The context worker fills recording-start time/location; the lead
  wires it into `NoteShareExport.renderTranscript(note, context, appendix)`.
