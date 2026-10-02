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
