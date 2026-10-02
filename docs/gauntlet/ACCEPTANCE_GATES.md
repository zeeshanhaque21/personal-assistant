# Note Buddy acceptance gates (gauntlet)

Reference: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` (user-approved plan merged in PR #16, commit a06e846).
Baseline regression reference: commit `95b2dfa` (last known-good deployment/sync state).
Immutable scaffold under critique: `c2bf524` (HEAD `554c0ba` adds only docs).

Every gate is binary: PASS, FAIL, or PENDING (not implemented / no runnable input yet).
Judging rule: a builder must never judge its own candidate. A separate fresh-context critic inspects the artifact against the named reference.
No score is valid for a gate unless a reproducible input, expected output and observed failure signal all exist.
Empirical identity accuracy is never claimed from synthetic vectors; only from physical, known-person recordings.

Status vocabulary:
- PROVEN PASS = a concrete run/artifact exists and matches expected output.
- FAIL = a run/artifact exists and violates expected output.
- PENDING = behavior is absent, unwired, or has no runnable input yet.

---

## Track A - Review and correction learning

Gate A1 - Per-change review with explicit acceptance/rejection
- Input: a note with a raw ASR turn and a corrected turn (they differ). Open the note review surface.
- Expected: original portion struck through beside a highlighted replacement; each change has its own accept and reject control; decisions persist per change.
- Failure signal: `reviewCorrection` returns `UnsupportedOperationException`; no review UI; changes cannot be decided individually.
- Current: PENDING. `NotesRepository.reviewCorrection` is an unimplemented default (`Services.kt:34`). No UI references review. Scaffold `TranscriptReviewEditor.decide` exists but has zero call sites.

Gate A2 - Manual editing of a turn
- Input: edit a transcript turn's text.
- Expected: edited turn is marked `MANUAL`, readable text rebuilt from raw anchors, original preserved.
- Failure signal: `editTranscriptTurn` throws; edit lost on reload.
- Current: PENDING. `Services.kt:36` default throws. `TranscriptReviewEditor.edit` exists, zero call sites.

Gate A3 - Explicit review completion distinct from opening
- Input: open a note with pending corrections; then invoke finish review.
- Expected: opening does not approve; finish review refuses while any correction is PENDING; approval flips `review.approved = true` only via the explicit action.
- Failure signal: opening a note marks it approved; or finish succeeds with pending changes.
- Current: PENDING. `finishTranscriptReview` throws (`Services.kt:37`); `approve` guard exists in editor but unreachable.

Gate A4 - Bulk acceptance is labeled differently from individual acceptance
- Input: bulk-accept all pending corrections.
- Expected: each pending change becomes `BULK_ACCEPTED` (distinct from `ACCEPTED`/`MANUAL`).
- Failure signal: bulk changes recorded as `ACCEPTED`.
- Current: PENDING. `acceptAllCorrections` throws (`Services.kt:35`). `acceptAll` sets `BULK_ACCEPTED` but unreachable.

Gate A5 - Only individual/manual changes feed learning, and only after review completes
- Input: (a) note with BULK_ACCEPTED change, approved; (b) note with ACCEPTED change, not approved.
- Expected: neither (a) nor (b) enters the learning store; an approved note with ACCEPTED/MANUAL change does.
- Failure signal: bulk-accepted entries appear in `CorrectionMemory.entries()`; unapproved changes learn.
- Current: PARTIAL (unit-level only). `CorrectionMemory.learn` filters `ACCEPTED`/`MANUAL` and requires `review.approved == true` (`CorrectionMemory.kt:26-30`). But `learn` has zero call sites, so no runtime path proves it. PENDING at behavior level.

Gate A6 - Raw ASR and word timing survive correction and restart
- Input: correct a note, kill and restart, reload.
- Expected: `rawText` and word-level timing still retrievable; readable text separate.
- Failure signal: raw lost; corrected text overwrites raw.
- Current: PARTIAL. `NoteCodec` persists `rawText`; `rebuild` retains `rawText = raw`. Restart round-trip unverified end to end. PENDING at behavior level.

Gate A7 - No fabricated word timestamps on corrected text
- Input: corrected turn; inspect word timing.
- Expected: corrected tokens carry no invented word timestamps; only original ASR words retain timing.
- Failure signal: corrected words receive synthesized timings.
- Current: PENDING. Not implemented.

Gate A8 - Learning evidence cleanup on note deletion, vocabulary retained
- Input: approve + learn a correction with source S; delete note with source S.
- Expected: excerpts/evidence with source S removed; approved vocabulary entry retained; entry visible in Learned corrections screen.
- Failure signal: `removeSource` never called; evidence survives deletion.
- Current: PENDING. `CorrectionMemory.removeSource` exists, zero call sites. `learnedCorrections` returns empty (`Services.kt:38`); `forgetCorrection`/`editLearnedCorrection` throw.

Gate A9 - No race losing a manual edit; approved wording not re-corrected
- Input: concurrent manual edit + background re-enrichment; then a second correction pass on an approved note.
- Expected: manual edit wins or is preserved; approved wording is a hint, never unconditionally re-corrected.
- Failure signal: re-enrichment overwrites manual edit; approved text changes.
- Current: PENDING. "Use original ASR on retry" is only a design note; `Journal` (7df90d4) is a helper with no wiring into correction state.

Gate A10 - Action state preservation across metadata refresh
- Input: complete/dismiss an action; refresh metadata after a transcript edit.
- Expected: completed/dismissed action states preserved; metadata marked stale then refreshed.
- Failure signal: action states reset.
- Current: PENDING. No wiring.

Biggest demonstrated gap, Track A: the entire review/learning runtime path is unwired, and the scaffold does not compile (see SCAFFOLD_CRITIQUE C1/C2). Nothing in Track A is a PROVEN PASS.

---

## Track B - Combined sharing

Gate B1 - Real WhatsApp receipt of audio plus full transcript
- Input: a processed note; Share note; receive in WhatsApp on a real device.
- Expected: both attachments arrive; audio plays; full UTF-8 transcript document readable; title/tags/summary/actions/speaker labels/turn timestamps included; time, coordinates, location freshness/accuracy and nearby address present.
- Failure signal: only audio or only transcript arrives; WhatsApp rejects the mixed intent.
- Current: PENDING. No share implementation in scaffold.

Gate B2 - ZIP compatibility fallback
- Input: receiving app rejects separate attachments.
- Expected: explicit, labeled ZIP option containing both files; read back and open successfully.
- Failure signal: silent single-attachment share.
- Current: PENDING. Absent.

Gate B3 - FileProvider URI grants and no private-path exposure
- Input: share with a temporarily-denied recipient; inspect intent.
- Expected: `content://` FileProvider URIs with temporary read grants; no app-private paths; provider not broadly exported.
- Failure signal: `file://` URIs; world-readable provider; private path in intent.
- Current: PENDING. Absent.

