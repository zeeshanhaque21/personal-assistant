# Physical review refresh regression and repair

Date: October 3, 2026.
Candidate: uncommitted TranscriptEnricher review-preservation repair on top of dea94dd.

## Observed device failure

The Pixel initially produced a usable transcript for short real recording `0-53`, but correction and description failed.
Tailscale's selected-app VPN UID ranges excluded Note Buddy UID 10337.
The operator added Note Buddy, and subsequent inspection confirmed UID 10337 was included.
Reprocessing the same sample through the real app UI then produced Ready, a content-based title, tags and summary, with no enrichment warning.
The raw transcript and all 18 timed words remained present, and opening the note did not approve review.

A manual edit changed the sample's ASR wording `No buddy` to `Note Buddy`.
The saved review contained two MANUAL corrections and the raw wording was retained.
Naming the sample's voice with Remember this voice unchecked produced LABELED identity and no personId.
No speaker-library example referenced sample `0-53`.
The pre-deployment library comparison was not unchanged because the operator had separately added another person; this is not evidence of implicit sample enrollment.

Finish review's metadata refresh subsequently reset both MANUAL decisions to PENDING and left approval false.
This fails the explicit approval and manual-decision preservation contract.
The shared enrichment stage always re-corrected raw text and proposed a fresh unapproved review, including during a metadata-only refresh.

## Repair and fail-first proof

Three new tracked TranscriptEnricherTest tests failed before the repair: approved refresh, manual refresh before/after approval, and rejected/bulk-accepted refresh.
The repair switches enrichment to description-only whenever review is approved or any correction has a settled decision.
Description consumes current readable turns, not raw ASR.
The original transcript object, approval, decisions, raw wording, word timing and speaker identity are retained.
Unreviewed transcripts whose corrections are all pending continue to use the existing correction path.

Command: `./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug :app:compileDemoDebugKotlin --console=plain` from `app/android`.
Observed: BUILD SUCCESSFUL.
Result XML totals: 513 core tests, two skipped, zero failures/errors; 33 app tests, zero failures/errors.
These are result-file totals from this run, not a claimed forced rerun of every Gradle task.
APK SHA-256: `80ca4390bc9a2f2a6fa757751ebcb15147a039d7dbd52c6e467df0d87d3993c7`.

## Outstanding acceptance

Independent review of this repair and fresh backed-up deployment/retest remain required.
The ESP32 serial path `/dev/cu.usbmodem2101` was absent at inspection; the combined firmware has not been flashed.
Real-recipient sharing, voice calibration, firmware clock/revocation/reboot/transfer and battery-only endurance are not proven by these software tests.
PR #15 remains draft and unmerged.
