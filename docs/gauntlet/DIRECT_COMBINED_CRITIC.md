# Direct combined critic: d5d9cac

## Verdict

**BLOCK: cancellation is still swallowed at the queue boundary.**
The remote HTTP cancellation repair passes an independent real-coroutine, real-socket check.
The requested core/app suites and all five independently compiled firmware host tools pass.
Those results do not close the queue propagation counterexample or any physical acceptance gate.

Reviewed production source at `d5d9cac0a3a2977943a8c4a35a7fc5e03ec23da2` on 2026-10-03.
During review, HEAD advanced to `d7084b581589662e6aff0444261e42c27f391020`; that commit changes only `docs/gauntlet/DIRECT_INTEGRATION_REPAIR.md`, not production source.
No production edits, git writes, deployment, flashing, or device actions were performed.
Existing progress, PR-body, and runtime-validation documents were preserved.

## Reproduced blocker

### P2: `ProcessingQueueImpl.suggestNow` converts cancellation into ordinary enrichment failure

Location: `app/android/core/src/main/kotlin/app/notebuddy/core/queue/ProcessingQueueImpl.kt:413-424`.
The `catch (t: Throwable)` catches `CancellationException`, persists a generic enrichment failure under `NonCancellable`, then returns without rethrowing cancellation.
Execution can reach the settled-review refresh logic at lines 429-445 after that catch.
This fails the explicit requirement that queue cancellation not be swallowed.

Independent reproduction calls the actual public `resuggest` entry point, using existing queue fixtures and the shipped injected suggester seam.
The injected suggester throws `CancellationException("provider cancelled")`.
The real queue returns normally rather than propagating that exception.
This check deliberately tests exception propagation with an otherwise live caller; it does not claim that swallowing the exception revives an already-cancelled parent Job.

Run from the project root after the core suite compiles production/test classes:

```sh
rtk proxy python3 build/gauntlet-direct-critic/run_http_critics.py
```

Observed output:

```text
PASS real coroutine IO child cancellation: 2 ms
PASS guard disposal and later request isolation
DirectHttpCritic exit 0
BLOCK: actual queue swallowed CancellationException; resuggest returned normally; status=READY; enrichmentError=Transcript enrichment failed: Processing failed. Try again.
QueueCancellationCritic exit 2
```

Reproduction source: `build/gauntlet-direct-critic/QueueCancellationCritic.java`.
HTTP check source: `build/gauntlet-direct-critic/DirectHttpCritic.java`.
Runner: `build/gauntlet-direct-critic/run_http_critics.py`.
All reproduction fixtures and class outputs remain inside the owned scratch directory.

Required repair: retain bounded READY-state cleanup and `finally` cleanup, then rethrow cancellation before the post-run refresh path.
Add a regression requiring `resuggest` to propagate the exception while preserving transcript/audio and clearing active/enrichment state.
The reviewer did not implement this repair.

## Fresh execution evidence

Working directory for Gradle: `app/android`.
All commands ran foreground, with bounded subprocess timeouts and `--max-workers=1`.

Representative sample ran before the full suite:

```sh
env JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk rtk proxy ./gradlew :core:testDebugUnitTest --tests '*RemoteLlmCancellationTest' --tests '*RecordingContextProviderLifecycleTest' --tests '*AddressBackfillSweepTest' --tests '*BackfillCoordinatorTest' --console=plain --max-workers=1
```

Result: exit 0, 2.81 seconds, 55 tests across four fresh XML suites, zero failures/errors/skips.
Breakdown: HTTP cancellation 4, provider lifecycle 39, address sweep 8, coordinator 4.
The HTTP regression opens a real local TCP connection, stalls the response, cancels the parent, and requires socket EOF within five seconds.

Full rerun:

```sh
env JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk rtk proxy ./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:compileDemoDebugKotlin --rerun-tasks --console=plain --max-workers=1
```

Result: exit 0, 16.24 seconds, 55 Gradle tasks executed.
XML counts were aggregated in Python only from files newer than the command start, not copied from prior reports.
Core: 58 fresh suites, 508 tests total, 506 executed successfully, zero failures/errors, two skips.
App: six fresh suites, 33 tests, zero failures/errors/skips.
Skipped core cases are `TemplateDumpProbeTest.probe` and `ModelTypePatchProbeTest.probe`.
Demo Kotlin compilation passed.
Gradle deprecation warnings and the existing `BatteryUnknown` icon deprecation remain; no lint run is claimed.

Fresh XML directories:
- `app/android/core/build/test-results/testDebugUnitTest/`
- `app/android/app/build/test-results/testLiveDebugUnitTest/`

Firmware working directory: `firmware/note-buddy`.
Each named tool was compiled independently, then executed with a 30-second bound.

