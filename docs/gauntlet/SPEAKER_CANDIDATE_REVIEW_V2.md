# Speaker candidate review V2 - HARSH critic (Track D)

Reviewing..., what would you devs do if I didn't check up on you?

- Candidate under review: HEAD `c14ce80` (feature `1769200`, handoff `c14ce80`), PR #18, branch `feat/note-speaker-library-ui`.
- Critic worktree: `.treehouse/.treehouse/personal-assistant-4ce813/11/personal-assistant`, branch `docs/speaker-candidate-gauntlet-v2`.
- Judged against `24cfb45:docs/gauntlet/ACCEPTANCE_GATES.md` Track D (D1-D9) + cross-cutting rules, and the prior independent review `8b3551e:docs/gauntlet/SPEAKER_CANDIDATE_REVIEW.md`.
- Builder report and commit message were NOT trusted. Every verdict below is from an independent run against the actual compiled candidate classes on a plain JVM.

## Binary verdict

| Gate | Verdict | Basis |
|---|---|---|
| D1 - only explicit confirmation enrolls; automatic matches never train | PASS (runtime) | F1 repro: `renameSpeaker`/`identifySpeaker` are label-only; Remember never defaults ON; only `IdentifySpeakerSheet.kt:109` reaches `rememberSpeakerVoice`. See "F1 fixed". |
| D2 - two independent recordings before auto-name | PASS (structural, hash) / FAIL (deletion) | Content-hash independence is correct at enroll, but see NEW-F3: deleting the note whose `source` label the example carries destroys evidence still owned by a retained same-content note. |
| D3 - absolute gate + runner-up margin | PASS (code-level) | `SpeakerLibrary.kt` companion `MATCH_THRESHOLD=0.80`, `MATCH_MARGIN=0.12`; unchanged. |
| D4 - unknown retained when insufficient | PASS (logic) | `match` returns the speaker unchanged on gate failure. |
| D5 - reject unusable samples | PASS (logic, unchanged) | `SpeakerVoices` isolated-turn/RMS/short guards; `SpeakerVoicesTest` 5 tests. |
| D6 - model/dimension compatibility | PASS | `match` filters `model` + size; `cosine` -1 on mismatch. |
| D7 - local-only, forget controls | PARTIAL | Forget/clear/delete logic correct, but the sole enrollment path is dead after restart (NEW-F2). |
| D8 - no voiceprints in exports | PASS (demonstrated) | `note.json` no longer serializes `voiceEmbedding`; `<cloud-backup>` AND `<device-transfer>` exclude the biometric stores + `notes/`; legacy decode still reads old embeddings. |
| D9 - calibration before production auto-labeling | PENDING | No known-person physical recordings; thresholds explicitly uncalibrated. Do not run personal audio through a remote LLM. |
| E1 - build + unit tests | PASS | `:core:testDebugUnitTest :app:assembleLiveDebug` BUILD SUCCESSFUL; 28 suites, 170 tests, 2 skipped, 0 failures. |

Software verdict: **FAIL**. The candidate genuinely fixes the four F1-F6 findings it set out to fix, but the removal of embedding serialization created a new, more serious regression: **explicit enrollment is impossible for any note once the process restarts**, and same-content deletion can destroy retained evidence. D7 and D2 are therefore not PASS at runtime.

Biggest demonstrated gap: **NEW-F2 - the only enrollment path reads a voiceprint that no longer exists on disk.** After the pipeline writes a note, the fix stops persisting `voiceEmbedding`. `rememberSpeakerVoice` then reads `speaker.voiceEmbedding` from the reloaded note and passes it to `SpeakerLibrary.enroll`, which stores nothing and returns `LABELED`. Cross-recording recognition can therefore never be created for any note that survived a restart, which is every note in normal use. The app still claims the feature works ("Remember this voice"), and the honest `LABELED` label means the failure is silent.

## Proven software passes (independently reproduced)

