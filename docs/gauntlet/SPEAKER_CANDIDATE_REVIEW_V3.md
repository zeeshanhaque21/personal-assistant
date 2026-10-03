# Speaker Candidate Review V3

Reviewing..., what would you devs do if I didn't check up on you?

Fresh, independent, harsh critic pass on the speaker persisted-lifecycle candidate.
This review was produced in a leased worktree with the source, config and tests treated as READ ONLY.
All evidence below is real, compiled, executable evidence reproduced in this worktree, not a re-read of the builder's spike.

## Candidate Under Review

| Field | Value |
|---|---|
| Candidate HEAD | `0b5cf270e4e6acd388d2bcaa5c50b9ac17ef309c` |
| Fix under test | `2cb8178` (verified ancestor of HEAD) |
| Branch | `docs/speaker-candidate-gauntlet-v3` |
| Review worktree | `14/personal-assistant` |
| PR | #18 |

## Verdict

**Software verdict: FAIL.**

D1-D6 and D8 largely hold under independent compiled evidence, but one independent falsifier fails:
**CRITIC-C5** - an in-flight consent can resurrect a concurrently deleted note. A note deleted by the user
reappears in the index and is written back to disk. This is a correctness and privacy defect in the
persisted lifecycle, which is exactly the surface this candidate claims to fix, so the candidate is not
software-passing.

Hardware / calibration verdict: **PENDING** (no device, no adb, no permissions, no real model batch were run).

## Environment

```text
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk
CWD=app/android
```

## Independent Evidence

### E1 - Representative smoke before the full suite (required order)

The candidate's own persisted-lifecycle spike was run first as the representative end-to-end smoke,
before any larger run.

```text
./gradlew :core:testDebugUnitTest --tests 'app.notebuddy.core.notes.SpeakerLifecycleSpikeTest' --console=plain
Result: 9 tests, 0 skipped, 0 failures
```

Instrumented `SPIKE` output confirmed the new-code paths (`newF2`, `newF3`, `newF3b`, `d8`, `stale`,
`forget`) all execute and behave. This proves the builder's lifecycle paths run, but it is a component-level
spike: it uses an injected fixture `voiceRecompute` seam, so it does not by itself establish production
behavior. It motivated, but does not substitute for, the independent falsifier below.

### E2 - Full recipe

```text
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain
Result: BUILD SUCCESSFUL
Suites: 29 | Tests: 180 | Skipped: 2 | Failures: 0
```

The full suite and the `LiveDebug` assembly pass on the candidate. "Builds and its own tests pass" is the
floor, not the bar.

### E3 - Independent falsifier (the actual gate)

Because the builder spike leans on an injected `voiceRecompute` seam, I wrote my own falsifier,
`CriticV3FalsifierTest`, exercising the repository through production-shaped calls, compiled and ran it in
this worktree:

```text
./gradlew :core:testDebugUnitTest --tests 'app.notebuddy.core.notes.CriticV3FalsifierTest' \
  --console=plain --max-workers=1 --rerun-tasks
Result: 5 tests completed, 1 failed
```

| Case | Asserts | Result |
|---|---|---|
| c1_defaultSeamNoModelDegradesHonest | production default seam, no model file -> LABELED, no person | PASS |
| c2_reconfirmReusesPerson | re-confirm reuses `personId`, no duplicate person | PASS |
| c3_deleteEvidenceThenReloadDowngrades | last example removed after delete | PASS |
| c4_staleConfirmedRedowngradedOnLoad | CONFIRMED with wiped library -> LABELED on load | PASS |
| c5_deleteDuringRecomputeMustNotResurrect | delete during in-flight consent must not resurrect note | **FAIL** |

Note on process: the JUnit XML exhibited phantom attribution (the c5 failure message appeared under c2's
`testcase` node). The JUnit runner console output is authoritative: only c5 FAILED, the other four passed.
The XML attribution bug is a test-reporting artifact, not a product finding.

## Findings

### CRITIC-C5 - In-flight consent resurrects a deleted note (Severity: HIGH, correctness + privacy)

**Status: FAIL.** Exact captured output:

```text
CRITIC-C5 noteGoneAfterConsent=false noteOnDiskAfterConsent=true people=0 examples=0 resultOk=true
FAILURE: "RACE: deleted note was resurrected in index by in-flight consent"
Then also: "RACE: deleted note was re-persisted to disk by in-flight consent"  (noteOnDiskAfterConsent=true)
```

**Root cause.** `NotesRepositoryImpl.rememberSpeakerVoice` (`app/android/core/src/main/kotlin/app/notebuddy/core/notes/NotesRepositoryImpl.kt:205`)
captures `note` at line 206, then suspends on `Dispatchers.IO` inside the `withContext` blocks for voice
recompute (line 212) and content hashing (line 219). When the suspend resumes it unconditionally calls
`upsert(note.copy(...))` at line 224 (and again at line 230 for label propagation). `upsert` (line 279)
writes to the store and re-inserts the note into `_notes` if it is missing. A concurrent `delete` (line 263)
removes the note from disk (line 267), removes the voice source (line 269) and drops it from the index
(line 271). The completing `rememberSpeakerVoice` therefore writes the stale note back to disk and re-adds
it to the index. The delete is silently undone. `resultOk=true`: the caller is told consent succeeded.