Gate B4 - Unreviewed warning and Unreviewed label
- Input: share an unreviewed note.
- Expected: explicit warning first; export labeled Unreviewed.
- Failure signal: silent share of unreviewed note.
- Current: PENDING. Absent.

Gate B5 - Voiceprints/credentials/internal files excluded from every export
- Input: inspect every export artifact (message, attachments, ZIP, appendix).
- Expected: no voice embeddings, library records, credentials or internal processing files.
- Failure signal: any of those bytes present.
- Current: PENDING. Absent (nothing to inspect yet). Re-confirm once sharing lands; `NoteCodec` stores `voiceEmbedding` in the note JSON - the export path must not serialize it.

Gate B6 - Corrected text by default, optional original-and-corrections appendix
- Input: share a reviewed note.
- Expected: clean current text default; appendix optional.
- Failure signal: appendix always included or unavailable.
- Current: PENDING. Absent.

Gate B7 - Pending-transcription handling
- Input: share a note whose transcription is still pending.
- Expected: explains full combined share not ready; offers audio-only explicitly.
- Failure signal: audio-only shared while presented as audio-plus-transcript.
- Current: PENDING. Absent.

Gate B8 - Real A/B UI evidence, not a hallucinated blind verdict
- Input: two real share UIs at an equal viewport.
- Expected: actual equal-viewport screenshots or interaction recordings with labels stripped; verdict grounded in those artifacts.
- Failure signal: a verdict asserted without artifacts.
- Current: PENDING. No artifacts.

Biggest demonstrated gap, Track B: no sharing code exists; entire track PENDING.

---

## Track C - Recording context (time and location)

Gate C1 - Versioned context exchange before recording/transfer
- Input: connect phone/device; start a session.
- Expected: versioned recording-context update (phone UTC time, sync time, timezone/offset, latest permitted location) sent after connection, before recording control or transfer.
- Failure signal: context sent after transfer; unversioned payload.
- Current: PENDING. No context exchange in scaffold.

Gate C2 - Recording-start snapshot semantics
- Input: start a recording (manual, auto-segmented, phone-mic).
- Expected: metadata snapshotted at segment start, not end/finalization; same semantics across all three modes.
- Failure signal: snapshot taken at finalization; auto-segment uses later time.
- Current: PENDING. Absent.

Gate C3 - Full metadata set persisted
- Input: start a recording with a known fix.
- Expected: start UTC time + synchronized/uncertain flag; timezone/offset; start coordinates; fix timestamp, accuracy, approximate flag; sync timestamp; metadata version.
- Failure signal: any field missing; synchronized flag guessed.
- Current: PENDING. Absent.

