# Speaker candidate review - HARSH critic (Track D)

Reviewing..., what would you devs do if I didn't check up on you?

- Candidate under review: feature `3e18a06`, handoff `38025ce`, PR #18 (`feat/note-speaker-library-ui`).
- Critic worktree: `.treehouse/.treehouse/personal-assistant-4ce813/7/personal-assistant`, branch `docs/speaker-candidate-gauntlet`.
- Judged against `24cfb45:docs/gauntlet/ACCEPTANCE_GATES.md` Track D (D1-D9) + cross-cutting rules.
- Regression reference: `95b2dfa`.
- Builder report and scores were NOT trusted. Every verdict below is from an independent run against the actual compiled candidate classes.

## Binary verdict

| Gate | Verdict | Basis |
|---|---|---|
| D1 - only explicit confirm enrolls; automatic matches never train | **FAIL** | F1 repro: the UI "Save" with Remember=OFF on a MATCHED speaker writes a voice example and promotes the match |
| D2 - two independent recordings required before auto-name | **FAIL (structural)** | F5 repro: two different note UIDs = two "independent" sources by construction (`sourceKey` = origin:uid); audio content is never compared |
| D3 - absolute gate + runner-up margin | PASS (code-level) | `SpeakerLibrary.kt:73`; unit `ambiguousMatchBeneathTheMarginStaysUnknown` |
| D4 - unknown retained when insufficient | PASS (logic) | `match` returns speaker unchanged; UI prompt present |
| D5 - reject silent/short/overlap/unusable | PASS (logic) | `SpeakerVoicesTest` 5 tests + `isolatedTurns`/RMS/short guards |
| D6 - model/dimension compatibility | PASS | `SpeakerLibrary.kt:184-187`, `match` filters `model` + size |
| D7 - local-only, forget controls, delete removes examples keeps name | PASS (logic) | F2/F3 library-level; note: `forgetPersonVoices` does not unlink note references (see F6) |
| D8 - no voiceprints in exports | **FAIL** | F3: device-transfer ships `notes/` whose `note.json` embeds `voiceEmbedding` |
| D9 - calibration required before production auto-labeling | **PENDING** | No known-person physical recordings; thresholds uncalibrated. Do not run personal audio through a remote LLM. |
| E1 - build + unit tests pass | **PASS** | `./gradlew :core:testDebugUnitTest :app:assembleLiveDebug` BUILD SUCCESSFUL; 158 tests, 0 failures |

Biggest real remaining gap: **the enrollment/independence model is unsound** (F1 + F5 + F3). The library-level gates look careful in unit tests, but the runtime wiring re-opens the exact holes the gates name.

## Proven software passes (independently reproduced)

- E1: `JAVA_HOME=...zulu-17 ANDROID_HOME=.../Android/sdk ./gradlew :core:testDebugUnitTest :app:assembleLiveDebug` -> BUILD SUCCESSFUL, 158 tests / 0 failures / 2 skipped. Test XML count verified, not taken from the report.
- D6/D3/D5/D4 logic: covered by the shipped `SpeakerLibraryTest` (11) + `SpeakerVoicesTest` (5) + `SpeakerPrivacyTest` (2), all green, and consistent with my own `SpeakerCritic` harness (V1-V6, 7/7 pass at library level).

## Demonstrated failures

All repros compiled against the real candidate classes (`core/.../classes.jar` + `domain.jar`) with a JVM harness under `build/gauntlet/` (stub `android.util.Log`, real `SpeakerLibrary`/`NoteStore`/`NotesRepositoryImpl`). Repro source: `build/gauntlet/src/SpeakerCritic.java`, `build/gauntlet/src/RepoCritic.java`; runner `build/gauntlet/run.sh`.

### F1 - HIGH - "Save without Remember" silently enrolls a voice and self-promotes a provisional match

