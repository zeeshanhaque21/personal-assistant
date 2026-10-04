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
- `da2e1cc` docs: record gauntlet fix loop
- `4ff4695` fix: fail-closed audio validation and shipped-seam state tests (gauntlet fix loop v2)

Candidate after v2 fixes: **`4ff4695`**.

## Gauntlet fix loop (critic SHARING_CANDIDATE_REVIEW.md @ 3a83916)

Candidate fixed at `35e8ac8`. Reproduced blockers and fixes:

- BLOCKER-1 (B7): `hasCompleteTranscript` ignored status. Now requires a durable status via
  `isTranscriptStatusComplete` (READY, SUGGESTING only); TRANSCRIBING/DIARIZING/QUEUED/FAILED/
  ON_DEVICE/TRANSFERRING/RECORDING with partial ASR are never complete. Test iterates every
  `NoteStatus` enum and pins the exact expected verdict; `allNoteStatusesAreClassified` guards new values.
- BLOCKER-2 (B6): appendix printed PENDING as applied. Now only ACCEPTED/MANUAL/BULK_ACCEPTED under
  "Corrections applied"; PENDING in a separate "Proposed corrections (not applied, unreviewed)";
  REJECTED hidden. Tests cover pending/rejected/bulk/accepted/manual and a pending-only appendix.
- BLOCKER-3 (B4): confirmation hard-coded AUDIO_AND_TRANSCRIPT and was sticky. The shipped UI now keeps
  the exact requested mode via the stateless `ShareSheetState.request` (returns
  `ConfirmUnreviewed(mode)` with the mode intact; ZIP stays ZIP) and resets a stale confirmation through
  `ShareSheetState.resolvePending`, called inline on recomposition. Superseded wording below.
- BLOCKER-4 (biggest gap): share entry was gated on `note.transcript != null`, so explicit audio-only
  was unreachable. `NoteShareExport.hasStableAudio` gates the toolbar and MoreSheet row; Markdown-only
  export stays gated on transcript. `ShareCandidateSmokeTest` drives every status through the real planner
  and asserts the audio-only path.
- BLOCKER-5 (B1-DEP): `ShareContext` documented as an unwired dependency seam; both callers pass null
  on purpose; renderer emits `Recorded: unknown` and omits coordinates rather than inventing them.

Critic-confirmed passes preserved: exact audio bytes, Unicode round-trip, ZIP two-entry readback,
FileProvider scope/grants, no embeddings/personId leak, Markdown regression.

## Gauntlet fix loop v2 (critic SHARING_CANDIDATE_REVIEW_V2.md @ 6632462)

Software PASS on all v1 blockers. Fixed the three remaining v2 findings at `4ff4695`:

- Finding 1 (LOW, latent): `hasStableAudio` was status+path only, accepting ON_DEVICE/TRANSFERRING and
  `.part` paths. Now split into a cheap UI gate `isAudioStatusFinalized` (finalized status set:
  QUEUED/TRANSCRIBING/DIARIZING/SUGGESTING/READY/FAILED; rejects RECORDING/ON_DEVICE/TRANSFERRING) plus
  an I/O `validateAudioFile` that rejects missing/non-regular/empty/truncated files and temp artifacts
  (`.part`/`.tmp`/`.partial`/`.crdownload`). `launchShare` validates the real file off the UI thread before
  planning; `ShareFileStager.copyAudio` re-validates before copying, so a check-to-copy race fails closed
  instead of silently omitting audio. Tested per status and per missing/empty/temp file.
- Finding 2 (LOW, reachable): the AUDIO_ONLY planner could return `blockedReason=null` with empty
  attachments if the file vanished mid-sheet. It now requires a real attachment and fails closed with a
  specific reason. Tested with audioExists=false between sheet and planner/stager.
- Finding 3 (MEDIUM, claim accuracy / dead code): the `ShareSheetState` instance class
  (`requestShare`/`confirm`/`cancel`/`syncState`) was test-only; production used the stateless companion
  plus an inline guard, so the v1 claim "`ShareNoteSheet` delegates to it" overstated the wiring. The
  unused instance was removed; `ShareSheetState` is now an `object` exposing the exact shipped seam
  (`request`, `isModeAvailable`, `resolvePending`) and `ShareNoteSheet`'s inline guard calls
  `resolvePending`. Tests cover the real flow: ZIP survives confirmation, cancel resets, note/review
  change drops the pending confirmation, and unavailable modes are refused.

Preserved and re-verified: exact audio bytes, Unicode round-trip, two-entry ZIP, FileProvider scope/grants,
no embeddings/personId leak, Markdown regression.

## Verification (post-v2, `4ff4695`)

```
cd app/android
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug \
  --console=plain --max-workers=1
# BUILD SUCCESSFUL; APK at app/build/outputs/apk/live/debug/app-live-debug.apk
```

Full unit suite: **207 tests, 0 failures, 0 errors, 2 pre-existing skips**.
Share-specific: `NoteShareExportTest` 24, `NoteSharePlanTest` 15, `ShareExportSmokeTest` 6,
`ShareSheetStateTest` 12, `ShareCandidateSmokeTest` 3 - all pass.

## Physical / dependency gates still PENDING (lead)

B1 WhatsApp physical receipt + on-device playback, B3 live runtime grant inspection, B8 A/B UI screenshots,
and B1-DEP recording-context wiring. No fabricated coordinates; callers pass `null` until the context track
supplies values.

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