- **F1 fixed (D1).** `renameSpeaker`/`identifySpeaker` never enroll; `identifySpeaker` cannot create a person. Repro: after an explicit enroll, `renameSpeaker` leaves `exampleCount` unchanged and `identifySpeaker(personId=null)` leaves `people=1`. Source: `NotesRepositoryImpl.kt` `identifySpeaker`/`renameSpeaker`; `IdentifySpeakerSheet.kt:81` toggle defaults `false`; call gate at `IdentifySpeakerSheet.kt:106-110`.
- **F4 fixed (in-session).** No usable embedding -> no example, no person, `LABELED`. Repro: `identity=LABELED personId=null people=0`. Source: `SpeakerLibrary.enroll` early return when `usableModel == null || usableHash == null`.
- **D8 fixed.** `NoteCodec.transcriptJson` (`NoteStore.kt:118-131`) omits `voiceEmbedding`; `decode` (`NoteStore.kt:198-201`) still reads legacy arrays. `data_extraction_rules.xml` excludes `notes/` under both `<cloud-backup>` and `<device-transfer>`; `backup_rules.xml` mirrors it. Repro: persisted `note.json` contains no `0.123`/`voiceEmbedding`; a hand-built legacy JSON decodes to a 4-float embedding.
- **F6 fixed.** `forgetPersonVoices` revokes `CONFIRMED` -> `LABELED` on notes while keeping the name; `forgetPerson`/`clearSpeakerLibrary` unlink. `SpeakerPrivacyTest` + `SpeakerRepositoryTest.f6*` pass.
- **Library integrity preserved.** `SpeakerLibrary.load`/`quarantine` (`SpeakerLibrary.kt:157-193`): corrupt bytes are renamed to `*.corrupt-<ts>`, never deleted; version/embedding validation fails closed; legacy records without `contentHash` fall back to `source`.
- **Enrollment is off the main thread and bounded.** `noteContentHash` streams SHA-256 (`Json.kt:46-57`, 64 KiB buffer) on `Dispatchers.IO`; `enroll` takes a mutex.

## Demonstrated failures

### NEW-F2 - HIGH - explicit enrollment is dead after any restart; the only voiceprint is never recomputed at consent

- Violated gates: D1 in effect (the explicit consent path is a no-op), the plan's "only an explicit user confirmation enrolls a voice" (enrollment cannot happen at all), and UI honesty (the sheet offers "Remember this voice" but stores nothing).
- Mechanism:
  - `NoteCodec.transcriptJson` no longer writes `voiceEmbedding` (`NoteStore.kt:124-127`).
  - `rememberSpeakerVoice` reads `speaker.embeddingModel` and passes the **reloaded** `speaker` (empty embedding) to `enroll` (`NotesRepositoryImpl.kt:174-186`).
  - `SpeakerLibrary.enroll` sees `valid(emptyList()) == false`, so `usableModel == null`; it returns `LABELED, remembered=false` and writes no example (`SpeakerLibrary.kt:104-112`).
  - No code re-runs `SpeakerVoices.extract` at consent time. `extract` has exactly one production call site: `ProcessingQueueImpl.kt:257-262` (the SUGGEST stage), off `note.audioPath`, which never feeds back into a later manual consent.
- Independent repro (`build/gauntlet/src/ReloadCritic.kt`, runnable via `build/gauntlet/run.sh`):
  - before: in-memory embedding size = 4
  - after real `NoteStore.save` -> new `NoteStore`/`SpeakerLibrary`/`NotesRepositoryImpl` -> `load()`: embedding size = **0**, model string kept, audio file still on disk
  - user turns Remember ON -> `rememberSpeakerVoice` returns success; `LIBRARY people=0`; note `identity=LABELED personId=null label=Ada`
  - control, same session (embedding still in RAM): `people=1 exampleCount=1 noteIdentity=CONFIRMED`
