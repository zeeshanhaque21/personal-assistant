# Note Buddy gauntlet live progress

## Firmware compiles but runtime persistence fails

Lead compilation of both round-3.1 host binaries succeeds under C++11 with warnings treated as errors.
Actual merge/blob execution fails five assertions; persistence execution fails 15 of 41 checks, including healthy round trips.
The firmware builder resumed with a falsifiable byte-layout encoder/decoder spike rather than another untested theory.
No firmware integration, production compilation or flash is claimed.
See `FIRMWARE_ROUND_3_RUNTIME_VALIDATION.md`.

## Approved persistence integrated with memory and date

Persistence candidate `4356b2c` and its prerequisites merge cleanly into the integration branch.
A representative production-path software sample passes 63 tests across queue merge, address backfill, memory privacy and context protocol suites.
Forced full Gradle execution then passes 441 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips and demo Kotlin compilation.
All 54 core and six app result XML files are fresh.
Provider and firmware workers have resumed on the original selected route after user authorization to continue.
Those candidates, combined transport seams and physical acceptance remain open.
See `PERSISTENCE_INTEGRATION_VALIDATION.md` for executed scope and limits.

## Memory independently accepted software scope

Round-nine independent review passes every named memory falsifier with unchanged compiled-source harnesses: 156, 52, 42, 36, 27 and 59 assertions.
Lead source-hash verification matches the candidate committed in `2ba5f1d`.
Integrated Gradle already passed 386 core tests with two skips and 33 app tests, zero failures/errors and fresh XML.
Memory, date and persistence now have independent software-scope approvals; combined integration and physical acceptance remain open.
Memory review/delete/restart on a device is unverified, and post-rename readback mismatch is not executed fault coverage.

## Selective recovery-copy failure repaired

Lead execution reproduced four N4b failures after quarantine-copy creation failed while live replacement stayed healthy.
One-line short-circuit repair prevents live replacement unless the recovery copy was verified.
All six memory harnesses now pass: 156, 52, 42, 36, 27 and 59 assertions.
Forced integrated Gradle execution passes 386 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips, with fresh XML.
Independent round-nine review is running; physical gates remain open.

## Memory round-eight lead validation

The universal recovery-ordering candidate passes forced integrated Gradle execution: 386 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app XML files are fresh.
Independent memory review is running; recovery-copy verification and live replacement failures are separate evidence boundaries.
No device deployment or physical acceptance is claimed.

## Recovery ordering independent outcome

Memory round-seven criticism confirms all prior assertion sets and both original blocked-write fault shapes pass.
It reproduces the same unlink-before-write window in non-blocked recovery and identifies a missing failed-copy-verification guard by inspection.
The builder has resumed with a universal no-prior-unlink/no-unverified-replacement rule for both recovery branches.
Evidence is preserved in `MEMORY_PRIVACY_CRITIC_ROUND_7.md`.

## Optional-end date regression repaired

Independent date review confirms shifted-DST warnings and all previous named repairs, with only a blank-end regression remaining.
The lead reproduced that case with a tracked real-chain Gradle test, made the one-line blank-is-missing correction and reran full suites successfully.
Fresh totals are 384 core tests, zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
Final independent date recheck is running.

## Atomic memory recovery candidate validation

The memory builder completed the no-prior-unlink ordering and verified blocked-document readback, with a real failed temporary-path write reproduced before repair.
Lead forced full Gradle rerun passes 383 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips; all XML results are fresh.
Independent round-seven memory review is running; this candidate is not physical acceptance.

## Shifted-DST repair validation

The date builder completed atomic endpoint fallback and typed local grounding-failure evidence for the remaining shifted-DST warning case.
Lead full Gradle validation passes 383 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips, with all result XML fresh.
Independent round-four date review is running; no physical rendering or scheduling proof is claimed.
The integration working tree still contains separately owned memory work; the date commit does not include that source.

## Persistence independently accepted software slice

Candidate `4356b2c` has independent software-slice PASS.
The critic reran all five blocking production interleavings successfully, the full 375-test core suite with zero failures/errors and two skips, and both app compilations.
This closes the prior persistence software blockers, not combined integration or physical acceptance.
Named minor follow-ups and provider/geocoder/domain/firmware seams are preserved in `CONTEXT_PERSISTENCE_CRITIC_ROUND_3.md`.
The candidate is not yet merged into the integration branch.

## Persistence round-three candidate