**Blast radius, stated honestly.** In the reproduced path the audio file was gone, so `contentHash` was
`null` and the enrollment degraded to LABELED; the captured evidence shows `examples=0`, i.e. **no biometric
example was resurrected**. What is resurrected is the note record plus its `personId` / identity claims.
That is still a real defect: a user-visible deletion that does not stick, and a stale identity claim
re-persisted after the user asked for the note to be gone. If the audio were still present at a later
interleaving, the same window would also re-persist the voice example, so the defect is on the biometric
path too, not only the record path.

**Reproduction recipe (deterministic, in this worktree).**

1. Create a note with a transcript and a speaker that has no usable embedding, so consent takes the
   recompute branch.
2. Arrange the recompute seam (or a slow `Dispatchers.IO` step) so `rememberSpeakerVoice` suspends there.
3. While it is suspended, call `delete(uid, alsoOnDevice = false)` to completion.
4. Let the consent resume.
5. Assert the note is absent from `current()` and absent on disk.

Observed: present in index, present on disk. Expected: absent from both.

**Minimal fix.** Re-check existence after the last suspend, and refuse to resurrect. Immediately before the
first `upsert` in `rememberSpeakerVoice` (line 224):

```kotlin
// The user may have deleted this note while consent was in flight. A completed delete wins:
// never resurrect a note the user removed, and never re-add it to the index.
if (find(uid) == null) return@runCatching
val identified = result.speaker
upsert(note.copy(transcript = transcript.copy(speakers = transcript.speakers.map {
    if (it.id == speakerId) identified else it
})))
```

Equivalently, make `upsert` refusal-aware for the resurrection case: have `rememberSpeakerVoice` call a
guarded upsert that no-ops (or throws a sentinel that `runCatching` maps to a benign result) when the uid is
no longer in `_notes`. Either form closes the window because `_notes` is only mutated under the same flow
that `delete` uses, and reading `find(uid)` after the final suspend observes the completed delete.

Do not "fix" it by holding a lock across the on-device recompute; that would serialize consent against
delete for the whole model run and is the wrong seam.

**Independent confirmation after fix (required before this finding can flip).** Re-run
`CriticV3FalsifierTest`; CRITIC-C5 must report `noteGoneAfterConsent=true noteOnDiskAfterConsent=false`,
with all five cases passing, before the candidate can be called passing.

### CRITIC-C1 - (test bug, closed)

C1 was initially recorded as a failure. It was a defect in my helper: `?:` treated an explicit `null`
fixture argument as "use default", so the default seam was substituted for a deliberately-null seam. Fixed
with a `USE_DEFAULT` sentinel; C1 then PASSES. Reporting it here so the record shows the one non-C5 entry
was resolved as reviewer error, not a product defect.

### Secondary gap - silent no-op at the action level (Severity: LOW)

`IdentifySpeakerSheet.assign` hides the sheet in `onSuccess` even when the enrollment degraded
(`remembered = false`, note label LABELED, no person, no example). The note label itself is honest, so no
false claim is persisted, but the UI gives no signal that "remember this voice" did not actually remember a
voice. Not blocking, but it is user-visible silence on a privacy-relevant action and should be a follow-up
issue.

## Verdict Matrix

| Item | Verdict | Basis |
|---|---|---|
| D1-D6, D8 (persisted lifecycle) | PASS | Independent falsifier c1-c4 + candidate suite |
| CRITIC-C5 deletion race | **FAIL** | Independent falsifier c5 |
| Full unit suite + LiveDebug assembly | PASS | E2 |
| Physical native extractor accuracy | PENDING | No device / model batch |
| On-device calibration | PENDING | No device |
| UI behavior on device | PENDING | No device |
| Device-hotspot transfer | PENDING | No device |

## What Must Change Before Passing

1. Fix CRITIC-C5 with the guarded post-suspend re-check above (or equivalent).
2. Re-run `CriticV3FalsifierTest` and confirm all five pass with `noteGoneAfterConsent=true`.
3. Re-run the full recipe; confirm no regression.
4. File the silent no-op as a separate issue; it does not block, it must not be lost.

## Scope and Limits of This Review

- Software-only. No adb, no installs, no permission grants, no flashing, no real model batch, no cloud calls.
- Native extractor physical accuracy, on-device calibration and UI/transfer behavior remain PENDING and are
  not asserted PASS anywhere in this document.
- This is a read-only review. No product source was modified. The falsifier was compiled by temporarily
  copying it into the test source set, run, then removed; `git status` is clean in both the repo root and
  `app/android` afterward. The falsifier source and raw evidence are preserved under `build/gauntlet/`.

## Artifacts

- `build/gauntlet/CriticV3FalsifierTest.kt` - the independent falsifier source.
- `build/gauntlet/EVIDENCE.txt` - raw captured evidence, including the CRITIC-C5 output.
- This document.

## Final Verdict

**FAIL.** The persisted-lifecycle fix is close, but it does not hold: `delete` can be undone by an in-flight
consent, resurrecting the note in the index and on disk. Fix CRITIC-C5, re-run the falsifier to prove the
deletion sticks, and this candidate is a real pass. Until then, it must not integrate.