- Violated gate: D1 ("automatic matches never train"), D2 (independence bypassed).
- Path: `IdentifySpeakerSheet.kt:201` ("Save" -> `renameSpeaker`) -> `NotesRepositoryImpl.kt:119-121` -> `identifySpeaker` (`:124-129`) -> `SpeakerLibrary.confirm` (`SpeakerLibrary.kt:82`), which unconditionally writes an example when the speaker already carries a `personId`.
- The sheet's own toggle intends decline: `rememberVoice` defaults to `speaker.identity != SpeakerIdentity.MATCHED` (`IdentifySpeakerSheet.kt:81`), so on a MATCHED speaker the toggle is OFF, yet `renameSpeaker` still routes through `confirm`.
- Repro (RepoCritic F1):
  - before: `Ada exampleCount=1 sourceCount=1` (cannot auto-match; D2 wants >=2)
  - action: `renameSpeaker("f1C", 0, "Ada")` on a speaker whose identity is MATCHED
  - after: `Ada exampleCount=2 sourceCount=2`; a fresh `match(sameVector)` returns `MATCHED label=Ada`
- Observed: `FAIL F1 ... Ada sourceCount=2 (expected 1, enrollment happened despite Remember=OFF)`.
- Impact: a user who declines a match trains the library with that recording; the next pass auto-assigns the name. Direct D1 violation and the "provisional must stay provisional" guarantee is gone.
- Narrow fix (responsible builder): collapse the two actions. `renameSpeaker` must not enroll. Route "Save" with `rememberVoice == false` to a label-only path that sets `label` (+ optionally `personId`) and never calls `confirm`. Only an explicit "Remember this voice" action may call `confirm`. Guard `identifySpeaker` so a `rename` intent cannot reach `confirm`.

### F2 - MEDIUM - device-to-device transfer ships voiceprints inside note JSON

- Violated gate: D8 (no voiceprints in exports); mandate "do not inadvertently back up voice embeddings through notes".
- `data_extraction_rules.xml` `<device-transfer>` excludes `speaker-library.json`, `correction-memory.json`, `secrets` but NOT `notes`. `NoteCodec.transcriptJson` writes `put("voiceEmbedding", JSONArray(s.voiceEmbedding))` (`NoteStore.kt:125`) into `notes/<origin>_<uid>/note.json` and `transcript.json`. Cloud-backup excludes `notes` for exactly that reason; device-transfer does not.
- Impact: moving the phone ships confirmed-speaker voiceprints for every note, contradicting the file's own comment and D8.
- Narrow fix: either exclude `notes` from `<device-transfer>` too, or stop serializing `voiceEmbedding` into `note.json`/`transcript.json` (keep voiceprints only in the excluded library file). The latter is the real fix: embeddings are derived data and do not belong in the note record.

### F3 - MEDIUM - "same physical recording, two note UIDs" counts as two independent sources

- Violated gate: D2 ("repeated confirmation of the same recording does not count"), explicit mandate: "identical WAV under different note UID/source must not masquerade as independent evidence".
- Independence is a string: `sourceKey(note) = "${NoteCodec.originKey(origin)}:${note.uid}"` (`NotesRepositoryImpl.kt:194`). `confirm` dedups by that string only (`SpeakerLibrary.kt:94`). Audio bytes are never hashed.
- Repro (RepoCritic F5): confirm the same embedding under `dup1` and `dup2` (different uid, same audio) -> `Eve sourceCount=2`, fresh `match` = `MATCHED`. Library-level mirror in `SpeakerCritic` V2.
- Impact: any duplicate import/re-key/retransmit of one recording satisfies the two-source gate and auto-labels.
- Narrow fix: key independence on recording content, not uid. Store a content hash of the isolated excerpt (or the source WAV) in `Example` and require two distinct content hashes before `match`. `confirm` should dedup by content hash, not `source` string.

### F4 - MEDIUM - confirmed-but-voiceless person claims "Remembered voice"

- Violated gate: D4/D1 spirit ("no invented identity"), and honesty of the provisional/confirmed model.
- `SpeakerLibrary.confirm` (`:82-99`) builds `example = ... takeIf { valid(...) }`; when the speaker has no embedding (model missing / UNAVAILABLE), `example == null`, yet it still returns `speaker.copy(identity = CONFIRMED)` and creates a person. `identifySpeaker` then stamps the note speaker `identity=CONFIRMED, personId=<new>`.
- Repro (RepoCritic F4): speaker identity UNAVAILABLE, empty embedding -> after `identifySpeaker`, note speaker `identity=CONFIRMED personId=<uuid>`, library person `exampleCount=0 sourceCount=0`.
- Impact: UI renders "Remembered voice" (`IdentifySpeakerSheet.identityNote`) for a speaker that can never be recognized; the pending-identification prompt then treats it as resolved.
- Narrow fix: when no valid embedding is stored, do not return `CONFIRMED`. Return a distinct label-only state (no `personId` promise of recognition), or only create/extend a person when an example is actually written.