```sh
rtk proxy c++ -std=c++11 -Wall -Wextra -Werror -I /Users/zeeshanhaque/Documents/Arduino/libraries/ArduinoJson/src tools/recording_context_blob_spike.cpp -o ../../build/gauntlet-direct-critic/d5d9cac_recording_context_blob_spike
rtk proxy ../../build/gauntlet-direct-critic/d5d9cac_recording_context_blob_spike
```

Repeat the same compile/run recipe with these names:
- `recording_context_persistence_test`: exit 0, 52 checks, zero failures.
- `recording_context_merge_test`: exit 0, zero failures.
- `recording_context_test`: exit 0, validation/absence/stale/zero/round-trip PASS.
- `recording_context_e2e_smoke`: exit 0, BLE budget, malformed metadata, and untrusted cold-boot clock checks PASS.
- `recording_context_blob_spike`: exit 0, populated and empty-clear blob round-trips PASS.

## Actual production wiring review

### Remote cancellation and privacy

`RemoteLlmBackend.kt:58-91` attaches a child `Job` to the supplied cancellation Job, cancels the actual OkHttp call when that guard cancels, and disposes the handler before completing the guard.
The independent HTTP check launches blocking production `complete` inside a real `Dispatchers.IO` coroutine child, cancels its parent, and observes exception propagation plus socket closure in 2 ms in this run.
A separate successful request is followed by cancellation of its old parent; the OkHttp cancellation counter stays zero, and a later request succeeds.
This verifies guard disposal, not merely source appearance.

HTTP error bodies are not read into the error at `RemoteLlmBackend.kt:62-65`.
Unexpected exceptions are replaced with fixed safe text at lines 81-85; `describeFailure` also uses fixed messages.
Fresh `RemoteLlmBackendTest.httpErrorIsReportedWithStatus`, cancellation privacy checks, and the full queue privacy test pass.
JSON and SSE completion decoding allow only `stop` or `tool_calls` at lines 97 and 123-125; missing SSE completion is rejected at line 140.
JSON null content is not converted into the literal word `null`.

`TranscriptEnricher.kt:60-64,90-92` rethrows cancellation during correction and description.
`LlmBackend.kt:103-114` prevents AUTO fallback on cancellation.
`ActionSuggester.kt:45-48,63-68,120-123` forwards the Job and rethrows cancellation from map and sweep.
`ProcessingQueueImpl.kt:360` forwards the actual coroutine Job to the suggester.
The remaining exception is the reproduced queue catch above.

### Five previously listed static blockers

1. BLE time belief: `DeviceRepositoryImpl.kt:606-618` sends `set_time` only when `ctxJson.opt("timeSynchronized") == true`.
Provider tests cover false/unreadable settings and future-clock conflict; actual GATT command delivery still requires hardware.
2. Cached acquisition age: `RecordingContextProvider.kt:158-168` rejects excessive future disagreement, not ordinary old acquisition age.
`RecordingContextProviderLifecycleTest.anOldFixDoesNotDisproveTheCurrentAutomaticPhoneClock` passes with a two-day-old fix.
3. Fair bounded cursor: `NoteBuddyCore.kt:182-195,418-442` carries the previous sweep cursor, sorts UIDs, wraps selection, and caps attempted notes.
`AddressBackfillSweepTest.definitiveEmptyNotesCannotStarveTheNextBoundedSweep` passes.
The native geocoder preserves Filled/Empty/Unavailable at `NativeReverseGeocoder.kt:121-166`; 15 native geocoder tests pass, including propagation through provider/backfill.
4. Pending trigger after failure: `NoteBuddyCore.kt:374-386` catches non-cancellation sweep failures inside the drain loop before inspecting `rerun`.
`BackfillCoordinatorTest.pendingTriggerSurvivesASweepFailure` and trigger-collapse tests pass.
5. Unreadable NVS schema: `context_persistence.h:70-80,182-189` classifies zero/short reads as Unreadable and refuses writes for Unreadable/ProtectedFuture.
The persistence test at lines 165-179 verifies failed reads preserve future-schema bytes and that a successful retry resolves ProtectedFuture.
The production caller uses this same `mayWrite` at `context_store.cpp:139-156`, and failed namespace opening remains retryable at lines 81-85.
All 52 persistence checks pass, including checked writes and fault injection.

These five repairs have no newly reproduced counterexample within this review scope.
BLE transport and ESP32 NVS behavior remain physical gates, not host-test claims.

## Artifact existence, not deployment acceptance

Verified nonempty firmware binary:
- `build/gauntlet-firmware/production-integration-reviewed/note_buddy.ino.bin`: 1,831,504 bytes; SHA-256 `7c5226b912b42abb51bf8d1ac1b99b5ef645af9d7ddf2ca125d75700847592ab`.

