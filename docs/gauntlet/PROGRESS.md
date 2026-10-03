# Note Buddy implementation gauntlet

## Reference and exit conditions

The approved reference is [the full plan on dev](https://github.com/zeeshanhaque21/personal-assistant/blob/dev/docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md), merged through PR #16.
The regression reference is the existing Note Buddy implementation at `95b2dfa` and its reproducible software/device behavior.
The implementation lives in draft PR #15 and must not be merged solely because builders report successful compilation.
Each completed candidate requires an independent fresh-context critic, runnable acceptance evidence and explicit remaining physical gates.
Blind UI comparisons require actual comparable screenshots or recordings; no inferred or simulated verdicts count as physical proof.

## Parallel workers

All workers use `omniroute/wbuddy/deepseek-v4.1-flash` in separate Treehouse-leased worktrees.
Every spawn carries explicit context-mode, codebase-memory-mcp, rtk, caveman ultra and ponytail full rules.

| Track | Branch | State | Owned outcome |
| --- | --- | --- | --- |
| Review and learning | `feat/note-review-learning` | Independently passed; PR #19 merged into integration | Required review, inline correction decisions, raw preservation, local correction memory and its UI |
| Combined sharing | `feat/note-share-audio-transcript` | Hardening complete; focused independent retest running | Audio plus complete transcript/metadata, safe URI grants, unreviewed warning and explicit ZIP fallback |
| Recording context | `feat/note-recording-context` | Capture-latency and atomic geocode-merge repair active | Firmware/phone recording-start time/location snapshots, transfer metadata and native reverse geocoding |
| Global speakers | `feat/note-speaker-library-ui` | Guarded enrollment candidate under concurrency retest | Local enrollment, provisional identity matching, unknown-speaker prompts, forget/deletion lifecycle |
| Independent gates | `docs/notebuddy-gauntlet-gates` | Initial critique complete | Concrete pass/fail acceptance matrix and immutable-scaffold critique |
| Sharing candidate critique | `docs/share-candidate-gauntlet` | Initial candidate rejected; findings routed | Independently inspect actual exports, grants, lifecycle and review warnings against track B |
| Speaker candidate critique | `docs/speaker-candidate-gauntlet` | Candidate rejected; findings routed | Independently verify enrollment, identity lifecycle, privacy and unknown fallback against track D |
| Sharing corrected-candidate critique | `docs/share-candidate-gauntlet-v2` | Software PASS; remaining findings routed | Retest corrected candidate and real share wiring without relying on builder reports |
| Recording-context candidate critique | `docs/context-candidate-gauntlet` | Candidate rejected; findings routed | Independently test snapshot timing, protocol agreement, freshness and durable transfer metadata |
| Speaker corrected-candidate critique | `docs/speaker-candidate-gauntlet-v2` | Candidate rejected; reload/deletion regressions routed | Retest consent, privacy, content identity and enrollment after note reload |
| Sharing hardening critique | `docs/share-candidate-gauntlet-v3` | Fresh focused critic launched | Verify file-validation races, nonempty plans and actual shipped confirmation seam |
| Review/learning corrected-candidate critique | `docs/review-learning-gauntlet-v2` | Candidate rejected; snapshot-loader failure routed | Verify malformed-anchor isolation, persisted evidence and damaged-row tolerance |
| Speaker persisted-lifecycle critique | `docs/speaker-candidate-gauntlet-v3` | Candidate rejected; deletion race routed | Verify restart enrollment, consenting-source provenance and actual local recompute wiring |
| Learning snapshot-loader critique | `docs/review-learning-gauntlet-v3` | Candidate rejected; lead persisted permission-blocked report | Verify mixed-row recovery, corrupt-byte quarantine and failure-safe later persistence |
| Recording-context corrected-candidate critique | `docs/context-candidate-gauntlet-v2` | Candidate rejected; latency and stale-write findings routed | Verify bounded real transport, clock trust, reachable geocoding and capture latency |
| Typed memory preservation critique | `docs/review-learning-gauntlet-v4` | Software PASS; report integrated | Verify strict schema types, exact-byte preservation and fail-closed mutations |
| Speaker guarded-consent critique | `docs/speaker-candidate-gauntlet-v4` | Fresh focused critic launched | Verify deletion-safe enrollment, concurrent edit preservation and library lock ordering |
| Review/learning candidate critique | `docs/review-learning-candidate-gauntlet` | Candidate rejected; findings routed | Independently verify approval gates, persistence, learning eligibility, metadata refresh and concurrent-edit safety |

## Review and learning candidate

Draft worker PR #19 contains candidate `d8750cd`, with core wiring, codec persistence, review UI, journal/race guards, learning controls and future-pass hints.
The builder reports 169 core tests and 12 app tests passing, plus a live debug build.
Its representative fake flow covers review, approval, learning and a later note's hints.
The [independent review](REVIEW_LEARNING_CANDIDATE_REVIEW.md) confirmed the main review, approval, learning eligibility, race and durability flows using 71 cases across five compiled-class harnesses.
It rejected the candidate for two correction-memory defects: invalid offsets mutate cached vocabulary before throwing, and malformed stored rows can disable entries and hints.
The original builder is adding pre-mutation range validation and per-row parsing isolation with cold-reload regression evidence.
Corrected candidate `d1c8b8b`, fix `75fc222`, validates anchors before mutation, filters invalid persisted corrections and isolates damaged memory rows across read/edit/delete paths.
The builder reports 173 core tests and 12 app tests with zero failures plus a live build.
A fresh critic is independently testing malformed anchors, mixed valid evidence, real repository approval and cold reload before integration.
The [learning retest](REVIEW_LEARNING_CANDIDATE_REVIEW_V2.md) confirmed the previous fixes but found strict snapshot-root parsing still throws before tolerant row decoding can run.
Malformed version fields, missing arrays and non-object array entries reproduced the failure in actual compiled classes.
The builder must reproduce a snapshot-loader spike, preserve corrupt original bytes and recover valid neighboring rows without silently overwriting the store with empty data.
Snapshot candidate `3dfdd1e`, fix `2a4d65c`, was preceded by a real persisted-loader spike reproducing nine failures; identical falsifiers then reported 25 passes.
The builder reports tolerant root/row handling, exact-byte quarantine for unsupported or unparseable snapshots, 180 core tests and 12 app tests with zero failures, and a live build.
A fresh critic is testing actual recovery and subsequent persistence, including quarantine failures and preservation of original corrupt bytes.
The [snapshot recovery retest](REVIEW_LEARNING_CANDIDATE_REVIEW_V3.md) reproduced coercion of invalid schema versions and row types, wrong-typed arrays silently treated as empty, and original-byte loss after quarantine failure followed by save.
The lead persisted the critic's report because that read-only agent could not write its artifact; no critic commit is claimed.
The builder must add these exact persisted falsifiers before repair, use strict typed decoding and prevent all replacement writes unless exact original-byte preservation succeeds.
Typed-schema candidate `113c6bf`, fix `5a611bb`, rejects coerced version/row types, preserves wrong-typed roots and marks the store unwritable if preservation cannot be verified.
The builder reports a 56-case passing persisted spike, 185 core tests and 12 app tests with zero failures plus a live build.
A fresh independent critic is retesting the four prior falsifiers and forced preservation failure before integration.
The [independent V4 review](REVIEW_LEARNING_CANDIDATE_REVIEW_V4.md) passed 107 probes, including real preservation failure, exact-byte retention, strict types and cold reload.
PR #19 is merged into `feat/note-context-speaker-library`; it is not released to `dev`.
The lead reran the representative repository review-learning flow and the combined core/app suites plus live build on integration commit `6f97266`.
Integrated results were 185 core tests and 12 app tests, zero failures/errors, two optional core skips and BUILD SUCCESSFUL.
On the user's request to review and merge open PRs, #12 remains gated on physical two-mode acceptance, #15 on complete integration/device gates, and #17/#18/#20 on their exact-head independent retests.
The full Treehouse pool was handled by returning a completed clean critic lease and re-leasing that slot, not by deleting a worktree or increasing the pool.
Actual Pixel rendering, badge/notification persistence and Finish-review behavior remain pending.

## Sharing candidate

Draft worker PR #17 contains candidate `ed3dfa9`, with implementation `009f1fd` and test commit `68cf47a`.
The builder reports a passing core unit suite and live debug build, with 28 sharing tests including exact audio-byte and complete Unicode export/ZIP readback.
The candidate includes safe provider/staging helpers, a combined share sheet, an explicit ZIP choice and an unreviewed confirmation.
The independent critic's [actual-artifact review](SHARING_CANDIDATE_REVIEW.md) confirmed byte integrity, Unicode, ZIP structure, provider scope and exclusion of voiceprints, but reproduced three software blockers.
Partial/transcribing notes could be exported as complete, pending corrections appeared as applied, and unreviewed confirmation could discard the selected ZIP mode.
The critic also found that notes without a Transcript object could not reach the explicit audio-only share option.
These failures were sent back to the original sharing builder for regression tests and a corrected candidate.
Corrected sharing candidate `da2e1cc`, code `35e8ac8`, now has status-aware completeness, truthful correction sections, mode-preserving confirmation and an audio-only entry for pending transcripts.
The [fresh critic v2](SHARING_CANDIDATE_REVIEW_V2.md) independently passed the software gates, reproduced all four fixes and confirmed exact audio bytes, Unicode, ZIP, privacy and Markdown compatibility.
Its independent harness reported 53 passing probes and one deliberately over-strict probe, analyzed in the review rather than hidden.
The critic also ran 178 core tests and 19 app tests with zero failures, two optional core skips and a successful live build.
Remaining findings concern path-only audio eligibility, empty audio-only plans after a disappearing file and tests exercising an unused stateful helper rather than the actual Compose flow.
The builder is fixing these narrowly and correcting the handoff claims before integration.
Hardening candidate `90c6a38`, code `4ff4695`, now validates finalized audio off the UI thread and again during staging, fails audio-only plans with missing attachments and removes the unused stateful helper.
The shipped confirmation seam is now shared with the tests, with obsolete pending confirmations reset on note/review changes.
The builder reports 207 tests, zero failures and two optional skips plus a live build; a fresh critic is independently retesting the changed paths before integration.
Recording-location export still depends on integrating the context worker's schema into the ShareContext seam.
Actual WhatsApp receiving behavior, device artifacts and screenshots remain pending.

## Speaker candidate

Draft worker PR #18 contains candidate `38025ce` with feature commit `3e18a06`.
The builder reports a passing live build and 156 core tests, zero failures, two optional skips.
The candidate includes enrollment/naming UI, library controls, deletion/forget lifecycle, bounded voice extraction and cloud-backup exclusions.
The [independent speaker review](SPEAKER_CANDIDATE_REVIEW.md) reproduced enrollment despite Remember-OFF, duplicate audio counted as independent recordings and biometric exposure through device-transfer backup.
It also found remembered-voice claims without valid embeddings and stale note references after forgetting voices.
The original speaker builder is fixing these issues with repository-level consent, content-identity and privacy regression tests.
Corrected candidate `c14ce80`, fix `1769200`, separates labeling from explicit opt-in enrollment, uses audio-content hashes for evidence independence and excludes embeddings from persisted note JSON.
It also adds device-transfer note exclusions and truthful label-only state when voice enrollment is unavailable or forgotten.
The builder reports 170 core tests passing, zero failures, two optional skips and a successful live build.
A fresh critic is checking actual repository persistence and reload, including whether explicit enrollment still works after removing saved embeddings and whether deletion correctly tracks hashed evidence.
The [speaker retest](SPEAKER_CANDIDATE_REVIEW_V2.md) confirmed consent and privacy fixes but reproduced silent enrollment failure after note reload and deletion of evidence still owned by a retained confirmed duplicate.
The builder must first reproduce a small persisted-lifecycle spike comparing same-session and reloaded consent, and first-versus-last duplicate deletion.
The repair must recompute voiceprints locally only at explicit consent and track consenting note provenance separately from content-based independence.
Unconfirmed duplicates must not retain deleted biometric evidence, and unavailable enrollment must not return a false remembered-voice claim.
Persisted-lifecycle candidate `0b5cf27`, fix `2cb8178`, now recomputes embeddings locally at explicit consent after reload and tracks consenting note provenance separately from content/model independence.
The builder reproduced the original failure first, then reports nine passing lifecycle scenarios, 180 core tests with zero failures and two optional skips, plus a successful live build.
A fresh critic is checking actual repository reload, first/last consenting-source deletion, production extractor wiring and truthful unavailable-state handling.
The [speaker lifecycle retest](SPEAKER_CANDIDATE_REVIEW_V3.md) passed four independent cases but reproduced a race that writes a deleted note back after suspended voice recomputation.
The demonstrated case resurrected the note record and identity claims, not biometric examples, because its audio had already been deleted.
The builder must reproduce the barrier-controlled race and commit identity updates atomically against the latest retained note, without holding a repository lock over voice extraction.
Concurrent deletion must win without leaving note/index/library artifacts, and concurrent user edits must not be overwritten by a stale captured note.
Guarded speaker candidate `2e33063`, fix `2b8fa5d`, re-reads the latest note inside a deletion-shared repository mutex before enrollment and identity-only commit.
The builder reports reproduced-before/fixed-after race evidence, preservation of concurrent title edits, refusal after library clear, 190 passing core tests with two skips and a live build.
A fresh critic is checking atomicity of the library revision guard, lock order, actual default recomputation and persisted deletion outcomes.
Follow-up issue #21 is disclosed for a reported silent no-op; any related approved-consent behavior must be assessed rather than counted as complete automatically.
No speaker candidate has passed the software gates yet.
Similarity thresholds remain uncalibrated, and no real speaker-identification accuracy or physical UI acceptance is claimed.

## Initial critic result

[Acceptance gates](ACCEPTANCE_GATES.md) and [scaffold critique](SCAFFOLD_CRITIQUE.md) are integrated from the independent critic's commit `24cfb45`.
The representative `NoteCodecTest` run on scaffold `c2bf524` stopped at Kotlin compilation with two demonstrated errors.
The review/learning builder owns the import/name-shadowing fix in `NoteBuddyCore.kt` and the cross-module nullable-review fix in `CorrectionMemory.kt`.
Each isolated builder may apply the same narrow fixes if they block validation; the lead will deduplicate them during integration.
The critic also confirmed missing review call sites/UI and missing speaker deletion/forget lifecycle; these findings were routed to the responsible builders.
The integrated build gate remains failed/pending until a new representative run passes.
Helper code, synthetic embeddings and constructed share intents do not establish the required end-to-end behavior.

## Recording-context candidate

Draft worker PR #20 contains candidate `a4eaabc`, firmware `40ca704` and Android `32b475e`.
The builder reports a passing firmware compile and host test, 152 Android unit tests with zero failures, a live debug build and two passing CI jobs.
The candidate adds BLE/HTTP context exchange, recording-start snapshots, preserved metadata keys, Android context persistence and best-effort native geocoding.
The [independent context review](CONTEXT_CANDIDATE_REVIEW.md) rejected the candidate despite passing host and Android tests.
Fresh-location and reverse-geocoding helpers have no production callers, typical context payloads exceed the BLE cap and are silently skipped, malformed metadata can become false zero-valued fixes, and cold boot can expose an untrusted timestamp as precise.
The original builder is fixing actual orchestration, bounded transport delivery, strict parsing and recording-start clock trust with representative roundtrip regressions.
The critic also flagged snapshot-time drift and inconsistent transport bounds; these are included in the fix request.
The critic did not verify a production firmware compile, so that gate requires fresh recorded evidence alongside the corrected candidate.
Corrected candidate `ebdea97` wires fresh-fix and asynchronous geocoding paths, compacts context fields for BLE, rejects malformed numeric tokens and encodes device recording-start clock trust.
The builder reports passing host and tracked roundtrip tests, a production firmware compile, 162 Android tests with zero failures and a successful live build.
A fresh critic is independently checking payload size including transport envelopes, actual firmware trust/parse wiring and whether awaited location requests delay capture or transfer.
An eight-second timeout or runCatching wrapper alone does not prove a location request is non-blocking.
The [context retest](CONTEXT_CANDIDATE_REVIEW_V2.md) confirmed the bounded payload, strict numeric parsing and clock fields but reproduced an eight-second capture-start delay from the awaited fresh fix.
It also found GPS waiting in the handshake and a delayed full-note geocode write that overwrites concurrent edits or resurrects deleted records.
The builder must reproduce the critical-path and stale-write topology before using cached-only capture snapshots, independent future-fix refresh and an atomic context-only commit against the latest retained note.
Order-independent legacy timestamp parsing, replacement of owned metadata keys and honest quantization accuracy are included in the repair request.
Context export and action-date grounding remain integration dependencies; hardware behavior, location accuracy and standby/capture regressions remain unverified.

## Integration policy

The lead integrates candidate commits into `feat/note-context-speaker-library`, preserving changes from every track.
Workers must not install apps, flash firmware, change phone permissions or run competing device workloads.
Software checks do not establish real WhatsApp receipt, speaker-identification accuracy, recording-context hardware behavior or battery savings.
After each builder finishes, send its actual candidate and artifacts to a separate critic and route demonstrated failures back to the responsible builder.
Do not declare a gate passed without its recorded evidence.

## Published decisions

The full plan is merged on `dev`.
The implementation remains in progress and no new app or firmware has been deployed.
Canonical spawn defaults are also recorded in `~/AGENTS.md`, including a literal MODE RULES preamble for new and resumed agents.
