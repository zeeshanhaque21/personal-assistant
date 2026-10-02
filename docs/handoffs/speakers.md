# Handoff: Pixel-local speaker identity (issue #14)

Worker branch: `feat/note-speaker-library-ui`
Worker PR: #18 (draft), base `feat/note-context-speaker-library` (integration PR #15)
Base commit this work builds on: `c2bf524` (reviewed scaffold, PR #16)
Worker commit: `3e18a06`
Issue: #14

## Scope landed
- `ui/settings/SpeakerLibraryScreen.kt` - manage remembered people: forget voices (keeps
  the name, stops matching), forget person (name + every example), clear the whole library.
- `ui/note/IdentifySpeakerSheet.kt` + `NoteDetailScreen.kt` `IdentityCard` - per-note naming,
  explicit "remember this voice", plays the short isolated excerpt; per-note label still works
  when the voice model is absent (clear "no recognized voice" message).
- `core/actions/SpeakerNotifier.kt` - one actionable notification per note (same id, replaces),
  not an endless stack; wired from `NoteBuddyCore.onSuggestions`.
- `ui/home/HomeScreen.kt` - pending-voices banner opening the first affected note.
- `ui/nav/Navigator.kt` + `NoteBuddyRoot.kt` + `SettingsScreen.kt` - `Route.SpeakerLibrary`
  registered with a back stack to Settings, entry row under a new "Voices" section.
- `res/xml/data_extraction_rules.xml` + `res/xml/backup_rules.xml` + manifest attrs -
  cloud-backup excludes voiceprints, correction memory, credentials and the notes dir.

## Identity rules and where they live
- `core/speaker/SpeakerLibrary.kt` - confirmed examples keyed by `(source, model)`; one
  recording = one example per person; `MATCH_THRESHOLD`/`MATCH_MARGIN` gates plus a minimum of
  two independent sources before any suggestion; strict model-id + dimension isolation; results
  stay provisional `MATCHED`; corruption is quarantined (`*.corrupt-<ts>`), never deleted;
  `removeSource` / `forgetPerson` / `forgetVoices` / `clear`.
- `core/speaker/SpeakerVoices.kt` - injectable `Extractor`; rejects silent/short/overlapping
  turns; bounded isolated samples; size + SHA256 model check; finite, normalized embeddings;
  failure degrades to `UNAVAILABLE`.
- `core/notes/NotesRepositoryImpl.kt` - `sourceKey(note)`, delete prunes that recording's
  examples, forget person unlinks notes (clears personId/identity, keeps labels).
- `core/queue/ProcessingQueueImpl.kt` - identity runs independently of the transcript LLM and a
  fresh provisional match never overwrites a user-confirmed name.

## Base compile fixes applied (record SHAs for lead dedup)
The review/learning worker was assigned the two base compile blockers; they blocked this
isolated build, so the same minimal fixes were applied here. Recorded for deduplication:
- `core/NoteBuddyCore.kt` - `app.notebuddy...SpeakerLibrary` shadowed by the `Context app`
  parameter; replaced with an import + `SpeakerLibrary(...)` (also added the `SpeakerNotifier`
  import). Touches also the C1 site named in the critique.
- `core/llm/CorrectionMemory.kt` - `review` is a cross-module property that cannot be smart
  cast; hoisted to a local `val review = transcript.review ?: return@withLock`.
These are the only two files outside the speaker feature touched for compilation; no review
semantics were altered.

## Verification (no adb, no device, no phone inference)
Command:
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=$HOME/Library/Android/sdk \
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug \
  --rerun-tasks --console=plain --max-workers=1
```
Result: **BUILD SUCCESSFUL**.
- `:core` suite: **156 tests, 0 failures, 0 errors, 2 skipped** (26 suites).
- New tests (18, all passing):
  - `core/src/test/.../speaker/SpeakerLibraryTest.kt` (11): same-recording confirm is one
    example; two independent sources required and match is provisional; duplicate names get
    distinct ids; ambiguous match stays unknown; model/dimension mismatch never matches; delete
    drops one recording's examples but keeps the person; forget voices keeps the name; corrupt
    file quarantined not wiped; reload survives; empty name rejected.
  - `core/src/test/.../speaker/SpeakerVoicesTest.kt` (5): short/overlapping and silent audio
    never embed; non-finite discarded; unavailable model degrades without guessing; normalize
    rejects degenerate input.
  - `core/src/test/.../store/SpeakerPrivacyTest.kt` (2): markdown export never contains the
    embedding, model id or person id; the library file only holds confirmed examples.

## Reproduce the speaker tests only
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=$HOME/Library/Android/sdk \
./gradlew :core:testDebugUnitTest --tests 'app.notebuddy.core.speaker.*' \
  --console=plain --max-workers=1
```

## Production-interface change
`SpeakerVoices.extract(audio, model, transcript)` gained an optional trailing
`modelIsReady: Boolean = true` used only by tests to bypass the pinned-model SHA check; the
production call site is unchanged.

## Pending physical gates (not run here)
- Empirical match accuracy must be measured on **physical known-person recordings**; the
  `0.80 / 0.12` gates are uncalibrated starting values and no synthetic accuracy is claimed.
- Device/emulator UI run (notification tap-through, excerpt playback, library screen on a real
  screen) has not been performed - UI is compile-verified only.
- The shipping export path is owned by the sharing builder; only the privacy guarantee is
  tested here.
- Corrections from critic review: independence is enforced by the source key (tested), and the
  review/learning semantics are untouched.
