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

## Independent approval and physical retest

Independent Sonnet reviewer returned source-scope PASS for `15882b5`, tracing Finish review through the actual repository, queue and enrichment callers.
The reviewer did not run Gradle or device commands and did not claim whole-product acceptance.
Before deploying that reviewed APK, a fresh archive matched all 170 retained device files, including review, correction memory, speaker library and encrypted settings.
Backup SHA-256: `708d4b0b86a43152d5472ead4024103850a0d0555d2102e120e8f3c58a9ff72e`.
The in-place APK update preserved all 170 files byte-for-byte.

On real sample `0-53`, individual Accept Note and Accept Buddy controls were exercised, then Finish review.
The note returned to Ready with title `Note Buddy Validation Recording Test`, no enrichment warning, approved review and two ACCEPTED decisions.
After a verified-idle force-stop and real app restart, approval and both decisions remained intact.
The entire original word/timestamp list and raw transcript matched the pre-update sample exactly.
Sample audio and the complete speaker-library file retained their pre-update SHA-256 hashes.
The correction-memory journal contained the two approved vocabulary records after restart; both had empty person scope, rather than falsely assigning the per-note label to a remembered person.
Naming the sample without Remember this voice did not enroll it.

## Additional physical sharing blocker

Selecting Share audio and transcript on the reviewed real sample dismissed the custom sheet, but no system chooser appeared and no staged share files existed.
The sheet dismissed itself before launching work in its own remembered coroutine scope, cancelling file staging.
The follow-up keeps the sheet until preparation and chooser launch succeed, and preserves cancellation when the operator manually dismisses it during staging.
Two new lifecycle regressions failed against dismissal-first ordering; the cancellation regression also exercises the retained manual-dismissal behavior.
The corrected lifecycle and full requested Gradle validation pass; independent review and physical sharing retest are still pending.

The independent lifecycle reviewer confirmed the cancellation root cause and caller wiring, then identified a newly exposed duplicate-tap risk while the sheet remains visible during staging.
The follow-up guards both request and launch with a synchronous per-note sharing flag, resets it for failed/cancelled launches, and keeps it set through successful dismissal.
It also moves file validation/planning inside the existing private-error catch boundary.
The same Gradle validation command succeeds after this guard.

## First-share free-space repair and WhatsApp receipt

After deploying the reviewed lifecycle and rapid-tap repairs, the first share still stayed on the sheet without staging files.
The appendix toggle worked, confirming the sheet received taps.
A controlled comparison created only the missing `cache/share-exports` directory on the Pixel, then repeated the same share action.
The Android chooser opened with Sharing 2 files.
The planner had measured usable space on the nonexistent export directory, which Java reports as zero.
The repair measures the existing app cache filesystem instead; the planner margin and subsequent staging space checks remain unchanged.
The missing-directory regression failed before the repair and passes afterward.
Independent source review returned finite-scope PASS without running builds or device commands.
Core/app tests, live APK assembly, demo compilation and live lint succeeded.
Result totals: 513 core tests with two skips and no failures/errors; 37 app tests with no failures/errors; lint zero errors and 13 warnings.
The first-share free-space repair still needs deployment and first-share physical retest without a precreated export directory.

The operator explicitly requested sharing to Zeeshan, himself.
The mixed audio/transcript WhatsApp share produced only the summary message, not visible attachments.
The explicit ZIP compatibility option then sent `Note Buddy Validation Recording Test.zip` to `Zeeshan Haque (You)`.
The final document bubble displayed Seen.
WhatsApp's actual Sent copy `DOC-20261003-WA0025.zip` is 183411 bytes with SHA-256 `687e4ef4e14899da3420969810a83dad060eb57f88eb480dc97574bdcfa0dded`.
The persisted ZIP passes its integrity check and contains the WAV and full text export.
The WAV SHA-256 matches the original sample audio: `ec1a85e5ef5fc47f04f0cf66fbc4a63f7e6ad7dfae6d9dda1185889e49c8b78a`.
The text contains the entire corrected sample transcript and Validation speaker label.
This proves the Seen document and WhatsApp's persisted Sent copy, not external-player playback or reliable mixed-attachment delivery.
The note was not resent after the server restart.

## First-share physical acceptance and post-approval editing

The reviewed free-space repair was installed after a fresh archive matched all 170 retained device files.
The prior share cache was temporarily moved aside without deletion, establishing that `cache/share-exports` did not exist.
The actual Share audio and transcript button created the exports and opened the Android chooser with Sharing 2 files.
No message was sent during that retest, and prior staged share directories were restored without overwriting the new export.
This closes the first-share free-space physical gate, not WhatsApp mixed-attachment delivery.

The next post-approval editing gate failed on the real approved sample: Edit this turn was absent.
`TurnReviewBlock` hid the icon whenever review was approved, contradicting the contract permitting later edits and metadata invalidation.
The narrow repair removes only that UI approval guard; saved edits still use the existing repository/editor paths that revoke approval and mark metadata stale.
The existing `approveRecordsApprovedTextAndIsRevokedByALaterEdit` regression pins the underlying transition.
Core/app tests, live APK build, demo compilation and live lint all succeed after the UI repair.
Independent review and post-approval physical edit/refresh/restart retest remain pending for this follow-up.