Gate C4 - Later updates do not rewrite prior recordings; old fix stays identifiable
- Input: record note 1, then receive a newer context update, inspect note 1.
- Expected: note 1 metadata unchanged; old location identifiable as an old fix (with age).
- Failure signal: note 1 coordinates/timestamp overwritten.
- Current: PENDING. Absent.

Gate C5 - Durable persistence before transfer acknowledgement
- Input: transfer a note; inspect phone persistence timing vs ack.
- Expected: context persisted on phone before ack; survives interrupted write and restart without corrupting audio/pending index.
- Failure signal: ack sent before persistence; restart loses or corrupts metadata.
- Current: PENDING. Absent.

Gate C6 - Device clock across standby/reboot/power loss
- Input: standby deep sleep; normal reboot; complete power loss.
- Expected: synchronized UTC anchor + elapsed time; after a cold boot, distrust is preserved rather than manufacturing a precise timestamp.
- Failure signal: fabricated precise timestamp after untrusted boot; capture/standby disturbed.
- Current: PENDING. Absent.

Gate C7 - Offline / permission-denied / stale handling
- Input: location denied, services off, background restricted, offline.
- Expected: time synced when possible; location best-effort with explicit freshness; never mislabel cached fix as current; never block capture.
- Failure signal: cached fix labeled current; capture blocked.
- Current: PENDING. Absent.

Gate C8 - Native asynchronous reverse geocoding, non-blocking, offline-capable
- Input: coordinates arrive; geocode with a valid fix and with network down.
- Expected: platform async geocoder first; failure does not block transcription/transfer/ack; address stored separately with provider and lookup time; offline completion supported; no inference from filename.
- Failure signal: geocoding blocks the pipeline; address replaces coordinates; filename-derived location.
- Current: PENDING. Absent.

Gate C9 - Legacy compatibility
- Input: load a note/device payload lacking the new fields.
- Expected: absent fields treated as unknown, not zero coordinates or a guessed date.
- Failure signal: zero-island coordinates or default date.
- Current: PENDING. Absent.

Biggest demonstrated gap, Track C: no context, clock or geocoding code exists; entire track PENDING.

---

## Track D - Global speaker identity

Gate D1 - Only explicit confirmation enrolls; automatic matches never train
- Input: (a) user confirms speaker as person P; (b) an automatic match fires.
- Expected: only (a) writes an example; (b) never writes.
- Failure signal: `match()` result persisted as an example.
- Current: PENDING (runtime). `SpeakerLibrary.confirm` is the only writer of examples; `match` only returns a copy, does not save. No call site proves the automatic-match path refrains from later saving. `identifySpeaker` calls `confirm` (`NotesRepositoryImpl.kt:97`).

Gate D2 - Two independent recordings required before auto-assigning a name
- Input: person P with examples from recording R1 and R2; a new speaker S similar to P.
- Expected: auto-label only when >=2 independent (distinct source) examples; repeated confirmation of the same recording does not count.
- Failure signal: one recording with multiple diarized turns yields two examples and passes.
- Current: PARTIAL. `confirm` dedups by `source` (one example per source). `match` requires `scores.size >= 2`. Independence is by `source` string only; not proven that two sources are genuinely independent recordings at runtime. PENDING at behavior level.

Gate D3 - Absolute gate + separation from runner-up
- Input: candidates scoring near each other.
- Expected: require `best >= MATCH_THRESHOLD` AND `best - runnerUp >= MATCH_MARGIN`.
- Failure signal: a name assigned on a near-tie.
- Current: PARTIAL (code-level). `match` enforces `MATCH_THRESHOLD = 0.80` and `MATCH_MARGIN = 0.12` (`SpeakerLibrary.kt` companion). Thresholds are explicit starting values, not calibrated probabilities.

Gate D4 - Unknown retained when confidence insufficient; user prompted
- Input: speaker below threshold or ambiguous.
- Expected: label stays unknown (e.g. `Speaker N`), user prompted; no invented identity.
- Failure signal: wrong name assigned.
- Current: PARTIAL. `match` returns the speaker unchanged (default `UNKNOWN`) when gates fail. Prompting UI not implemented. PENDING at behavior level.

Gate D5 - Reject silent/short/overlapping/unusable samples; never mix speakers
- Input: silent/short/overlapping audio; two speakers in one sample.
- Expected: unusable samples rejected; one enrollment template never mixes two speakers.
- Failure signal: mixed-speaker template; silent sample enrolled.
- Current: PENDING. `SpeakerVoices.extract` selects samples; selection thresholds and overlap rejection not validated here (out of scaffold ownership); no runnable proof.