The builder pushed `4356b2c69824e7f2dce1e09e6f236bdab4d008b4` on `fix/gauntlet-context-persistence`.
It reports the unchanged seven critic falsifiers now pass after five observed baseline failures, with corresponding tracked regressions.
Reported full-suite evidence is 375 core tests with zero failures and two skips, plus both app flavors compiling.
Independent review has resumed against the exact candidate and prior executable cases.
The candidate remains unintegrated and is not self-approved.
Explicit clearLocation/domain contextVersion propagation, provider uncertainty decoding and ActionRunner atomic mutation still require coordinated integration.
Physical offline geocoding, permission and BLE transport gates remain open.

## Latest narrowed independent findings

Date round-three criticism closes B1/B2/B4/B5 and earlier parsing failures, leaving shifted-DST uncertainty lost between grounding and warning generation, including a mixed-endpoint span.
Memory round-six criticism confirms earlier 156/52/42 assertion sets and blocked deletion/marker/stability fixes, leaving actual failed-write atomic ordering as one defect with two failing assertions.
One additional memory harness failure was identified by the critic as its own healthy-store assertion bug, not a product failure.
Both builders have resumed against the exact remaining caller and fault-injection cases.
Reports are preserved in `DATE_SAFETY_CRITIC_ROUND_3.md` and `MEMORY_PRIVACY_CRITIC_ROUND_6.md`.

## Latest integrated validation

Actual full Gradle tasks pass on the completed date round-three and memory round-six working tree: 379 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app XML files are fresh for this run.
Independent date and memory rechecks are running, and physical acceptance remains open.
Firmware host checks pass but independent runtime inspection rejects unchecked persistence, interrupted-write handling, metadata injection and frozen version downgrade.
Firmware repair is active against those findings, preserved in `FIRMWARE_CONTEXT_CRITIC_ROUND_2.md`.

Two worker launches reported Model unavailable for the requested WorkBuddy route.
The lead's initial claim of general model unavailability was unsupported and was corrected after a fresh exact catalog lookup returned the original route active.
Provider and persistence workers were relaunched explicitly on `omniroute/wbuddy/deepseek-v4.1-flash`, without model substitution.

## Latest provider and firmware evidence

Provider independent review confirms the 353-test suite but fails 14 of 37 additional tests, including parent timeout, clear intent, grant provenance and production uncertainty decoding.
The provider builder has resumed against those exact tests; codec/firmware propagation remains an integration gate rather than a provider-only proof.
Evidence is preserved in `CONTEXT_PROVIDER_CRITIC_ROUND_2.md`.
Firmware actual host recompilation now passes all 67 merge/typed-parse checks plus the existing context suite.
Independent firmware review is running; no production compile or flash acceptance is claimed.
Enrichment follow-up runs exceeded their deadlines without completed test evidence, so enrichment remains unvalidated.

## Strict date candidate independent outcome

Independent date round-two review is FAIL, while confirming the earlier input-format, invalid-date parsing, display-zone and refusal-wording repairs.
Remaining blockers cover explicit-offset end spans after date shifting, invalid/negative calendar prefill times, shifted DST gap/overlap times and time-only values anchored to processing day instead of recording day.
Named timezone abbreviations also bypass the intended numeric-offset grammar.
The builder has resumed against the existing project-local critic probes, with actual calendar-range validation requested rather than an unused parsing helper.
The critic's report is in `DATE_SAFETY_CRITIC_ROUND_2.md`.
No date candidate is independently accepted or deployed.

## Source handoff validation results

Lead actual firmware host compilation succeeds for both suites, but the new runtime merge/parse suite fails four approximate/version assertions while the existing context suite passes.
Lead enrichment Gradle validation fails before executing tests due to unresolved providerCode/providerCodeOf symbols.
Both builders have resumed against these executed failures; source-only handoffs are not counted as passing.
The strict date parser candidate is under independent recheck.
Details are preserved in `SOURCE_HANDOFF_VALIDATION.md`.

## Memory round-five independent outcome

The critic confirms the previous 156-assertion and 52-assertion harnesses pass under simplified recovery.
Its new 42-assertion harness reports 39 passes and three failures, plus non-atomic recovery and repeated-quarantine observations.
Remaining blockers are journal excerpts surviving deletion while learning is blocked, lenient recovery marker handling and unsafe blocked-state transitions.
The builder has resumed against the exact existing falsifiers, separating learning refusal from privacy cleanup.
Detailed evidence is preserved in `MEMORY_PRIVACY_CRITIC_ROUND_5.md`; the software gate remains failed and physical review/delete/restart unverified.

## Provider round-two candidate

The provider builder pushed `5a5851f0a0839c69a493025b4dee80931bacaf8b` on `fix/gauntlet-context-provider`.
It reports 353 core tests passing with two skips and live app compilation passing; these are builder claims pending independent verification.
Independent review is running against permission downgrade, cancellation, clear-location intent and clock uncertainty semantics.
The candidate is not integrated or deployed.

