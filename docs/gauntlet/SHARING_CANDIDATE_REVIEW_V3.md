# Sharing candidate - independent critic review v3

Critic: independent, read-only on app/core/domain source, config and tests. Owned artifacts: this file and the
isolated harness `build/gauntlet/ShareCriticV3.java` (gitignored). Candidate: **4ff4695** (docs commit
**90c6a38**), builder PR #17, worktree `.../personal-assistant-4ce813/12/personal-assistant`, branch
`docs/share-candidate-gauntlet-v3`. Reference: approved plan section 9, `docs/gauntlet/ACCEPTANCE_GATES.md`
Track B, and prior critic `git show 6632462:docs/gauntlet/SHARING_CANDIDATE_REVIEW_V2.md`. Diff under review:
**35e8ac8..4ff4695**.

Verdict: **software PASS.** Every V2 finding is verifiably fixed in the candidate, and the shipped seams are
now the tested seams. One LOW documentation-accuracy defect (stale test counts) and the standing
physical/dependency gates remain PENDING. No blind UI verdict is given.

## What I actually executed (not the builder's fixtures)

Independent JVM harness `build/gauntlet/ShareCriticV3.java` (package `app.notebuddy.ui.note`), compiled
against the REAL compiled candidate classes produced by this build:

- `app/android/core/build/intermediates/runtime_library_classes_dir/debug/bundleLibRuntimeToDirDebug/...`
  (`NoteShareExport`, `NoteSharePlanner`, `ShareFileStager`, `NoteSharePlan`)
- `app/android/domain/build/classes/kotlin/main/...` (Note, Transcript, Speaker, enums, corrections)
- `app/android/app/build/intermediates/built_in_kotlinc/liveDebug/compileLiveDebugKotlin/classes/...`
  (`ShareSheetState`)

Result: **60 checks, 0 fail.** Generated an 8 kHz/16-bit PCM WAV fixture, a non-WAV `.m4a`, a 20000-sample
WAV, and a Unicode/spoofed-secret note.

Gradle (the required representative smoke + full unit suite), JAVA_HOME zulu-17, ANDROID_HOME set,
`--max-workers=1`:

- `:core:testDebugUnitTest` -> **185 tests, 0 failures, 0 errors, 2 skipped** (pre-existing LLM probe skips:
  `ModelTypePatchProbeTest`, `TemplateDumpProbeTest`; unrelated to sharing).
- `:app:testLiveDebugUnitTest` -> **22 tests, 0 failures** (`ShareSheetStateTest` 12, `ShareCandidateSmokeTest` 3,
  `DayGroupingTest` 7).
- `:app:assembleLiveDebug` -> **BUILD SUCCESSFUL**; `app/build/outputs/apk/live/debug/app-live-debug.apk` produced.

