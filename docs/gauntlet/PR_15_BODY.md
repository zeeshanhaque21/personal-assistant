## Status: operator-authorized merge with physical acceptance deferred

On October 4 the operator explicitly approved merging after being asked whether to defer the remaining physical acceptance gates.
Device-side ACK/source integrity, speaker accuracy, sharing/external playback and battery/cold-power checks remain unverified, not passed.
The historical evidence and rejection notes below remain intact; this approval supersedes the earlier draft-until-all-physical-gates requirement.

October 4 update: combined ESP32 firmware is deployed with a complete verified 8 MB backup, app-only write, independent application digest verification and watchdog reboot.
Real boot retains 52 SD notes, device identity and pairing; phone reconnection and confirmed always_on mode passed independent evidence review.
The first-share free-space repair also passed on the Pixel with no precreated export root; previous staged exports were preserved, and no message was resent.
Post-approval editing exposed a hidden edit control; repair `59a124f` passed software validation, independent source review and the real edit/Finish review/metadata-refresh/restart sequence.
After headphone disconnection, the acoustic retry reached READY with the spoken validation phrase and 14 timed words, without an enrichment warning.
Physical rejection and bulk-learning exclusion passed, then deletion/restart removed the generated sample's source evidence while retaining four approved vocabulary entries.
Capture/transfer acceptance is now blocked by reproduced Android `EPERM` when binding device-hotspot sockets while Note Buddy is included in the non-bypassable Tailscale VPN.
Follow-up commits `ebb6bb3` and `24ed9bb` select the existing shared-network path under VPN and implement guarded firmware Wi-Fi teardown/session commands.
The gauntlet critic rejected two intermediate protocol gaps; the repaired source now has finite-scope independent PASS, command-body host proof and production compilation.
Android validation reports 516 core tests with two skips and 37 app tests, zero failures/errors; the reviewed APK update preserved all 174 retained files.
Physical VPN transfer remains unproven because the repaired firmware has not yet been deployed; the ESP32 USB connection drops and the Pixel is locked.
Later October 4 update: USB was reconnected, a fresh verified 8 MB backup was taken, and the reviewed protocol firmware was deployed app-only and independently digest-verified.
All 52 SD notes, original device identity and pairing remained after boot.
Commit `36c3efe` adds the operator-requested overnight keepalive, independently reviewed after repair, with four safety tests and real bounded smoke proof; lock credentials and VPN configuration are unchanged.
Both devices are currently awake/connected, and actual VPN-on shared-network transfer is progressing to the preserved 0-54 WAV partial.
Completion, durable receipt and ACK remain unproven; this update does not clear the physical merge gates.
Morning readback supersedes that partial status: 0-54 is published at 667430956 bytes, its WAV lengths validate, the durable received ledger includes it and recording context is persisted.
Audio SHA-256 is `7831c9cfd024aa617e41b1461a46e5a98bc95c0b820bd1284cb1e68b9a3808e8`; ASR remains TRANSCRIBING and device-side ACK/source-digest comparison is unverified.
The independent final merge-gate review still rejects merge pending the approved physical acceptance tests.
[Completed phone receipt and remaining physical boundary](https://github.com/zeeshanhaque21/personal-assistant/blob/f74c0f2/docs/gauntlet/VPN_TRANSPORT_REPAIR.md)
[Deployment, keepalive and partial-transfer evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/36c3efe/docs/gauntlet/VPN_TRANSPORT_REPAIR.md)
[VPN repair and deployment boundary](https://github.com/zeeshanhaque21/personal-assistant/blob/3361e8c/docs/gauntlet/VPN_TRANSPORT_REPAIR.md)
No simultaneous transfer/capture, battery-only endurance, cold-power context or speaker calibration PASS is claimed.
[Combined firmware deployment evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/51a7540/docs/gauntlet/COMBINED_ESP32_DEPLOYMENT.md)
[Latest Pixel review/share evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/59a124f/docs/gauntlet/PHYSICAL_REVIEW_REPAIR.md)
[Acoustic retry and physical privacy gates](https://github.com/zeeshanhaque21/personal-assistant/blob/4aef650/docs/gauntlet/PHYSICAL_REVIEW_REPAIR.md)
[Issue #28 VPN/hotspot controlled comparison](https://github.com/zeeshanhaque21/personal-assistant/blob/4aef650/docs/gauntlet/HOTSPOT_VPN_REPRO.md)

### Earlier software and sharing checkpoint

Latest follow-up `7dae788`: reviewed fixes preserve Finish review through refresh/restart, keep staging alive until the chooser opens, prevent duplicate taps, and measure first-share free space on the existing cache filesystem.
Physical Pixel review/refresh/restart passed after backed-up deployment; all 170 retained files survived the updates exactly.
WhatsApp self-chat received the explicit ZIP compatibility export and its bubble displayed Seen; the persisted Sent ZIP retains the original sample audio and full speaker-labeled transcript.
Mixed audio/transcript sharing produced only the summary in WhatsApp, so mixed-attachment acceptance remains open.
Software validation: 513 core tests (two skipped), 37 app tests, zero failures/errors, live APK assembly, demo compilation and live lint (zero errors, 13 warnings).
The last free-space repair still needs first-share device retest; ESP32 deployment and endurance remain blocked/unverified.
[Latest physical evidence and limitations](https://github.com/zeeshanhaque21/personal-assistant/blob/7dae788/docs/gauntlet/PHYSICAL_REVIEW_REPAIR.md)

### Earlier October 3 checkpoint

October 3 update: Pixel is connected; the combined APK was installed in place after a verified backup, preserving all 162 note/receipt files byte-for-byte.
The operator added Note Buddy to Tailscale's selected-app VPN, restoring access to the configured remote backend.
Real sample `0-53` then reached Ready with title, tags and summary and no enrichment warning; raw transcript and 18 timed words remained intact.
Physical manual-edit/Finish review testing exposed a refresh bug that reset settled correction decisions and revoked approval.
Repair `15882b5` preserves approved/settled review text and decisions and describes current text without re-correction.
Three fail-first regressions reproduce the defect; repaired validation succeeds with result XML totals of 513 core tests (two skipped), 33 app tests, and no failures/errors, plus live APK assembly and demo compilation.
Independent review and backed-up redeployment/retest of that follow-up remain pending.
The ESP32 serial device is currently absent; the combined firmware is not flashed.
Sharing receipt, speaker calibration, firmware physical gates and battery-only endurance remain pending; no merge is claimed.
[Physical failure, repair and validation](https://github.com/zeeshanhaque21/personal-assistant/blob/15882b5/docs/gauntlet/PHYSICAL_REVIEW_REPAIR.md)

### Previous combined checkpoint

Direct combined repairs are pushed through `12c6be4`, integrating provider and durable firmware context with memory/date/persistence fixes.
Fresh forced validation passes 510 core tests (two skipped), 33 app tests, demo compilation and live-debug APK packaging.
All five integrated firmware host binaries pass, including 52 persistence checks; latest production Arduino compilation succeeds.
Real HTTP-stream cancellation closes the socket and propagates cancellation; private provider error bodies are no longer persisted.
The independent reviewer reproduced swallowed queue cancellation; the lead repaired it and the unchanged critic runner now passes.
Independent confirmation passes against `12c6be4`: 10 tracked tests and the unchanged HTTP/queue critics pass.
That closes the reproduced software blocker, not the remaining physical acceptance gates.
At this earlier checkpoint no phone was visible to ADB or mDNS, so combined Pixel/ESP32 physical acceptance had not run.
The October 3 update above supersedes that connectivity/deployment status; remaining physical gates still block merge.
[Direct combined proof and limitations](https://github.com/zeeshanhaque21/personal-assistant/blob/12c6be4/docs/gauntlet/DIRECT_INTEGRATION_REPAIR.md)
[Independent review and confirmed repair](https://github.com/zeeshanhaque21/personal-assistant/blob/dea94dd/docs/gauntlet/DIRECT_COMBINED_CRITIC.md)

## Historical software checkpoints

[Persistence integration proof](https://github.com/zeeshanhaque21/personal-assistant/blob/c6bf618/docs/gauntlet/PERSISTENCE_INTEGRATION_VALIDATION.md)

Memory candidate `2ba5f1d` now has independent software-scope PASS for every named privacy/recovery falsifier.
All six unchanged harnesses pass, and lead source hashes match the reviewed candidate.
Lead forced Gradle results are 386 core tests with two skips and 33 app tests, zero failures/errors and fresh XML.
Memory, date and persistence software approvals do not close combined integration or physical gates.
[Independent memory approval and limits](https://github.com/zeeshanhaque21/personal-assistant/blob/7110250/docs/gauntlet/MEMORY_PRIVACY_CRITIC_ROUND_9.md)

Latest memory candidate `2ba5f1d` requires a verified recovery copy before replacing the live snapshot and preserves tombstones across failed canonical writes.
Lead fail-first execution reproduced four selective-copy failures; all six memory harnesses now pass, including 59/59 round-eight assertions.
Forced full Gradle execution passes 386 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips, with fresh XML.
Independent memory confirmation and physical acceptance remain open.
[Recovery-copy evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/2ba5f1d/docs/gauntlet/MEMORY_PRIVACY_CRITIC_ROUND_8.md)

Atomic memory recovery follow-up `34e1104` retains the original snapshot until the blocked replacement is verified durable.
Forced full Gradle rerun passes 383 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips, with fresh XML.
Independent memory review and physical review/delete/restart remain open.

Latest date follow-up `ecd8c07` preserves shifted-DST uncertainty through the production grounding/merge/warning chain without mixed endpoint dates.
Actual full integration-tree Gradle validation passes 383 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
Independent date review and physical acceptance remain open.
Persistence candidate `4356b2c` independently passes its software slice but is not yet integrated; provider/firmware transport seams remain open.

Latest integrated candidate `eae339a` adds strict shared date parsing, calendar-range refusal, recording-day anchoring and blocked-store privacy cleanup.
Fresh full Gradle validation passes 379 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
Independent date and memory rechecks and physical acceptance remain open.
Firmware host tests pass, but independent inspection rejects durable persistence and metadata/version handling; that candidate is not deployed.
[Latest integrated progress](https://github.com/zeeshanhaque21/personal-assistant/blob/eae339a/docs/gauntlet/LIVE_PROGRESS.md)

Refs #14, #21, #22, #24, #25, #26 and #27.
Worker slices are integrated, but independent critics found unresolved privacy, reminder timezone and recording-context contract defects.
Do not merge until required software and physical gates pass independent verification.

## Executed repairs and evidence

Pixel deployment exposed missing gitignored JNI assets.
Pinned provisioning and a fail-closed live packaging gate restored native runtime availability.
A real 14-second recording reached Ready with 35 timed words and one GPU diarization segment.
Five of six original failed notes recovered; the final 61-minute retry still has persisted Transcribing metadata.
The user explicitly allowed interrupting it for testing, and its worker was stopped after verifying original audio and metadata and no active partial transfers.
The selected WorkBuddy backend rejected non-stream requests; streaming support and four parser regressions were added.
A streaming-capable native-complete APK is installed, but real Pixel correction and description still warn and have no established successful recovery.
Prior full candidate validation: 320 core and 29 app tests, zero failures/errors, two optional skips; live APK and lint passed.

Commit `837be88` repairs export honesty and automatic backup quarantine coverage.
Legacy note creation is no longer presented as a known recording start, and unknown location freshness is explicit.
All file-domain data is excluded from automatic cloud backup and device transfer, including existing and future variable voiceprint quarantine filenames.
Focused production renderer/policy validation: 27 export and two backup tests pass after observed prepatch failures.
These tests do not establish actual receiver playback or actual Android backup execution.

[Native runtime and deployment evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/a22ccef/docs/gauntlet/PIXEL_NATIVE_RUNTIME_REPAIR.md)

[Independent software critique](https://github.com/zeeshanhaque21/personal-assistant/blob/837be88/docs/gauntlet/GAP_REPAIRS_CRITIC.md)

[Independent context critique](https://github.com/zeeshanhaque21/personal-assistant/blob/837be88/docs/gauntlet/CONTEXT_FINAL_CRITIC.md)

[Export and backup regression evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/837be88/docs/gauntlet/EXPORT_BACKUP_REPAIR.md)

[Live progress](https://github.com/zeeshanhaque21/personal-assistant/blob/feat/note-context-speaker-library/docs/gauntlet/LIVE_PROGRESS.md)

## Deployment safety and outstanding gates

User-authorized physical test exercised real Standby to Always on to Standby acknowledgements.
The firmware finalized synthetic-phrase test note `0-53` and reported one note, zero dropped frames and no recording errors in a 75-second always-on session.
All three pending files subsequently arrived, including the short sample, with durable phone receipts.
Full-file decoding verifies the sample as valid non-silent 6.504-second mono 16 kHz/16-bit PCM.
The already-deployed production-class STT/diarization probe produced 18 timed words and one GPU speaker run without fallback.
The transcript differed from the script at "Note" versus "No" and one omitted "the"; perfect accuracy is not claimed.
The probe does not run enrichment or mutate the sample's persisted Queued status.
Transfer progress was observed while the phone continued to show the existing long transcription.
USB power suppressed sleep, so battery/deep-sleep acceptance is not established.
[Physical test observations](https://github.com/zeeshanhaque21/personal-assistant/blob/d9b9ca7/docs/gauntlet/PHYSICAL_TEST_SESSION.md)

Date-safety candidate `d9b9ca7` carries recording-zone offsets for changed, already-correct and explicit action timestamps, shows review warnings and refuses past reminders at the scheduling decision seam.
Focused actual Gradle validation passed 35 core date/suggester and 33 app tests before a small icon migration; a follow-up compile was blocked by concurrent unfinished memory source.
Stable-tree final validation and independent criticism are still required.
Independent date criticism subsequently confirms the original travel fix but rejects alternate-shape grounding, lenient/partial date parsing and shifted overnight event spans.
Those reproduced cases remain repair blockers.
The strict-parser follow-up closes the original malformed-date cases but remains independently rejected for shifted explicit-offset spans, calendar-range validation, target-day DST uncertainty and time-only recording anchors.
[Date repair proof and limits](https://github.com/zeeshanhaque21/personal-assistant/blob/d9b9ca7/docs/gauntlet/DATE_SAFETY_REPAIR.md)

Memory normal-path repair `01a9fff` passes six new privacy and ten repository-flow Gradle tests.
Independent criticism still rejects crash-replay/delete-race boundaries; those tests are not proof of full memory acceptance.

Round-three candidate `6911b67` repairs deletion replay, durable tombstones and recursive quarantine sanitization while retaining context-based edited vocabulary.
Fresh full Gradle validation passes 352 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
Independent round-three recheck reports 149/156 assertions passing, with remaining journal-residue and malformed-quarantine failures.
Further repair and physical learn/delete/restart remain required; this is not full privacy acceptance.
[Round-three repair and integrated proof](https://github.com/zeeshanhaque21/personal-assistant/blob/6911b67/docs/gauntlet/MEMORY_PRIVACY_REPAIR.md)

Round-four memory candidate `08503d8` addresses those residual failures with load-time journal cleanup and a linear malformed-quarantine scanner.
Fresh actual Gradle validation passes 357 core tests with zero failures/errors and two skips, and 33 app tests with zero failures/errors/skips.
Independent round-four review confirms 156/156 previous assertions pass but finds seven additional damaged-store recovery failures.
Those repairs and physical review/delete/restart remain required.
[Latest memory repair evidence](https://github.com/zeeshanhaque21/personal-assistant/blob/08503d8/docs/gauntlet/MEMORY_PRIVACY_REPAIR.md)

Simplified recovery candidate `21e37db` removes the malformed-content scanner, uses a content-free diagnostic for unparseable snapshots and durably refuses learning when deletion metadata is unreadable.
The actual full integration-tree Gradle run passes 368 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
Independent round-five recheck confirms the prior 156/156 and 52/52 harnesses pass, but finds blocked-store journal cleanup, marker validation and recovery-transition failures.
Further repair and physical review/delete/restart remain required; this is not release acceptance.
[Simplified recovery proof](https://github.com/zeeshanhaque21/personal-assistant/blob/21e37db/docs/gauntlet/MEMORY_PRIVACY_REPAIR.md)

Verified Pixel backups are preserved locally; private screenshots, recordings and backups are gitignored and unpublished.
Latest read-only Pixel state: 53 notes, 52 Ready, one Transcribing, no Failed.
No new APK or firmware candidate was deployed; the authorized interruption preserved original recordings and metadata.
ESP32 was updated after explicit restart approval and a verified full-flash backup.
Upload hashes passed, partition layout stayed unchanged, NVS was untouched and BLE boot reported bonded=1.
This does not prove continuous capture, deep sleep, transfer/ACK correctness or battery behavior.
Real receiver sharing/playback, speaker identity calibration, review UI, permission/geocoder uncertainty, device-clock and recording-under-transfer acceptance remain unverified.
Native packaging output integrity and CI coverage also remain open critic findings.
`no-mistakes` is not initialized; no automated gate completion or logged-in browser evidence rendering is claimed.
