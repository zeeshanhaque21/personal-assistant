## What

Combined **audio + complete UTF-8 transcript** sharing from the note screen, per the approved
`docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` section 9. Opens Android's system share sheet
(`ACTION_SEND_MULTIPLE`) with read-only `FileProvider` temporary grants. Existing Markdown-only
export stays a separate option.

Refs #14. Based on `feat/note-context-speaker-library`. Draft: physical WhatsApp receipt is the
lead's gate.

## Core (pure, JVM-tested)

- `NoteShareExport` - renders the reader-facing transcript document: title, summary, tags, proposed
  actions with state, speaker labels, turn timestamps, recording time, and all available reader
  context (timezone, coordinates, accuracy, fix age, approximate flag, nearby address + provider).
  Unreviewed notes get an `UNREVIEWED` label and warning. Optional original-and-corrections appendix.
  Never emits `voiceEmbedding`, `personId`, embedding model or any internal field.
- `NoteSharePlanner` - decides attachment set and mode. A note with no complete transcript is never
  presented as a complete share; audio-only is explicit opt-in; ZIP fallback is a user choice, never
  an automatic downgrade. Blocks on missing/empty audio and insufficient staging space.
- `ShareFileStager` - copies audio byte-for-byte (or fails), writes the transcript as UTF-8, builds a
  two-entry ZIP. Pure so the exact bytes a receiver gets can be read back.

## Android

- Read-only `FileProvider` (`${applicationId}.share.fileprovider`), `exported="false"`, paths scoped
  to `cache/share-exports/` only. The private note store is never a provider root.
- `NoteShareManager` stages each share into an immutable per-share directory off the UI thread, maps
  files to content URIs, and builds the intent with `ClipData` per-item read grants.
- `pruneOldExports` keeps directories younger than 30 min so an in-flight delivery is never deleted.
- `ShareNoteSheet` offers: audio + transcript, ZIP (compatibility), audio-only (only when no
  transcript), and the original/corrections toggle. Unreviewed notes require an explicit confirmation.

## Proof

`JAVA_HOME=...zulu-17... ANDROID_HOME=... ./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1` - BUILD SUCCESSFUL.
Full unit suite (core + app live): 207 tests, 0 failures, 0 errors, 2 pre-existing skips.

- `NoteShareExportTest` 24, `NoteSharePlanTest` 15, `ShareExportSmokeTest` 6, `ShareSheetStateTest` 12,
  `ShareCandidateSmokeTest` 3 - all pass.
- Smoke: fixture WAV + Unicode transcript; byte-identical audio (SHA-256 + array equality);
  full CJK/emoji/accents round-trip; ZIP exactly two entries with identical bytes; no
  voiceprint/personId/embedding-model string in any reader-facing artifact.

## Gauntlet fix loop v1 (critic `SHARING_CANDIDATE_REVIEW.md` @ 3a83916, fixed at 35e8ac8)

- B7: `hasCompleteTranscript` is now status-aware (READY/SUGGESTING only); a `NoteStatus`-iterating test
  pins the verdict for every enum value. Partial ASR on TRANSCRIBING/DIARIZING/QUEUED/FAILED is not complete.
- B6: appendix lists only ACCEPTED/MANUAL/BULK_ACCEPTED as applied; PENDING is a separate "not applied"
  section; REJECTED hidden.
- B4: the confirmation keeps the exact requested mode through the unreviewed warning (ZIP stays ZIP) and
  drops stale confirmations.
- B7 entry gap: share is reachable when stable audio exists, so explicit audio-only works while the
  transcript is pending; Markdown-only export stays transcript-gated.
- B1-DEP: `ShareContext` is a documented unwired seam; callers pass null; no fabricated coordinates.

## Gauntlet fix loop v2 (critic `SHARING_CANDIDATE_REVIEW_V2.md` @ 6632462, software PASS; fixed at 4ff4695)

- Finding 1 (fail-closed audio): `hasStableAudio` was status+path only. Now a cheap UI gate
  (`isAudioStatusFinalized`: finalized status set, rejecting RECORDING/ON_DEVICE/TRANSFERRING) plus an I/O
  `validateAudioFile` that rejects missing/non-regular/empty/truncated files and `.part`/`.tmp`/`.partial`
  temp artifacts. `launchShare` validates off the UI thread before planning; `ShareFileStager` re-validates
  before copying, so a check-to-copy race fails closed rather than silently omitting audio.
- Finding 2 (fail-closed planner): AUDIO_ONLY now requires a real attachment and returns a specific blocked
  reason if the file vanished mid-sheet, instead of an empty-but-unblocked plan.
- Finding 3 (claim accuracy): removed the test-only `ShareSheetState` instance. The shipped seam is now the
  tested one: `ShareSheetState` is an `object` with `request`/`isModeAvailable`/`resolvePending`, and
  `ShareNoteSheet`'s inline guard calls `resolvePending`. Tests exercise the real flow.

## Baseline compile fixes (narrow, record for lead dedup)

Critic found `c2bf524` did not compile. Two minimal fixes applied (no feature work in review files):

1. `NoteBuddyCore.kt`: `app.notebuddy.core.speaker.SpeakerLibrary` was shadowed by the `Context app`
   receiver - now an import + short class name.
2. `CorrectionMemory.kt`: `transcript.review` cannot smart-cast across modules - bound to a local `val`.

The review worker owns these core files; lead should de-duplicate.

## Not done (lead gates)

- Real WhatsApp receipt of both attachments on a physical device (gate B1).
- Recording-context metadata (`ShareContext`) is a seam only; the context worker fills it and the
  lead wires it into the renderer.
- UI A/B screenshots (gate B8).