## Simplified memory recovery validation

The memory builder removed the damaged-JSON scanner in favor of a fixed content-free diagnostic for unparseable snapshots.
Recovered tombstones are persisted immediately, and unreadable deletion metadata causes durable learning refusal rather than silently clearing deletion history.
Lead full Gradle validation on the current integration tree passes 368 core tests with zero failures/errors and two skips, and 33 app tests with zero failures/errors/skips.
All result XML files were fresh; counts include other current integration tests, not only memory additions.
Independent round-five verification is running.
No new candidate was deployed; physical review/delete/restart remains open.

## Date independent review outcome

The date critic confirms the original already-correct-date travel regression is repaired at `d9b9ca7`.
It independently reproduces grounding bypass for alternate model date shapes, lenient/partial parsing that loses offsets or normalizes invalid dates, and inverted shifted overnight event spans.
The date builder has resumed with a strict shared parsing and span-preservation brief.
The report is preserved in `DATE_SAFETY_CRITIC.md`.
Physical warning rendering and AlarmManager behavior remain unverified.

## Latest round-four memory candidate

Independent round-four criticism confirms all 156 earlier assertions pass but reports seven failures in 52 additional assertions.
Remaining cases involve quote-damaged quarantine content, recovered tombstones lost before the next mutation and malformed deletion metadata not actually refusing learning.
The lead has directed simpler content-free recovery for unparseable snapshots instead of another heuristic parser, plus durable tombstone recovery and explicit fail-closed learning.
The builder is implementing that narrow policy; the gate remains open.
Evidence is preserved in `MEMORY_PRIVACY_CRITIC_ROUND_4.md`.

The builder completed a linear malformed-quarantine sanitizer and load-time cleanup of skipped tombstoned journal evidence.
It also preserves recoverable tombstones independently of unsupported entry versions and documents the non-eviction policy.
Actual lead Gradle validation passes 357 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All result XML files were fresh.
Independent round-four review is running; worker-reported 156/156 critic-harness success is not yet independent acceptance.
No candidate was deployed, and physical review/delete/restart remains open.

## Persistence round-two handoff

Independent recheck of `fec036f` is FAIL despite confirming its full 357-test suite passes.
Five additional executed falsifiers fail: reprocess enrichment loss, pre-READY edit loss, review-write rename loss, address-less backfill starvation and version overflow.
The builder has resumed against the exact scratch tests, with the candidate still unintegrated.
Evidence and integration follow-ups are preserved in `CONTEXT_PERSISTENCE_CRITIC_ROUND_2.md`.

The persistence builder reports pushed candidate `fec036f5193f3c5f630e53c177d40740ae72e6b0` on `fix/gauntlet-context-persistence`.
Reported changes cover revision-based queue merge, mutex-protected repository writes, review-refresh deadlock removal, bounded connectivity-triggered geocoding, start-first freshness, version/clear wire handling and fixed failure messages.
Builder evidence reports 357 core tests with zero failures and two skips, plus compilation of both app flavors.
These results are builder-reported, not independent lead execution or acceptance.
The prior independent persistence critic has been resumed to recheck the exact candidate against its previous falsifiers.
The candidate remains unintegrated pending review.
Cross-slice domain contextVersion ownership and remaining ActionRunner/PhoneRecorder whole-note writes require integration checks.
Physical offline geocoding, permission denial and BLE context transport remain unverified.

## Latest round-three memory validation

Independent round-three criticism has now completed: 156 assertions, 149 pass and seven fail.
It confirms durable tombstones, replayed deletion state, edit relevance and concurrency, but finds skipped journal evidence left on disk, torn quarantine excerpts and regex stack overflow on long malformed input.
The builder has resumed against the existing critic falsifiers; the memory gate remains failed despite the full Gradle pass.
The evidence is preserved in `MEMORY_PRIVACY_CRITIC_ROUND_3.md`.

Actual integrated Gradle core and app unit suites pass: 352 core tests, zero failures/errors and two skips; 33 app tests, zero failures/errors/skips.
Every result XML was fresh for this run.
The round-three candidate adds durable tombstones, deletion replay cleanup, recursive quarantine sanitization and retained relevance evidence on entry editing.
Independent round-three criticism is pending, and physical learn/delete/restart remains open.
No new candidate APK or firmware was deployed by this validation.

## Current exit condition

Every required gate in the approved full plan and acceptance contracts must pass independent verification before PR #15 merges.
Blocked physical gates remain blocked, not waived.
This page is updated by the lead as evidence arrives.

