# Speaker Candidate Review V4

Fresh, independent, harsh critic pass on the speaker persisted-lifecycle candidate.
This review was produced in leased worktree `14/personal-assistant` on branch `docs/speaker-candidate-gauntlet-v4`,
with product source, config and tests treated as READ ONLY.
Every claim below is compiled, executable evidence reproduced in this worktree. No builder test output is
reused as evidence; the candidate's own tests were only run to establish a baseline, and the gate is my own
independently written falsifier.

## Candidate Under Review

| Field | Value |
|---|---|
| Candidate HEAD | `2e33063dc8323d0e0faa78058c3e337152220485` |
| Fix under test | `2b8fa5d` (atomic consent commit, verified ancestor of HEAD) |
| Prior review | `b161fce:docs/gauntlet/SPEAKER_CANDIDATE_REVIEW_V3.md` (FAIL: CRITIC-C5 deletion race) |
| Branch | `docs/speaker-candidate-gauntlet-v4` |
| Review worktree | `14/personal-assistant` |
| PR | #18 |
| Index graph | `notebuddy-speaker-race-critic-v4` |

## Verdict

**Software verdict: PASS** for the persisted speaker lifecycle covered by this candidate, including the
CRITIC-C5 deletion race the previous review failed.

Sixteen independently authored falsifiers, built from the acceptance gates and the reviewer's own reproduction
design (not copied from the builder's `SpeakerConsentRaceSpikeTest` or the V3 falsifier), all pass against the
real `NotesRepositoryImpl` + `NoteStore` + `SpeakerLibrary` persisted topology, including real drop-and-reload
of every in-memory object between steps. No independent product defect was found in the changed paths.

Hardware / calibration verdict: **PENDING** (no device, no adb, no permissions, no real model batch, no cloud).

## Environment

```text
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk
CWD=app/android
```

## Independent Evidence

### E1 - Representative smoke first (required order)

Before the full recipe and before writing my own falsifier, the existing persisted-lifecycle race tests were
run as the representative end-to-end smoke, to establish the baseline and confirm the new-code paths execute:

```text
./gradlew :core:testDebugUnitTest \
  --tests 'app.notebuddy.core.notes.SpeakerConsentRaceSpikeTest' \
  --tests 'app.notebuddy.core.notes.CriticV3FalsifierTest' \
  --console=plain --max-workers=1 --rerun-tasks
Result: BUILD SUCCESSFUL (5 + 5 tests, 0 failures)
```

Instrumented output confirmed both the builder spike and the V3 falsifier now report the fixed behaviour,
including the CRITIC-C5 case flipping to the corrected values:

```text
SPIKE race control    inIndex=true  onDisk=true  evidence=1  ok=true
SPIKE c5 post-consent inIndex=false onDisk=false evidence=0  ok=false
SPIKE c5b              inIndex=false onDisk=false evidence=0  ok=false
SPIKE c5c title='Renamed during consent' name='Eve' identity=CONFIRMED evidence=1
SPIKE c5d              evidence=0  identity=UNKNOWN
CRITIC-C5 noteGoneAfterConsent=true people=0 examples=0 resultOk=false
```

This is a baseline only: those are the candidate's own and the prior critic's tests, so they cannot by
themselves certify the candidate. The gate is E2.

### E2 - Independent falsifier (the actual gate)

I wrote my own falsifier, `CriticV4FalsifierTest` (16 cases), from the acceptance gates, exercising the real
persisted topology, with an actual drop-and-reload of the store and library between steps for the
resurrection checks:

```text
./gradlew :core:testDebugUnitTest --tests 'app.notebuddy.core.notes.CriticV4FalsifierTest' \
  --console=plain --max-workers=1 --rerun-tasks
Result: 16 tests, 0 skipped, 0 failures, 0 errors
```

| # | Case | Asserts | Result |
|---|---|---|---|
| D1 | `deleteDuringRecomputeNoResurrectionAcrossReload` | delete parked during recompute; note absent live AND after real reload; no example; truthful failure | PASS |
| D2 | `concurrentTitleAndReviewEditsPreserved` | concurrent title + tag edits survive; consent still applies to the same target | PASS |
| D3 | `forgetVoicesDuringSuspendWins` | forget-voices wins; no re-inserted example; no CONFIRMED claim | PASS |
| D4 | `forgetPersonDuringSuspendWins...` | forget-person wins; a later enroll to the gone person id fails honestly, person not recreated | PASS |
| D5 | `clearDuringSuspendWinsAcrossReload` | library-wide clear wins; empty across reload; personId cleared | PASS |
| D6 | `cancellationNotSwallowedAndNoLockLeak` | cancelled consent reports cancelled; follow-up delete + consent on same repo complete under timeout (no leaked lock) | PASS |
| D7 | `productionDefaultSeamNotSubstitutedByFixture` | `voiceRecompute=null` truly uses the production default; null model AND missing model file both degrade to LABELED, no person | PASS |
| D8 | `sharedContentProvenanceDeletionIsHonest` | identical audio does not double-count; deleting one of two sharers keeps the example; deleting the last drops it | PASS |
| D9 | `noEmbeddingPersistedInNoteRecord` | `note.json` carries no `voiceEmbedding` and no raw vector values; the library file does | PASS |
| D10 | `consentSurvivesReloadAndStaleDowngrades` | consent survives restart; stale CONFIRMED with wiped library downgrades to LABELED on load | PASS |
| D11 | `consentAbortsWhenTargetSpeakerGone` | a re-diarization that removes the target speaker aborts consent; no evidence | PASS |
| D12 | `modelVersionMismatchNeverMatches` | a mismatched embedding model is never auto-matched and carries no personId | PASS |
| D13 | `consentAfterDeleteIsTruthfulFailure` | failure is the documented `NoteGoneDuringConsentException`, not a silent success | PASS |
| D14 | `deleteNotSerializedBehindExtraction` | a delete completes while consent is parked in recompute (no repo lock over extraction/hash) | PASS |
| D15 | `unrelatedLibraryChangeAbortsSafelyAndHonestly` | the deliberately broad revision guard aborts safely; no false success; nothing enrolled for the aborted consent | PASS |
| D16 | `revisionCheckAtomicWithEnrollUnderRepoLock` | a concurrent clear is never undone by an in-flight enroll; library ends empty | PASS |

Captured instrumented output:

```text
V4-D1  liveGone=true  diskGone=true  evidence=0  ok=false
V4-D2  title='Edited during consent'  tags=[during-consent]  identity=CONFIRMED
V4-D3  evidence=0  identity=UNKNOWN  ok=true
V4-D4  personGone=true  laterEnrollOk=false
V4-D5  evidence=0  people=0
V4-D6  cancelled=true  followupDeleteOk=true  followupConsentOk=true
V4-D7  nullModelPeople=0  missingModelPeople=0
V4-D8  sameContentExamples=1  sourceCountAfterBoth=1  afterFirstDelete=1  afterLastDelete=0
V4-D9  noteHasEmbedding=false  libraryHasVector=true
V4-D10 afterRestart=CONFIRMED  afterWipe=LABELED
V4-D11 targetGoneAbort=true  evidence=0
V4-D12 mismatchedModelIdentity=UNKNOWN
V4-D13 ok=false  ex=NoteGoneDuringConsentException
V4-D14 deleteDuringParkOk=true  liveGone=true
V4-D15 abortSafe=true  people=0  ada=0
V4-D16 evidenceAfterClear=0  consentOk=false
```

### E3 - Full recipe

```text
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1
Result: BUILD SUCCESSFUL
Suites: 31 | Tests: 190 | Skipped: 2 | Failures: 0 | Errors: 0
```

Matches the candidate's claimed 190 and the prior 180 + 10 new race/falsifier tests. "Builds and its own
tests pass" is the floor, not the bar; E2 is the bar.

## Change-Path Review (the surfaces this candidate actually changed)

The changed paths are `NotesRepositoryImpl.kt`, `SpeakerLibrary.kt` and two tests. Findings by concern:

### Consent commit guard/race (CRITIC-C5) - CLOSED

`rememberSpeakerVoice` now captures the note, snapshots the library revision, runs the expensive extraction
(`NotesRepositoryImpl.kt:224`) and WAV hashing (`:231`) OUTSIDE the repository lock, then calls
`commitSpeakerConsent` (`:257`) which takes `mutex.withLock`. Inside it re-reads the note, aborts on a
deleted/replaced note, a changed `audioPath`/`status`, a vanished target speaker, or a changed library
revision, and only then calls `enroll` (`:271`) and merges identity into the *latest* note. `delete`
(`:332`) takes the same mutex. This is atomic lookup-plus-write relative to deletion, not a TOCTOU null check
before another suspension. Independently confirmed by D1, D2, D11, D13, D14.

### Lock order - no inversion, no deadlock

The only mutators of the library are inside `NotesRepositoryImpl`, always repository mutex first
(`:127`, `:141`, `:156`, `:257`, `:332`). `SpeakerLibrary` holds no reference back to the notes repository and
never calls into it, so the order repository -> library is strict and no cycle is constructible. The queue's
`speakerLibrary?.match(speaker)` runs without the repository mutex, which is a library-only lock and cannot
invert. Reviewed by inspection plus D3/D4/D5/D16 (barrier interleavings) with no hang.

### Revision guard - broad but safe and honest

The revision is bumped on every library `save` (`SpeakerLibrary.kt:237`), so an unrelated library change (for
example deleting a different note that shared content provenance) will abort an in-flight consent. This is
over-broad in the sense that it can reject a consent that would have been valid, but it is *safe* and
*honest*: the caller receives a failure (`NoteGoneDuringConsentException`) and nothing is enrolled. D15 proves
the abort enrolls nothing and never reports success; D16 proves the guard cannot be defeated by a clear that
lands around enrollment because both serialize on the repository mutex. This is the correct conservative
trade for a privacy action (re-confirm rather than risk reviving revoked evidence); no fix required.

### Suspension inside the lock - bounded, not a race

Only the cheap commit runs under the mutex. The one suspension inside it is the atomic JSON write
(`writeTextAtomic` -> `withContext(Dispatchers.IO)`); it holds the mutex only for a small local write and
cannot admit a deletion race because `delete` needs the same mutex. D14 confirms deletion is not serialized
behind the native extraction. No lock is held over extraction or hashing.

### User-change target validity - checked against the latest note

Consent validates the latest `audioPath`, `status` and the presence of the target speaker id, and enrolls
against `sourceKey(latest)`. A vanished target aborts (D11); a changed audio/status aborts; a stale captured
speaker object cannot be used to enroll because only `use` (the recomputed/latest speaker) is enrolled and the
merge targets the latest transcript. Model version is carried through `use.embeddingModel` and mismatch is
never matched (D12).

### Prior smoke re-run - reload consent and hash-shared provenance, no persisted embeddings

Re-ran independently: consent survives a real restart and downgrades honestly when evidence is wiped (D10);
two notes sharing one recording count as a single example and deletion honours remaining provenance (D8);
`note.json` persists no embedding while the library file legitimately stores the vector (D9).

## Follow-up #21 - reported silent no-op (reachability checked)

`#21` ("Signal when 'Remember this voice' does not actually remember a voice") is open and accurately scoped.
Reachability confirmed in-tree:

- `NotesRepository.rememberSpeakerVoice` returns `Result<Unit>`
  (`app/android/domain/src/main/kotlin/app/notebuddy/domain/Services.kt:41`), so the
  `EnrollResult.remembered` flag produced by `SpeakerLibrary.enroll` is not propagated to the caller. The UI
  cannot distinguish a real remember from a label-only no-op via the return value.
- `IdentifySpeakerSheet.assign` (`app/android/ui/note/IdentifySpeakerSheet.kt:114`) calls
  `onSuccess = { sheets.hide() }` regardless of whether anything was stored.
- The persisted label stays honest (`SpeakerIdentity.LABELED`, and the sheet renders
  "Named on this note only - voice not remembered" at `IdentifySpeakerSheet.kt:60`), but that only shows if
  the user re-opens the sheet; at action time the no-op is silent.

This is a genuine, reachable UX gap on a privacy-relevant action. It is **directly related to, but not
introduced by, this consent flow**: the `remembered=false` degradation path predates `2b8fa5d` and is
unchanged by it. Critically, the approved *Remember* path itself does work: on the happy path with a usable
sample this candidate enrolls an example and returns CONFIRMED (D1 control, D2, D8, D10). The no-op only
occurs when the model is unavailable or the sample is unusable, which is honest degradation rather than a
claimed success. I do not claim the feature complete while a degraded action is silent; #21 stays open and
non-blocking, and the "must not be lost" requirement from V3 is satisfied because the issue exists and is
correctly scoped. It should not be silently closed.

## Verdict Matrix

| Item | Verdict | Basis |
|---|---|---|
| CRITIC-C5 deletion/recompute race | **PASS** | Independent D1, D2, D11, D13, D14 |
| Forget voices/person/clear during suspend | **PASS** | Independent D3, D4, D5, D16 |
| Cancellation not swallowed / no lock leak | **PASS** | Independent D6 |
| Production default seam not fixture-substituted | **PASS** | Independent D7 |
| Hash-shared provenance deletion | **PASS** | Independent D8 |
| No persisted embeddings in note record | **PASS** | Independent D9 |
| Reload consent + stale downgrade | **PASS** | Independent D10 |
| Model version / target validity | **PASS** | Independent D11, D12 |
| Lock order repo->library, no inversion | **PASS** | Inspection + D3/D4/D5/D16 |
| Revision guard safe/honest (over-broad abort) | **PASS** | Independent D15, D16 |
| Full unit suite + LiveDebug assembly | **PASS** | E3 (31 suites, 190 tests, 0 failures) |
| Follow-up #21 reachable, honest, filed | **PASS (open, non-blocking)** | In-tree reachability check |
| Physical native extractor accuracy | PENDING | No device / model batch |
| On-device calibration (D9) | PENDING | No device |
| UI behaviour on device | PENDING | No device |
| Device-hotspot transfer | PENDING | No device |

## What Would Flip This to FAIL

- Any interleaving where a completed delete, forget or clear is undone by a completing consent
  (D1/D3/D4/D5/D16 would catch it).
- A cancelled consent leaving the repository mutex held (D6).
- The production seam silently using a fixture (D7).
- An embedding appearing in `note.json` (D9).
- A model-mismatched example auto-matching (D12).

None of these reproduced.

## Scope and Limits of This Review

- Software-only. No adb, no installs, no permission grants, no flashing, no real model batch, no cloud calls,
  no personal inference.
- Native extractor physical accuracy, on-device calibration, UI on device and transfer remain PENDING and are
  not asserted PASS anywhere in this document. Fixture recompute stands in for the on-device extractor in the
  race cases; the production default seam is exercised separately and degrades honestly (D7).
- This is a read-only review of product source/config/tests. My falsifier was compiled by temporarily copying
  it into the test source set, run, then removed; `git status` is clean afterward. The only artifact written
  into the repo tree is this review document plus the isolated `build/gauntlet-v4/` repro directory.

## Artifacts

- `app/android/build/gauntlet-v4/src/CriticV4FalsifierTest.kt` - the independent falsifier source (16 cases).
- `build/gauntlet-v4/v4-evidence-summary.txt` - captured instrumented evidence.
- `build/gauntlet-v4/full-recipe.log` - full recipe output.
- This document.

## Final Verdict

**PASS (software).** The CRITIC-C5 deletion race is closed and the persisted-lifecycle fix holds under
independent reproduction. The candidate may integrate; physical and calibration gates remain PENDING. Follow-up
#21 remains open and must not be silently closed.
