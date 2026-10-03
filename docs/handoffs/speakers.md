# Handoff: Pixel-local speaker identity (issue #14)

Worker branch: `feat/note-speaker-library-ui`
Worker PR: #18 (draft), base `feat/note-context-speaker-library` (integration PR #15)
Base commit this work builds on: `c2bf524` (reviewed scaffold, PR #16)
First candidate: `3e18a06` / handoff `38025ce` (critic review `8b3551e:docs/gauntlet/SPEAKER_CANDIDATE_REVIEW.md`)
Corrected candidate (this doc): `1769200`
Issue: #14

## Status
Critic proved Track D FAIL (D1, D2, D8) against `38025ce` with runtime repros F1-F6.
This candidate fixes F1, F2, F3, F4, F6 and adds regression tests against the **actual
repository wiring**. D9 (threshold calibration) and all physical/UI gates remain PENDING.

## Fixes in this candidate

### F1 - rename must never enroll (HIGH)
- `NotesRepositoryImpl.renameSpeaker` / `identifySpeaker` are now **label-only**: they set the label
  and person link and never call the library. `identifySpeaker` keeps an existing `CONFIRMED`
  remembered voice only when the same person is retained; otherwise it downgrades to `LABELED`.
- New `NotesRepositoryImpl.rememberSpeakerVoice(uid, speakerId, personId, name)` is the **only**
  enrollment path.
- `IdentifySpeakerSheet` routes "Save" to `rememberSpeakerVoice` **only** when the Remember toggle
  is ON; otherwise `identifySpeaker`. The toggle now **defaults OFF** (consent is never inferred
  from a status flag).
- `Services.kt` declares `rememberSpeakerVoice`; demo services mirror it.

### F2 - voiceprints must not leave in note JSON (MEDIUM)
- `NoteCodec.transcriptJson` no longer writes `voiceEmbedding` (decode still reads legacy records
  for backward compatibility).
- `data_extraction_rules.xml` `<device-transfer>` now excludes `notes/`, matching cloud-backup.
- `SpeakerPrivacyTest` asserts the **real persisted `note.json` bytes** and the **effective
  extraction policy XML** (both `<cloud-backup>` and `<device-transfer>` exclude the biometric
  stores + `notes/`), replacing the vacuous Markdown-only assertion. The Markdown allowlist test is
  kept as a secondary check.

### F3 - independence is recording content, not uid (MEDIUM)
- `SpeakerLibrary.Example` carries `contentHash`; `enroll` dedups by content hash. `match` requires
  ≥2 **distinct content hashes** for the person.
- `NotesRepositoryImpl.noteContentHash` streams `sha256Hex(audioFile)` off the main thread; a
  missing/empty audio file yields null and enrollment degrades to label-only (never uid evidence).
- Backward compat: legacy records with no `contentHash` fall back to their `source` string.
- Produced as a side effect: `removeSource` still matches by source for note deletion.

### F4 - no invented remembered voice (MEDIUM)
- `SpeakerLibrary.enroll` returns `EnrollResult(speaker, remembered)`. With no usable embedding or
  no content hash it writes no example, creates no person, and returns `LABELED`, never `CONFIRMED`.
- New `SpeakerIdentity.LABELED`; `identityNote`, the note pill and `hasRememberedVoice` report it
  honestly ("named on this note only"). The queue preserves `LABELED` across re-suggest/unavailable.

### F6 - forget revokes the claim (LOW)
- `NotesRepositoryImpl.forgetPersonVoices` relabels affected notes to `LABELED` (name kept,
  remembered-voice claim revoked). `forgetPerson`/`clearSpeakerLibrary` keep unlinking to `UNKNOWN`.
- Demo services mirror the relabel.

## Preserved from the proven candidate
- Unknown fallback, runner-up margin, model/dimension isolation, corruption quarantine, notification
  permission safety (`SpeakerNotifier` early-returns without `POST_NOTIFICATIONS`).

## Verification (no adb, no device, no phone inference)
Exact recipe (from `app/android`):
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=$HOME/Library/Android/sdk \
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug \
  --rerun-tasks --console=plain --max-workers=1
```
Result at `1769200`: **BUILD SUCCESSFUL**.
- `:core` suite: **170 tests, 0 failures, 0 errors, 2 skipped** (28 suites).
- Speaker tests (30, all passing):
  - `core/src/test/.../speaker/SpeakerLibraryTest.kt` (12): duplicate content not independent;
    distinct content independent and provisional; per-recording one source each; ambiguous margin;
    model/dimension mismatch; **no-embedding -> LABELED, no person**; delete/forget/reload;
    corrupt quarantine; duplicate names distinct ids.
  - `core/src/test/.../speaker/SpeakerVoicesTest.kt` (5): short/overlap/silence/unavailable/non-finite.
  - `core/src/test/.../store/SpeakerPrivacyTest.kt` (4): **real note JSON has no embedding**,
    markdown allowlist, **extraction-policy XML excludes notes on both paths**, library local-only.
  - `core/src/test/.../notes/SpeakerRepositoryTest.kt` (9): **actual `NotesRepositoryImpl` + `NoteStore`
    + `SpeakerLibrary`** wiring - F1 rename-off, F3 duplicate-content vs distinct-content, F4
    no-embedding, F6 forget/clear, delete keeps person, retry-without-consent.

Run just the new suite:
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=$HOME/Library/Android/sdk \
./gradlew :core:testDebugUnitTest \
  --tests 'app.notebuddy.core.notes.SpeakerRepositoryTest' \
  --console=plain --max-workers=1
```

## Production-interface changes
- `SpeakerIdentity.LABELED` added.
- `NotesRepository.rememberSpeakerVoice(...)` added (default: failure on old impls).
- `SpeakerLibrary.confirm(...)` replaced by `enroll(...) -> EnrollResult`.
- `SpeakerLibrary.Example` gained `contentHash`.
- `SpeakerVoices.extract(..., modelIsReady: Boolean = true)` optional test hook (unchanged from first
  candidate).

## Pending (do not merge / release on this alone)
- **D9 calibration**: 0.80 / 0.12 are uncalibrated; physical known-person recordings required, no
  synthetic accuracy claim.
- Separate critic must retest this candidate to clear D1/D2/D8.
- Device/emulator UI + real transfer/restore run not performed.

## V2 critic fixes - corrected candidate `2cb8178` (was `c14ce80`)

Critic V2 (`58b459d:docs/gauntlet/SPEAKER_CANDIDATE_REVIEW_V2.md`) re-ran the compiled candidate on a
plain JVM and kept D1/D2/D8 at issue with two runtime repros: NEW-F2 (restart consent dead) and
NEW-F3 (delete one duplicate drops retained evidence). Per the debug-spike rule, a falsifiable
persisted-lifecycle spike was built **before** any production fix and reproduced both.

### Spike (falsifier)
`core/src/test/.../notes/SpeakerLifecycleSpikeTest.kt` - same input two ways, real lifecycle:
`NoteStore.save` writes `note.json`; every in-memory object is discarded; a fresh `NoteStore.loadAll`
+ `SpeakerLibrary` + `NotesRepositoryImpl` is reconstructed as a process restart would. Instruments
embedding size, audio hash, note source/provenance, example count/model, resulting identity.

Reproduced before the fix (same input two ways):
- same-session consent (embedding still in RAM): `people=1 examples=1 identity=CONFIRMED`
- post-reload consent (embedding gone from disk): `people=0 identity=LABELED` - enrollment dead. NEW-F2.

After the fix (all 9 scenarios green):
- post-reload consent: `people=1 examples=1 identity=CONFIRMED`
- NEW-F3: `delete(dup1)` while confirmed `dup2` remains -> `examples=1 sources=1`; delete last ->
  `examples=0`; unconfirmed duplicate control -> keeps nothing (`examples=0`).
- model isolation: cross-model evidence never auto-suggests a name (`label=Speaker 1 identity=UNKNOWN`).
- forget-voice non-reenroll: reload -> `identity=LABELED label=Ada examples=0`.
- note JSON carries no voiceprint: `hasVoiceEmbeddingKey=false hasPersonId=true`.
- repeated same-note confirmation -> `people=1 examples=1` (no duplicate person). `rename` keeps one example.
- stale CONFIRMED with wiped library evidence -> re-derived `LABELED` on load.

### NEW-F2 fix (HIGH) - recompute at consent, honest when unavailable
- `NotesRepositoryImpl` gained a `voiceRecompute: (audio, model, transcript, speakerId) -> Speaker?`
  seam. Production default `defaultVoiceRecompute` constructs the **real on-device
  `SpeakerVoices()`** extractor, validates the pinned model (`campplus-en-voxceleb-16k`, size+SHA256
  inside `SpeakerVoices.extract`), silence/overlap/short-sample checks, and returns the embedding for
  **only the requested speaker turn** - not the full mixed recording.
- `NoteBuddyCore` wires `voiceModelFile` to `File(modelsDir, ModelCatalog.SPEAKER_VOICE.files.single().name)`.
- No embedding produced -> **no example, no person, honest `LABELED`**; never a false `CONFIRMED`.
  Asserted by `f2b_consentWithNoModelHonestlyDoesNotPretendRemembered` (default real seam, no model).
- `load()` now re-derives: a note claiming `CONFIRMED` whose person no longer has stored evidence is
  downgraded to `LABELED` (`reconcileIdentities`); it never invents a remembered voice nor re-enrolls.

### NEW-F3 fix (MEDIUM) - content independence decoupled from provenance
- `SpeakerLibrary.Example` now carries `sources: Set<String>` (explicit confirmers) plus
  `contentHash` + `model`. Independence key is `(contentHash, model)`; the note source is provenance
  only. `sourceCount` counts distinct `(hash, model)`.
- `removeSource(source)` removes **only that note's** provenance; the example drops only when no
  confirming source remains, so deleting one duplicate keeps a retained duplicate's evidence. An
  unconfirmed duplicate contributes no provenance and keeps nothing. `match`'s ≥2-distinct-content
  gate is model-scoped.
- Legacy records (single `source`, no hash) migrate the source into the provenance set and use it as
  the content key; conservative, explicit, no `origin:uid`-only false independence.
- Re-confirming an already-remembered speaker reuses its `personId` (no duplicate person).

### Verification at `2cb8178`
- `:core` suite: **180 tests, 0 failures, 0 errors, 2 skipped** (29 suites; was 170).
- `:app:assembleLiveDebug`: **BUILD SUCCESSFUL**.
- Re-run just the spike:
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=$HOME/Library/Android/sdk \
./gradlew :core:testDebugUnitTest \
  --tests 'app.notebuddy.core.notes.SpeakerLifecycleSpikeTest' \
  --console=plain --max-workers=1
```

### Production-interface changes (V2)
- `NotesRepositoryImpl` ctor gained `voiceRecompute` (default: real extractor) and `voiceModelFile`.
- `SpeakerLibrary.Example.source: String` -> `sources: MutableSet<String>`; enroll/removeSource/match
  now model-scoped on `(contentHash, model)`.

### Still PENDING
- D9 calibration and all physical device/transfer/UI proof remain unperformed; no synthetic accuracy
  claim. Fresh-context critic must retest `2cb8178` to clear D1/D2/D8.

## V3 critic fix - corrected candidate `2b8fa5d` (was `0b5cf27`)

Critic V3 (`b161fce:docs/gauntlet/SPEAKER_CANDIDATE_REVIEW_V3.md`) wrote an independent falsifier and
found **CRITIC-C5 (HIGH)**: a note deleted while consent was in flight was resurrected in the index and
on disk, and the caller was told consent succeeded. Per debug-spike discipline, the exact race was
reproduced with controlled barriers against the real `NotesRepositoryImpl` + `NoteStore` + `SpeakerLibrary`
before any patch.

### Reproduction (before fix) - `SpeakerConsentRaceSpikeTest`, instrumented boundary
Two barriers: delete lands (a) before recompute returns, (b) before the commit. Same input two ways
(control = no delete).
```
control  inIndex=true  onDisk=true  evidence=1  ok=true     (consent works)
c5 pre-resume  inIndex=false onDisk=false evidence=0        (the delete landed)
c5 post-consent inIndex=true onDisk=true evidence=0 ok=true  <-- note RESURRECTED, success reported
c5b post-consent inIndex=true onDisk=true evidence=0 ok=true <-- same
```
Honest blast radius, as the critic stated: the audio was gone in the repro (`contentHash=null`), so
`evidence=0` - no biometric example was resurrected, only the note record + identity claim. With audio
still present at a later interleaving the same window would re-persist the example, so the defect is on
the biometric path too.

### Diagnosis
`rememberSpeakerVoice` captured `note`, suspended on `Dispatchers.IO` for recompute + hashing, then
unconditionally `upsert(note.copy(...))`. `upsert` re-added a uid missing from `_notes`. The library
`enroll` at line 222 also ran *before* any post-suspend check, so a mere null-check after `enroll` would
still have inserted evidence for a deleted note.

### Fix (minimal, existing seams)
- Expensive work (native extraction, WAV hashing) stays **outside** the repository mutex; only the commit
  is inside it (`commitSpeakerConsent`). `delete()` takes the same mutex, so lookup-plus-write is atomic
  relative to deletion, not a TOCTOU check before another suspension.
- The commit re-reads the note after every suspension and aborts (throws `NoteGoneDuringConsentException`)
  if it was deleted, its `audioPath`/`status` changed, or the target speaker is gone. `enroll` runs **inside**
  the guarded section, so no evidence is inserted for a note that no longer exists.
- The commit merges only the identity into the **latest** note object (concurrent title/text preserved).
- `SpeakerLibrary` gained a monotonic `revision` bumped on every `save`; consent snapshots it before
  recompute and aborts if it changed, so a concurrent `forget`/`clear` is never undone by an in-flight
  enrollment.
- `forgetPerson`/`forgetPersonVoices`/`clearSpeakerLibrary`/`identifySpeaker` serialize their library
  mutation + note reconciliation under the same lock. Lock order is always repository -> library (no cycle).
- Abort returns a truthful failure result, never a false success.

### After fix - same spike, instrumented
```
control   inIndex=true  onDisk=true  evidence=1  ok=true     (unchanged)
c5  post-consent inIndex=false onDisk=false evidence=0 ok=false   (deletion sticks, truthful failure)
c5b post-consent inIndex=false onDisk=false evidence=0 ok=false
c5c concurrent title edit: title='Renamed during consent' identity=CONFIRMED evidence=1 (edit preserved)
c5d concurrent clear while consent suspended: evidence=0 identity=UNKNOWN (forget not undone)
```
Critic's own falsifier `CriticV3FalsifierTest` now: **5/5 PASS**, c5 reports
`CRITIC-C5 noteGoneAfterConsent=true people=0 examples=0 resultOk=false`.
Note: the copied critic helper had `voiceRecompute = recompute ?: fixture`, which made c1 substitute the
fixture where it intended the production default seam (c1 passed for the wrong reason). It was corrected to
`useProductionDefault = true`; c1 then genuinely exercises the real default seam and passes.

### Verification at `2b8fa5d`
- `:core` suite: **190 tests, 0 failures, 0 errors, 2 skipped** (31 suites; was 180).
- `:app:assembleLiveDebug`: **BUILD SUCCESSFUL**.
- Re-run the race spike + critic falsifier:
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=$HOME/Library/Android/sdk \
./gradlew :core:testDebugUnitTest \
  --tests 'app.notebuddy.core.notes.SpeakerConsentRaceSpikeTest' \
  --tests 'app.notebuddy.core.notes.CriticV3FalsifierTest' \
  --console=plain --max-workers=1 --rerun-tasks
```

### Follow-up filed
- #21 (LOW, non-blocking): `IdentifySpeakerSheet` gives no signal when "remember this voice" degrades to
  a label (silent no-op on a privacy action) - surface `EnrollResult.remembered = false`.

### Still PENDING (V3)
- D9 calibration, physical native-extractor accuracy, on-device UI and device-hotspot transfer all remain
  unperformed; no fixture result is claimed as native accuracy. Fresh-context critic must retest `2b8fa5d`.