- Impact: after a restart (or any note re-opened from the home list), declining vs accepting "Remember this voice" produce the *same* outcome for the library - nothing is stored. The `LABELED` fallback is honest about the note, but the user's explicit request to remember a voice is silently discarded. This also means D2's ">=2 independent recordings" can never be satisfied through the UI for persisted notes.
- Narrow fix (responsible builder): at the moment of explicit consent, obtain a real voiceprint locally, on-device, without cloud. The embedding already exists transiently during the SUGGEST pass; the clean seam is to recompute it at consent:
  - In `rememberSpeakerVoice`, when the loaded `speaker.voiceEmbedding` is invalid/empty, recompute it locally before calling `enroll`: run `SpeakerVoices().extract(File(note.audioPath), models.path(ModelCatalog.SPEAKER_VOICE...name), note.transcript!!)` (already on `Dispatchers.IO`), take the matching speaker's `voiceEmbedding`/`embeddingModel`, then enroll. This needs `speakerLibrary` + `ModelRepository` access in `NotesRepositoryImpl` (or a small injected `voiceExtractor` seam). No new architecture, no serialization of the embedding, no cloud.
  - Alternatively (smaller, still correct): keep the transient embedding in memory for the note's `Speaker` until the note is persisted *into the library*; but since the note is persisted on every `upsert`, per-note recompute at consent is the robust option.
  - If recompute is intentionally out of scope for this candidate, the UI must stop offering "Remember this voice" for a note whose voiceprint is not currently in memory, and say honestly that recognition cannot be enabled after reopening. Do not leave the offer active while storing nothing.

### NEW-F3 - MEDIUM - deleting one same-content note destroys evidence still owned by a retained duplicate

- Violated gates: D7 deletion ("delete removes that recording's evidence, keeps the person"), and the plan's provenance rule that deleting a note must not remove evidence that other retained notes still back.
- Mechanism: independence is keyed on `contentHash`, but deletion is keyed on the unrelated `source` string.
  - `enroll` replaces the single example for the person whose `contentHash` matches: `person.examples.filterNot { it.contentHash == usableHash } + example` (`SpeakerLibrary.kt:115-117`). The stored `Example.source` is whatever note enrolled last.
  - `delete` calls `speakerLibrary.removeSource(sourceKey(n))` where `sourceKey = "<originKey>:<uid>"` (`NotesRepositoryImpl.kt` `delete`; `sourceKey`).
  - `removeSource` drops every example whose `source` equals that string (`SpeakerLibrary.kt:133-137`).