Verified APK existence and ZIP CRC integrity:
- `app/android/app/build/outputs/apk/live/debug/app-live-debug.apk`: 149,289,155 bytes; SHA-256 `5e902c9974dfef3c2e41cba08a70236f31ddefdbd9350688d0e3d649c803c14a`.
- `app/android/app/build/outputs/apk/demo/debug/app-demo-debug.apk`: 78,503,934 bytes; SHA-256 `c42d28e59f8040a14e4eabe1b901fa8100a9e3992e0c3935ab6ad8590f6e4780`.

These artifacts predate this review's compilation commands.
The demo APK is older than the combined repair; its existence is not proof of current-source packaging.
This review did not regenerate APKs or rebuild the ESP32 production binary, and does not independently attest their source provenance.

## Remaining physical gates

The acceptance plan was read as requirements, not as current execution evidence.
No silicon/device acceptance is granted by this report.
Remaining checks include:
- Pair/reconnect with automatic time on, off, unreadable, and conflicting GPS time; observe actual `set_time` and context commands.
- Real ESP32 persistence through reboot, namespace/open/read failure, full/torn NVS writes, future-schema refusal, clear acknowledgment, and downgrade attempts.
- Flat/depleted RTC cold boot: no manufactured precise note-start time; later trusted synchronization behaves correctly.
- Permission downgrade/revocation, services disabled, offline geocoding, reconnect, and notes beyond one bounded sweep on a real phone.
- In-place Android update preserves existing notes/audio and review state; restart preserves raw ASR/timing and correction decisions.
- Real capture, transfer, durable receipt, no-data-loss, continuous/standby endurance, and power guards.
- Real-recipient combined sharing and URI grants; real-recording correction quality and calibrated speaker identity remain outside this direct-repair review.

## Review limitations and self-check

Skill-router `match_skill` was unavailable in the exposed catalog.
Codebase-memory discovery was used first; several indexed source ranges were stale/truncated, so current files were inspected with `rtk` and context-mode.
Local failure-memory queries did not supply a task-specific cancellation lesson.
The first scratch Java compilation exposed the repository's suspend `find` signature; the reproduction was corrected and then executed successfully to its expected blocking exit.

Self-evaluation: accuracy 4/5 because binary provenance is unverified; completeness 4/5 because physical transport is deliberately untested; clarity 4/5 because the detailed evidence is lengthy; actionability 5/5 because the blocker has a bounded runnable reproduction; conciseness 4/5 because exact command and gate coverage require detail.
Overall: 4.2/5.
Highest-value next step: fix queue cancellation propagation, rerun the independent runner, then perform the listed physical gates with separately recorded evidence.

## Follow-up: queue blocker revalidated at 12c6be4

**PASS for the single reproduced queue cancellation blocker.**
Reviewed `12c6be4fe63d1eeae9a2dd5112dce31630c310c2` in the same integration lease.
The historical d5d9cac BLOCK above remains accurate for that earlier source; this follow-up closes that finding on the repaired source.
No whole-product or physical acceptance is granted.

First ran the tracked representative suite from `app/android`, foreground with a 180-second bound:

```sh
env JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk rtk proxy ./gradlew :core:testDebugUnitTest --tests '*QueueMergeRevisionTest' --console=plain --max-workers=1
```

Observed exit 0 in 2.46 seconds.
Fresh XML, newer than this command's start, contains 10 tests with zero failures/errors/skips.
Both added regressions passed: `resuggestPropagatesCancellationAfterPreservingTheNoteAndCleaningState` and `cancelledParentStillClearsEnrichmentRegistrationAndActiveProgress`.

Then ran the unchanged independent runner from the project root, foreground with a 90-second bound:

```sh
rtk proxy python3 build/gauntlet-direct-critic/run_http_critics.py
```

Observed exit 0:

```text
PASS real coroutine IO child cancellation: 3 ms
PASS guard disposal and later request isolation
DirectHttpCritic exit 0
PASS: queue propagates cancellation after cleanup
QueueCancellationCritic exit 0
```

Actual production inspection: `ProcessingQueueImpl.kt:413-427` identifies cancellation, restores READY under `NonCancellable`, persists fixed cancellation text, then rethrows the original exception.
Lines 428-431 run enrichment-registration cleanup under `NonCancellable`, with active-progress clearing in a nested `finally`.
The rethrow prevents entry into the post-run refresh block at lines 433-450.
The live-caller regression at `QueueMergeRevisionTest.kt:54-79` verifies propagated cancellation, unchanged transcript/audio bytes, READY state, cleared registration/progress, and one suggester invocation.
The cancelled-parent regression at lines 82-105 verifies propagation and cleanup despite the cancelled request Job, with unchanged transcript and READY state.
No surviving counterexample was reproduced within this single-blocker scope.

The lead's broader full-suite, APK, and firmware results were not rerun or independently re-attested in this follow-up.
Firmware source is outside this follow-up scope.
Every physical gate listed above remains **OPEN**.
No production edits, device actions, or git writes were performed.