Gate D6 - Model-version / dimension compatibility
- Input: examples from two different embedding models or dimensions.
- Expected: compare only compatible model + dimensions; normalize and validate embeddings.
- Failure signal: cross-model cosine comparison.
- Current: PARTIAL. `match` filters examples by `it.model == speaker.embeddingModel`; `cosine` returns -1 on size mismatch. `valid` bounds 2..1024 and finite/nonzero.

Gate D7 - Local-only library; forget-person control; deletion removes examples but keeps name elsewhere
- Input: (a) inspect network/storage for library; (b) Forget person P; (c) delete note N that supplied P's example.
- Expected: library local to the Pixel; forget removes P's examples; deleting N removes N's example while retaining P's name and other recordings' examples.
- Failure signal: library leaves the device; deletion drops the person; forget leaves examples.
- Current: PENDING. Library file `speaker-library.json` in `filesDir` (local). `forgetPerson` is an unimplemented default (`Services.kt:41` throws). No deletion hook calls any speaker-library removal from a note source. `SpeakerLibrary` exposes no `forgetPerson` or `removeSource` method at all in the scaffold.

Gate D8 - Privacy: no voiceprints/credentials in exports
- Input: every export path (shared with B5).
- Expected: none exported.
- Failure signal: any exported.
- Current: PENDING. Absent.

Gate D9 - Calibration before production auto-labeling
- Input: known-same-person, known-different-person, ambiguous physical recordings.
- Expected: thresholds calibrated; automatic labels provisional until physical acceptance.
- Failure signal: automatic labels treated as validated without calibration.
- Current: PENDING. Comment in `SpeakerLibrary.kt` explicitly says thresholds are uncalibrated; provisional gating exists.

Biggest demonstrated gap, Track D: no forget-person / deletion lifecycle and no UI; auto-labeling uncalibrated and unproven on physical recordings.

---

## Track E - Combined regression and physical gates

Gate E1 - Android live/demo build, unit tests, lint pass
- Input: `./gradlew :core:testDebugUnitTest` and lint on the candidate.
- Expected: build and suite pass.
- Failure signal: compile errors.
- Current: FAIL at scaffold c2bf524. `:core:compileDebugKotlin FAILED` with two hard errors (see SCAFFOLD_CRITIQUE C1, C2).

Gate E2 - Firmware production build and host tests pass
- Input: firmware production build + host tests.
- Expected: pass.
- Failure signal: build/test failure.
- Current: PENDING (not run; separate track).

Gate E3 - In-place app update keeps audio and notes readable
- Input: install over baseline `95b2dfa`; read existing notes and audio.
- Expected: readable; no data loss.
- Failure signal: unreadable notes; lost audio.
- Current: PENDING. Not run. NoteCodec adds fields with safe defaults (`optStringOrNull`, `orEmpty`), which is promising but unproven physically.

Gate E4 - Raw ASR and audio timestamps survive correction and restart
- Same as A6, physical.

Gate E5 - Combined two-mode regression: continuous capture + standby intact
- Input: run two-mode capture/standby endurance.
- Expected: no regression vs baseline `95b2dfa`.
- Failure signal: capture dropout; standby power regression.
- Current: PENDING. Not run.

Gate E6 - Physical no-data-loss / capture / power gates on real device
- Input: real device recording through sync, transfer, durable receipt, then endurance.
- Expected: no data loss; capture intact; power guards intact.
- Failure signal: any loss or power regression.
- Current: PENDING. No device run; new pipeline not installed.

Gate E7 - Real recording correction quality (not synthetic)
- Input: real recording, real review.
- Expected: numeric protection and malformed/duplicate/missing/truncated rejection hold; correction quality reviewed by a human.
- Failure signal: invented facts/names/actions; numeric corruption.
- Current: PENDING. Safety heuristics (`differences` LCS bound, `CorrectionMemory` length checks) exist but are heuristics, not proof; no real-recording review.

Gate E8 - New pipeline on new notes first; reprocessing existing notes explicit
- Input: verify only new notes auto-enter the new pipeline; reprocess an old note only on demand.
- Expected: no silent reprocessing of existing notes.
- Failure signal: old notes reprocessed automatically.
- Current: PENDING. Not verifiable; review path unwired.

Biggest demonstrated gap, Track E: the candidate does not build (E1 FAIL), so no downstream physical gate can be evaluated.

---

## Cross-cutting gate discipline

- Every PROVEN PASS requires a rerunnable command or an immutable artifact path plus the observed output.
- Every physical gate requires a real device and a real recording; synthetic vectors never satisfy identity or correction-quality gates.
- Builders never judge their own candidate; a fresh-context critic inspects artifacts against this file and the plan.
- UI A/B gates require actual equal-viewport screenshots or interaction recordings with labels stripped; a verdict without artifacts is invalid.
- Thresholds (`MATCH_THRESHOLD`, `MATCH_MARGIN`) and correction heuristics are starting values; they are not evidence of accuracy.
