# Handoff: audio + full transcript sharing (worker 4)

Branch: `feat/note-share-audio-transcript` (worktree 4), base `c2bf524`, stacked on
`feat/note-context-speaker-library`.
Draft PR: #17 (Refs #14; not Closes). Do not merge; physical gates are the lead's.
Plan: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` section 9.
Gates: `docs/gauntlet/ACCEPTANCE_GATES.md` Track B (B1-B8).

## Commits

- `009f1fd` wip: audio + full transcript sharing via FileProvider
- `68cf47a` test: prove audio+transcript export bytes and Unicode round-trip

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

Result: `BUILD SUCCESSFUL`.

- `NoteShareExportTest` 15/15, `NoteSharePlanTest` 9/9, `ShareExportSmokeTest` 4/4 pass.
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