Share-specific suites (from the JUnit XML, not the builder's prose): `NoteShareExportTest` 24, `NoteSharePlanTest`
15, `ShareExportSmokeTest` 6, `ShareSheetStateTest` 12, `ShareCandidateSmokeTest` 3 - all pass. All share tests
are deterministic (no wall-clock, random, sleep).

## V2 findings retested against the compiled candidate

| V2 finding | Retest result | Evidence (repro) |
|---|---|---|
| Finding 1 (LOW latent): `hasStableAudio` status+path only; accepted ON_DEVICE/TRANSFERRING and `.part` | **FIXED** | `NoteShareExport.isAudioStatusFinalized` excludes RECORDING/ON_DEVICE/TRANSFERRING; `validateAudioFile` rejects `.part`/`.tmp`/`.partial`/`.crdownload`, missing, non-regular, empty and `<=44`-byte files. Harness: all 9 statuses classified; all temp suffixes and missing/empty/44-byte rejected; real `.wav` and non-WAV `.m4a` accepted with correct size. |
| Finding 2 (LOW reachable): AUDIO_ONLY could yield `blockedReason=null` with empty attachments | **FIXED** | `NoteSharePlan.kt` AUDIO_ONLY branch now requires a real attachment, else blocks with a specific reason. Harness: vanished file -> `blockedReason` set, `attachments` empty, `audioOnly=false`, and `ShareFileStager.stage` throws (no empty success). |
| Finding 3 (MEDIUM claim-accuracy/dead code): the `ShareSheetState` instance and `syncState` were unused in production | **FIXED** | `ShareSheetState` is now an `object` exposing `request`/`isModeAvailable`/`resolvePending`; `syncState`, `confirm`, `cancel`, `requestShare` are gone. `ShareNoteSheet.kt:83,93` call `resolvePending` and `request` on recomposition - grep of `*.kt` confirms the shipped UI is the caller. Tests target the same functions. |

Preserved passes re-verified independently (not from builder fixtures): audio byte-identical to source
(SHA-256 + length), full Unicode round-trip in `.txt` and inside the ZIP entry, ZIP exactly two entries with
byte-count match, no `person-secret`/`campplus-secret`/`0.5` embedding leak in any reader-facing artifact,
`isTranscriptStatusComplete` only READY/SUGGESTING, appendix applied-only (ACCEPTED under "Corrections
applied", PENDING under "Proposed corrections (not applied, unreviewed)", REJECTED hidden). Markdown-only
baseline `MarkdownExport.kt` unchanged since 95b2dfa (`git diff` empty).

## Task checks

- **Compiled smoke before broad suite**: ran the independent harness first (60/60), then the Gradle suite.
- **Finalized status gates**: pinned for every `NoteStatus`; two tests (`NoteShareExportTest`, `ShareCandidateSmokeTest`)
  iterate the enum so a new value cannot slip through unclassified.
- **Missing/empty/nonregular/truncated WAV/temp suffixes**: rejected by `validateAudioFile`; harness + unit tests agree.
- **Disappearance between planner/stager and during copy**: planner fails closed on the vanish path; the stager
  re-validates in `copyAudio` and throws on a vanished/temp/over-header file, leaving no non-empty partial
  artifact (harness confirmed the stage dir stays empty). The copy loop also enforces
  `target.length() == source.length()` and deletes the target on short read - a truncated copy cannot be returned.
- **AUDIO_ONLY never success with zero attachments**: enforced in the planner and re-enforced by the stager throw.
- **Valid real WAV and non-WAV supported audio accepted**: non-empty `.wav` and `.m4a` both `Usable`; no
  unnecessary extension-based rejection (size-based).
- **Byte-identical exports/ZIP**: verified (SHA-256 + array equality; ZIP audio entry byte count equals source).
- **I/O validation off the main thread**: `launchShare` runs `validateAudioFile` + `NoteSharePlanner.plan` inside
  `withContext(Dispatchers.IO)`; `NoteShareManager.stage` also pins `Dispatchers.IO`. Confirmed in source.
- **Shipped Compose calls the tested seams**: `ShareNoteSheet` calls `ShareSheetState.request` (tap routing),
  `isModeAvailable` (via request), and `resolvePending` (recomposition guard). The features the tests exercise
  are the features the composable invokes.
- **ZIP cancel/reopen/review-change cannot retain obsolete approval**: `resolvePending` drops a pending
  confirmation on the next recomposition whenever its mode is no longer available (transcript lost or audio
  unavailable). Harness drove ZIP-cancel/reopen/review-change sequences. **Caveat: these are pure-function
  state-transition checks. They do NOT prove that physical Compose events fire in the sequence the tests
  model - that is the standing physical/dependency gate, not a software claim.**
- **Unchanged Unicode/privacy/provider/Markdown semantics**: re-verified, no regression.

## Findings

### Finding 1 (LOW, documentation accuracy): handoff test counts are stale
`docs/handoffs/sharing.md:130-133` and the corresponding `sharing-pr-body.md` block still state
"197 tests" and "`NoteShareExportTest` 21/21, `NoteSharePlanTest` 13/13, `ShareExportSmokeTest` 4/4,
`ShareSheetStateTest` 9/9". The candidate at 4ff4695 actually ships 207 tests (185 core + 22 app) across
24/15/6/12/3 in those suites. The newer "Gauntlet fix loop v2" section (sharing.md:45-64) is correct and even
marks the superseded wording at line 34; the older "What landed" block was left un-refreshed.
Minimum fix: update the two count lines to the 4ff4695 numbers (or delete the superseded block), so the
handoff cannot be read as describing an earlier commit. No software impact.

### Non-finding (recorded for lead): `hasStableAudio` is still a cheap path+status gate
This is intentional and documented (`NoteShareExport.hasStableAudio` KDoc: "deliberately NOT proof that the
file is present"). Actual stability is proven by `validateAudioFile` off the UI thread and re-proven by the
stager. The V2 "biggest gap" is therefore closed by composition, not by making the cheap gate do I/O; I
verified the composition rather than re-flagging the cheap gate.

## Physical / dependency gates still PENDING (lead must execute; intent does not prove them)

- B1 actual WhatsApp receipt of both attachments, on-device audio playback, readable UTF-8 transcript.
- B3 live runtime grant to a real receiving app and denied-recipient inspection of the intent.
- B8 two real share UIs at an equal viewport, labels stripped.
- B1-DEP recording context (time/coords/address) once the context track wires `ShareContext`.
- Context export wiring, and the WhatsApp/live-grant/equal-viewport screenshot evidence, remain PENDING per the
  task brief.

## Verdict

**Software PASS at candidate 4ff4695 (docs 90c6a38), PR #17.** All V2 findings fixed and independently
reproduced against the compiled classes; the shipped Compose seam is the tested seam; fail-closed behaviour on
missing/empty/temp/vanished/truncated audio is proven and leaves no corrupt or partial artifact. One LOW
documentation-count defect, no software defect. Physical/dependency gates remain with the lead.

## Verification recipe

```
# from app/android
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug \
  --console=plain --max-workers=1
```

Independent harness (real compiled classes):
`build/gauntlet/ShareCriticV3.java`, classpath = core runtime classes dir + domain main classes + app
liveDebug Kotlin classes + kotlin-stdlib; run `app.notebuddy.ui.note.ShareCriticV3` -> `TOTAL pass=60 fail=0`.