- Independent repro (`build/gauntlet/src/DeleteCritic2.kt`): enroll the same bytes under uid `dup2` first, then under uid `dup1` (so the single example's `source == phone:dup1`). Delete `dup1` while `dup2` is still present:
  - observed: `after delete(dup1) while dup2 retained: people=1 exampleCount=0 sourceCount=0`
  - expected: the retained `dup2` keeps one example. Deleting the last note of that content must be what removes the evidence.
- Note: the builder's `deleteRemovesThatNoteExamplesButKeepsThePerson` test uses **distinct** content, so it passes while never exercising this ordering.
- Impact: a user who imported the same recording twice (e.g. re-sync, duplicate import) and confirmed it loses the voiceprint by deleting just the duplicate note, silently.
- Narrow fix: make deletion content-aware. Before removing, have the caller decide by provenance that includes the hash:
  - Give `SpeakerLibrary.removeSource` a `contentHash` (or a `(source, hash)` pair) and only drop an example when no retained note still maps to that content hash; the repository can compute `noteContentHash` for the retained notes of the same person and pass that set. Simpler and equally correct: `removeSource(source, stillPresentHashes: Set<String>)` and keep any example whose `contentHash` is still present, else remove by `source`.
  - Keep the uid-based `source` for exact provenance, but never let a uid-only delete remove a hash that other notes still back.

### Residual / lower-severity

- **Stale CONFIRMED with no backing example survives a reload (data integrity).** A note persisted with `identity=CONFIRMED` but whose example is absent from the library (e.g. library cleared on another code path, or a legacy note) still renders "Remembered voice" after reload (`hasRememberedVoice=true`). Repro: `CombinedCritic [F4-reload]`. This is a consequence of removing the embedding: identity is now a claim with no local evidence to verify it. Low/Medium until NEW-F2 is fixed; when consent recomputes locally, re-derive `identity` from whether an example actually exists.
- **A `LABELED` note never re-acquires a voiceprint on re-suggest.** `ProcessingQueueImpl.kt` treats `LABELED` as "settled" and preserves it, so a fresh extraction is discarded for that speaker. Combined with NEW-F2 this closes every door to enrollment for a labelled note. Fix along with NEW-F2 (only preserve a settled label, not the absence of a voiceprint).
- **D9 / physical / UI / transfer remain PENDING.** See below.

## Physical / dependency PENDING (cannot be judged from software)

- **D9 calibration.** `MATCH_THRESHOLD`/`MATCH_MARGIN` are explicitly "starting values, NOT measured confidence". No known-same-person / known-different-person physical recordings were provided; synthetic vectors prove plumbing only. PENDING.
- **Native model accuracy.** `SpeakerVoices` needs the pinned sherpa-onnx speaker model; the accuracy and sample-selection behaviour on real audio is unproven here. PENDING.
- **Device-to-device transfer, real backup exclusion, notification permission, and on-device UI** need a physical Pixel run (no adb / no install in this review). PENDING.
- **Legacy decode vs a genuinely old on-device `note.json`** was proven with a hand-built fixture, not a captured old file. Low risk given the code path, but PENDING at artifact level.

## Not-a-failure checks performed

- `rememberSpeakerVoice` production call sites: exactly one (`IdentifySpeakerSheet.kt:109`) plus the demo mirror; no service/repository bypass writes examples.
- `voiceEmbedding` production writers: `SpeakerVoices.kt:87` (in-memory) and `SpeakerLibrary` (library only). No note-JSON write path remains.
- `renamedSpeaker` cross-note label propagation does not touch identity or enrollment.
- `SpeakerLibrary.parse` rejects invalid vectors and unknown versions; corrupt files are quarantined, not deleted.
- Enum `SpeakerIdentity` gains `LABELED`; `hasRememberedVoice` is true only for `CONFIRMED`; `needsIdentification` excludes `LABELED`.

## Evidence

- Build (from `app/android`): `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk ./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1` -> BUILD SUCCESSFUL; 170 tests, 0 failures, 2 skipped (28 suites).
- Critic harness (read-only against compiled candidate): `app/android/build/gauntlet/run.sh`, `src/ReloadCritic.kt` (NEW-F2), `src/DeleteCritic2.kt` (NEW-F3), `src/DeleteCritic.kt` (same/distinct content), `src/CombinedCritic.kt` (F1/F4/legacy), `stub/android/util/Log.java`. Compiled against the real `core`/`domain` classes with `-Xfriend-paths`; no source or test files modified.
- Harness verdicts: `ReloadCritic SUMMARY pass=0 fail=1`; `DeleteCritic2 FAIL`; `CombinedCritic` F1 PASS, F4 PASS (in-session), F4-reload stale-CONFIRMED, legacy PASS.

## What to send back to the builder (next candidate must have)

1. NEW-F2: recompute the voiceprint locally at explicit consent when the reloaded note has none (on-device, no cloud, no serialization); or disable the Remember offer honestly. Add a regression test that does a **real save + reload** before consent, not an in-memory note.
2. NEW-F3: make note deletion content-aware so a retained same-content note keeps its evidence; add a test that deletes the note whose `source` the example carries while a duplicate remains.
3. Re-derive `identity` from whether an example actually exists after reload (no stale CONFIRMED).
4. Do not treat `LABELED` as settled for the purpose of suppressing a needed voiceprint recompute.

Do not merge or release the lease. Software gate E1 is PASS; Track D is **FAIL** (D1-in-effect/D7 via NEW-F2, D2 via NEW-F3) until those land, with D9 and all physical gates PENDING.