### F6 - LOW - `forgetPersonVoices` leaves note references pointing at a voiceless person

- `NotesRepositoryImpl.forgetPersonVoices` (`:104-106`) drops examples but never unlinks notes; `forgetPerson` (`:92-102`) does unlink. After "Forget this voice" notes still show the person's name as a remembered voice while `match` can no longer find them.
- Not gate-fatal (D7 allows keeping the name), but inconsistent with the "unlink references" mandate.
- Narrow fix: align the two forget paths, or relabel affected speakers to a state that does not claim recognition.

### F5 (privacy test is not real evidence) - LOW but material to trust

- `SpeakerPrivacyTest` asserts `MarkdownExport.render` omits embeddings. `MarkdownExport` never touches `voiceEmbedding`, so the assertion is vacuously true and gives false assurance about the actual exposure (F2 is in the note JSON, not the Markdown export). The mandate explicitly warns against XML-text / match-only privacy checks.
- Narrow fix: assert on the real note JSON bytes and the data-extraction policy semantics, not on a renderer that structurally cannot emit embeddings.

## Physical / dependency PENDING (cannot be judged from software)

- D9 calibration: 0.80 / 0.12 are uncalibrated starting values (`SpeakerLibrary.kt:182-183`). No known-same-person / known-different-person physical accuracy claim is possible without real recorded audio. MARKED PENDING. Personal audio must not be sent to a remote LLM to bootstrap this.
- Library UI, excerpt playback, confirmation flow: present in source (`SpeakerLibraryScreen`, `IdentifySpeakerSheet`), but no real equal-viewport screenshots or interaction recordings exist -> blind visual verdict PENDING (not inferred from source).
- Device-transfer / cloud-backup: corrected policy needs a real transfer/restore run to confirm the file-level exclusion actually holds with `audioPath` absolute paths and `voiceEmbedding` present.
- Cancellation / leaked native streams: `SherpaExtractor.compute` releases the stream in `finally` and `extractor.use{}` closes the extractor (`SpeakerVoices.kt`), so no leak is visible by inspection, but no device run confirms it. PENDING.

## Not-a-failure checks performed

- `SpeakerNotifier` returns early when `POST_NOTIFICATIONS` is not granted (`SpeakerNotifier.kt:27`); the actionable fallback is the permission-free Home banner (`HomeScreen.kt`) and in-note `IdentityCard`, so no endless prompt loop and no crash without permission.
- Missing-model per-note labeling: `SpeakerVoices.withUnavailable` sets `UNAVAILABLE`; `identityNote` renders "No recognized voice - name only for this note". PASS (logic).
- Corrupt store: `quarantine()` renames rather than deletes, preserving bytes; reproduced in F2 harness and by the shipped test. PASS.
- Cancellation of a MATCHED label: `ProcessingQueueImpl` re-applies a CONFIRMED speaker but for MATCHED it re-runs `match`; since `match` never writes, resuggest does not re-enroll. PASS (no auto re-enroll via resuggest).

## What to send back to the builder (next candidate must have)

1. F1: split rename from enroll; a declined "Remember this voice" must never call `confirm`.
2. F2/F3: key independence on recording content hash; stop serializing `voiceEmbedding` into note JSON.
3. F3/F2 privacy: fix `<device-transfer>` exclusion and add a real (non-vacuous) privacy test.
4. F4: do not stamp `CONFIRMED`/`personId` when no voiceprint was stored.
5. F6: unlink or relabel on `forgetPersonVoices`.

Do not merge or release the lease. Software gate E1 is PASS; Track D is FAIL (D1, D2, D8) until F1-F4 land, with D9 and all physical gates PENDING.

## Evidence

- Build: `:core:testDebugUnitTest :app:assembleLiveDebug` BUILD SUCCESSFUL; 158 tests, 0 failures, 2 skipped.
- Harness (read-only against compiled candidate): `build/gauntlet/src/SpeakerCritic.java`, `build/gauntlet/src/RepoCritic.java`, `build/gauntlet/run.sh`, `build/gauntlet/stub/android/util/Log.java`.
- Harness verdicts: SpeakerCritic 7/7 library invariants pass; RepoCritic `SUMMARY pass=1 fail=3` with F1/F4/F5 failing exactly as above.
