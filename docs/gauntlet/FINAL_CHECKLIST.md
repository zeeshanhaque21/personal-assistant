# PR #15 final checklist verification

Latest physical validation and repairs are recorded in [PIXEL_NATIVE_RUNTIME_REPAIR.md](PIXEL_NATIVE_RUNTIME_REPAIR.md).
That report supersedes the earlier no-flash statement: the authorized firmware upload succeeded, and the Pixel now has the native-complete streaming-capable APK.
It also records the limits of real enrichment acceptance and remaining release gates.

## Gap repairs and validation update

The user subsequently authorized filling the gaps, including validation deployment.
Shared learning now accepts unnamed and label-only turns after explicit Finish review.
Confirmed-person patterns remain person-scoped.
Shared examples require surrounding subject-token overlap when evidence exists, and are offered as contextual hints rather than automatic substitutions.
This overlap filter is a conservative lexical heuristic, not a measured correction-accuracy result.
Real repository-flow tests reproduce the old failure and now pass individual approval, cold reload, next-note contextual hints, unrelated-context exclusion, source deletion, manual label-only edits and bulk-accept exclusion.
Voice enrollment now keeps the sheet open and explains name-only outcomes with model/sample/retry advice.
The shipped feedback helper has tests for all non-confirmed states, plain naming and successful enrollment.
Final validation reports 316 core and 29 app tests, zero failures/errors and two optional core skips.
Both APK builds, live lint and a lead production firmware compile pass.

The Pixel had 44 saved notes: 38 READY, one TRANSCRIBING and five QUEUED.
The app process was absent before installation, so these saved states were not evidence of active work.
Before the in-place update, a readable 310874112-byte backup was verified with all 44 note metadata files.
The backup is local, gitignored and mode 600 at `build/deployment-validation/pixel-preupdate-data.tar`.
Its SHA256 is `8b6818d5f6fe5f890c5300b3d7149ee20e496bd3b81a233351927dba788f0be2`.
The validation APK was installed successfully with `adb install -r`.
Post-install readback verified all 128 note/received files against the backup: zero missing and zero changed hashes.
The app launcher was invoked successfully; this is not proof of complete UI acceptance.
The ESP32 is connected at `/dev/cu.usbmodem1101`, but no flash occurred because active recording safety has not been established.
PR #15 remains unmerged pending real receiver sharing, speaker/context and recording/standby acceptance.

The sections below record the earlier verification before these repairs and the newly authorized validation install.

## Decision

NOT ALL TASKS ACCOMPLISHED.
Do not merge or deploy under the user's conditional instruction until the remaining software gap and physical gates have evidence.
Verification applies to source commit `a24d090`.
No new app install, firmware flash or device permission change occurred during this verification.

## Current proof

The final combined command `:core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug :app:assembleDemoDebug :app:lintLiveDebug --console=plain --max-workers=1` passed.
JUnit XML reports 314 core tests and 27 app tests, zero failures/errors, and two optional core skips.
Both live/demo debug APKs were built and live lint completed successfully.
The persisted-context share regression was reproduced failing before repair, then passed after the adapter was wired into the real share sheet and renderer.
Recording-date/timezone grounding, past/uncertain date flags and actual correction-store backup exclusions have passing focused regression tests.
Firmware context host validation and roundtrip tests passed on the integrated branch before the app-only final fixes.
A final production firmware build was not rerun by the lead; the context worker's production build evidence remains distinct from a lead rerun.
GitHub CI was still pending when queried for the latest push.

## Approved release gates

| Gate | Result | Evidence or remaining requirement |
| --- | --- | --- |
| Live/demo builds, unit tests and lint | PASS locally; CI pending | Final combined command and JUnit XML above |
| Firmware production build and host tests | PARTIAL | Integrated host tests pass; worker production build recorded, no final lead production-build rerun |
| Existing audio/notes survive in-place update | PENDING | No update with preservation/readback performed for this build |
| Raw ASR/timing survive correction and restart | SOFTWARE PASS; DEVICE PENDING | Repository/codec tests and independent reviews; physical player/timing check not performed |
| Generated metadata preserves user edits and reflects whole note | SOFTWARE PASS; REAL NOTE PENDING | Enrichment and concurrency tests; no reviewed real-note output for this build |
| Same person reused across a real second recording | PENDING | Native extractor and threshold calibration not validated on known-person physical recordings |
| Ambiguous/unusable voices remain unknown | SOFTWARE PASS; DEVICE PENDING | Model isolation, ambiguity, sample rejection and consent tests; real audio gate still open |
| Recording-start context roundtrips through firmware/Android | HOST PASS; HARDWARE PENDING | Frozen snapshot/codec/roundtrip tests; real BLE, Wi-Fi, reboot and sleep not proven |
| Unknown/stale context visibly honest | SOFTWARE PASS; UI PENDING | Absence/stale/zero tests; actual Pixel rendering not inspected |
| Geocoding failure doesn't block capture or lose notes | SOFTWARE PASS; PLATFORM PENDING | Cached-only start and context-only merge tests; real Pixel provider/permission/offline gates open |
| WhatsApp receives playable audio and complete transcript | PENDING | Export bytes/Unicode/ZIP tests pass; no actual receiver/playback/readback proof |
| Shares include requested metadata, exclude biometrics/secrets | SOFTWARE PASS; RECEIVER PENDING | Final real persisted-context adapter regression and independent export privacy checks |
| Approved individual/manual learning informs later notes | PARTIAL / SOFTWARE GAP | Confirmed-person flows pass; shared learning currently skips unnamed or label-only speakers |
| Continuous capture and low-power standby intact | PENDING | No physical capture-under-transfer or battery-powered sleep/retry run for final build |

## Concrete software gap

`CorrectionMemory.kt:74-76` requires the turn's speaker identity to be CONFIRMED and continues otherwise.
Consequently the current implementation does not provide the approved shared-vocabulary learning path for an individually accepted/manual correction on an unnamed or label-only speaker.
This is established by source inspection of the production learning guard, not a claimed new on-device measurement.
The approved design requires shared contextual vocabulary as well as confirmed-person-specific hints.
Its fix must preserve explicit Finish-review eligibility, bulk-accept exclusion, contextual hints and privacy.

## Additional open item

Issue #21 remains open: Remember can degrade to label-only without an actionable explanation when no usable voice example is stored.
Previous independent review classified it non-blocking for software integration, but it is not an accomplished UX task.

## Deployment boundary

The user's latest instruction permits merge and updates only if the checklist is accomplished.
That condition is false, so PR #15 remains draft and neither installed app nor attached-device firmware is changed.
Completing physical gates requires a separately authorized validation deployment, preservation of existing recordings and checking active capture/transcription before any restart.