## Active work

| Piece | Builder | Independent critic | State |
| --- | --- | --- | --- |
| Shared learning, sharing, dates, native packaging and remote streaming | Integrated candidates | Native Sonnet fresh-context software critic | Review running |
| Recording context capture, provider, persistence, transport | Repair tasks being assigned | Native Sonnet fresh-context context critic | FAIL from source inspection; reproduction required |
| Real Pixel transcription and remote enrichment | Lead owns device; isolated backend worker being assigned | Independent software critic and physical readback | 52 Ready, one long note transcribing; enrichment still warns |
| Firmware deployment | Lead | Hash verification and serial evidence | Uploaded, hashes verified, BLE boot observed; functional gates pending |
| Receiver sharing, speaker calibration, permission/clock/sleep/endurance | Lead serial device validation | Actual artifacts required | Pending |

## Latest software round

Independent software critique failed with deleted correction evidence resurrecting, same-process contextual gating loss and timezone-dependent action times.
Issue #26 tracks these software/privacy gaps; issue #27 tracks recording-context gaps.
Isolated provider, persistence, firmware and enrichment builders are active.
Memory and date builders have disjoint ownership in the integration tree and cannot run shared Gradle or mutate git.
Treehouse timed out allocating a fifth tree and left an existing path not listed as a lease; the lead did not delete or overwrite it.

The lead reproduced both export honesty failures with the actual renderer: legacy creation time masqueraded as Recorded, and missing fix age omitted freshness uncertainty.
Both regression tests failed before the patch and passed afterward.
The export now distinguishes unknown recording start from note creation and explicitly labels unknown location freshness.
The voiceprint quarantine policy regression also failed before the patch and passed afterward.
All file-domain data is excluded from automatic cloud backup and device transfer, covering both existing and future variable quarantine filenames; preferences outside that domain retain their policy.
Latest focused run: 27 export tests and two backup-policy tests, zero failures/errors/skips.
This is software policy/renderer proof, not an actual Android backup or recipient playback test.

Latest read-only Pixel observation: 53 notes, 52 Ready, one Transcribing, no Failed.
The 61-minute note `0-36` still reports Transcribing without a persisted error; active PID is 3704.
The inspected current-PID log window had no matching progress/error lines, so forward progress is unproven.
Note `0-38` still has an enrichment warning and no summary.
No app restart, replacement or batch retry was performed.

## Candidate handoffs

Export/backup independent critic returned F5 PASS at policy level and F7 PASS at renderer level, with non-blocking coverage/uncertainty follow-ups.
Its report is preserved in `EXPORT_BACKUP_CRITIC.md`; no independent Gradle execution or actual backup is claimed.

Provider candidate `27ebbcb` is pushed on `fix/gauntlet-context-provider`.
Builder reports fail-first lifecycle/coarse/unknown-fix regressions and 337 core tests with zero failures and two skips; independent critic is running.
Persistence candidate `963fcf0` is pushed on `fix/gauntlet-context-persistence`.
Builder reports six focused tests, 326 core tests with zero failures/errors and two skips, and app Kotlin compilation; independent critic is running.
Neither candidate is integrated yet.

Firmware worker could write but could not execute or commit because shell was denied.
Lead compiled and ran the new merge/version host test (28 checks pass), existing context host suite and serializer/clock host smoke successfully.
Firmware WIP candidate `3d1a85a` is pushed on `fix/gauntlet-firmware-context` for independent review, not integrated or flashed.
Production Arduino compile exceeded 300 seconds with no retained compiler output, so production compilation remains unverified.
Focused Android version test also timed out before producing a test report.
Explicit `clearLocation` and `contextVersion` require phone sender/persistence integration before the protocol candidate can close any whole-system gate.

Enrichment worker delivered source and local HTTP integration tests but shell was denied, so no tests or commit were performed by that worker.
Lead's focused test attempt also timed out without a result; independent privacy/parser critique is running on the written candidate.
No real Pixel enrichment success is claimed.

Memory privacy repair is committed/pushed as `01a9fff`, with independent criticism still pending.
The lead corrected the old repository-flow test that required another note's raw excerpt in a remote hint.
Actual focused Gradle validation now passes six new memory regressions and ten repository review-flow tests, zero failures/errors/skips.
This is current source compiled through Gradle, not reused stale harness classes.
Real learn/delete/restart behavior on the Pixel remains unverified.

## User-authorized physical test

The user made both devices available, unlocked and charged the Pixel and explicitly removed the long transcription as an interruption constraint.
The lead exercised real Standby to Always on to Standby acknowledgements on the shipped ESP32.
The firmware finalized `note_053` after a synthetic test phrase and reported one note, zero dropped frames and no recording error over the 75-second always-on session.
The sample is not yet independently WAV/transcript validated.
Sync progressed on older large note `0-51` while the phone still showed the long note Transcribing, with a retained partial growing beyond 108 MB.
The short sample is behind that older pending transfer; no partial or recording was discarded.
USB power suppressed sleep, so standby battery/sleep acceptance remains open.
Detailed observed versus pending proof is in `PHYSICAL_TEST_SESSION.md`.

Fresh critics rejected the memory candidate's crash/delete races, the provider candidate's coarse-downgrade/cancellation gaps, the persistence candidate's review-merge/backfill/date-anchor gaps, the firmware candidate's runtime/version/clear gaps and the enrichment candidate's diagnostics privacy/cancellation/tool-call gaps.
Normal-path passes do not close these failed invariants.
No failed candidate was flashed or installed.

Subsequently all three pending recordings arrived, including short sample `0-53`.
The actual phone receipt ledger includes `0-51`, `0-52` and `0-53`.
Full-file decoding of `0-53` proves valid mono 16 kHz/16-bit PCM with matching RIFF/data/frame sizes, 6.504 seconds and non-silent samples.
The sample remains Queued behind older processing, so phrase recognition and remote enrichment are not established.
Detailed waveform/hash/context evidence is appended in `PHYSICAL_TEST_SESSION.md`.

## Second privacy and date round

The memory builder added self-contained replay records, durable deleted-source tombstones, sanitized quarantine copies, no-evidence shared-hint suppression and torn-tail append separation.
It reports differential isolated proof; the lead's actual integrated Gradle run confirms all 13 new memory/privacy tests pass.
Independent memory criticism is running again, including the disputed stale-forget crash residue.
Legacy tests were migrated to require sanitized recoverable vocabulary rather than raw quarantine bytes or ungated shared hints.

The integrated core run executed 345 tests, with one remaining failure and two skips after those expectation migrations.
The remaining failure is an actual date contract gap: already-correct tomorrow timestamps remain offset-less rather than being grounded to the recording zone.
The date builder is repairing that fail-first regression; the lead did not weaken the assertion.
The app test task did not run after the core failure, so prior app XML is not fresh acceptance evidence.

Provider, persistence and firmware builders have resumed against their independent critic defects in their existing isolated leases.
The enrichment builder is repairing diagnostics privacy, ambiguous tool assembly and production request/cancellation proof.
These candidates remain unaccepted and undeployed.

The deployed production-class probe subsequently processed the real captured sample: 18 timed words, one speaker/run, GPU `gpu_fp32`, no fallback or reported failure.
Its transcript differs from the 19-word script at "Note" versus "No" and an omitted "the"; no perfect-accuracy claim is made.
The user-authorized app stop preserved both original audio files and metadata and occurred only after confirming no partial transfers were active.
The probe does not mutate the persisted queue or run enrichment, so sample `0-53` remains Queued.
Three measured idle battery readings were 36.0 C and thermal status was light; only a small functional smoke ran, not a benchmark/batch.

The date builder extended offset normalization to already-correct and explicit dates after the actual failing regression.
Lead focused Gradle validation now passes 35 core date/suggester tests and 33 app tests, with zero failures/errors/skips.
Full-core acceptance and independent date approval remain pending.

Independent memory round-two criticism executed 58 fresh-source crash/concurrency assertions: 50 pass and eight fail.
It confirms that self-contained evidence repairs the originally disputed forget/relearn residue without a sequence protocol.
It still reproduces a delete replay hole, tombstones lost after a later save, an invalid-shape quarantine leak and shared-entry edit usability loss.
The memory builder is running a real-generated-residue spike before a third repair, rather than inventing another persistence theory.

## New independent context findings

The context critic found suspected address loss through stale queue upserts, successful-fix listener leaks, missing offline geocode backfill and incorrect approximate/freshness semantics.
It also found missing context versioning, guessed time synchronization, revoked-location retention and mixing of stale location fields on the firmware.
These findings are source-inspection failures, not newly executed reproductions.
Builders must reproduce each responsible boundary and repair it before a new independent review.
The critic could not write its report because its tool permissions denied editing; the lead preserves its findings in `CONTEXT_FINAL_CRITIC.md`.

## Device safety

No process restart, reinstall or firmware flash while a real transcription is active without an explicit loss decision.
Existing phone data and preupdate ESP32 flash backups are gitignored, local and mode 600.
No screenshot, transcript, voice sample or credential is published without explicit approval.
Builders do not control either physical device.
