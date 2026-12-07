# VPN-compatible device transfer and protocol repair

Date: October 4, 2026.
Candidate commits: `ebb6bb3`, `24ed9bb`.
Reference: approved behavior contract and physical acceptance gates, not source-review scores.
Issue: #28.

## Reproduction and narrow repair

The real selected-app Tailscale VPN rejected private-hotspot socket binding with EPERM.
A controlled VPN-off comparison started a progressing download; the VPN and Note Buddy app inclusion were restored without deleting or acknowledging the unfinished WAV.
The phone now selects the already-supported shared-network transfer path when its active network is a VPN.
That path retains the default HTTP routing, bearer authentication, selected remote provider and existing durable receipt/ack ordering.
Without a VPN, hotspot-capable devices retain the previous private-hotspot path.
This is deliberately conservative for VPNs that could allow bypass; it does not promise every VPN routes LAN traffic.
An unreachable or unconfigured shared network is not treated as a completed transfer.

The first fresh critic rejected the repair because the documented wifi_down operation had no firmware handler.
The lead added the real operation, then a second critic identified a missing manual-transfer-server guard.
The follow-up guards provisioning, join and teardown against manual recording, manual transfer-server activity and OTA.
wifi_up transitions a live AP to STA inside one command, avoiding a radio-off discovery/sleep gap between separate commands.
Shared-network sessions now hold the same bounded transfer-session flag as AP sessions.
wifi_down schedules the existing completion path, which re-reads pending notes instead of treating stale discovery state as success/failure evidence.
Android cleanup checks the device's acknowledgment rather than swallowing an ok=false response as confirmed shutdown.
The final critic returned PASS for the finite software scope after re-reading `24ed9bb`.
No critic performed deployment, device commands or physical acceptance.

## Runnable proof

DeviceTransferPolicyTest failed against the original hotspot-selection predicate, then passed after the repair.
`python3 firmware/note-buddy/tools/phone_link_wifi_session_test.py --baseline-ref ebb6bb3` fails because the real wifi_down command is absent.
The current host test extracts and compiles the actual command bodies and radio-teardown body against explicitly mocked radio services.
It exercises AP teardown, live AP-to-STA transition, async join, session lifetime, no-configuration refusal and recording/transfer-server/OTA guards.
The current host executable passes with compiler warnings treated as errors.
This is command-body proof, not a claim that mocked radios prove real networking or capture.

Full Android validation command: `./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug :app:compileDemoDebugKotlin :app:lintLiveDebug --console=plain`.
Observed: BUILD SUCCESSFUL.
Current XML totals: 516 core tests, two skipped, zero failures/errors; 37 app tests, zero failures/errors.
These are result-file totals, not a claim that every Gradle task was forcibly rerun.
The production ESP32-S3 custom-partition/OPI PSRAM/native CDC/8 MB configuration also compiles successfully.

APK SHA-256: `54b40242a843e1c865db6263516f06dd15ba2d29a387e46952e9537df93ab1d2`.
Firmware app image: 1831744 bytes.
Firmware SHA-256: `92998d8995aedcea8d2ddfc0f2fd6210f2222d26c9ce92656420463096ef5a08`.

## Deployment and physical boundary

A fresh Pixel archive matched all 174 retained files, including the unfinished resumable download.
Archive: `build/deployment-validation/pixel-pre-vpn-transport-ebb6bb3.tar`.
SHA-256: `4e04b7087e26dce0fcf5eb872122df493de051ef22c6fc453f077464b94e0459`.
The archive was re-compared with the live device immediately before the reviewed, validated APK was installed in place successfully.
Post-install verification confirmed all 174 retained files still match byte-for-byte, including the resumable WAV.
The protocol-repaired firmware has not been deployed.
The USB port briefly reappeared, then a passive serial read failed with Device not configured and the port disappeared again.
No flash or reset was attempted against that unstable connection.
The Pixel reports inputRestricted=true, preventing further user-interface acceptance until unlocked.
On resumption, inputRestricted=false and the updated app opened successfully.
The existing six-second validation note retained its Reviewed badge and note-only Validation speaker label.
Its actual Share audio and transcript action opened the Android chooser showing two files and the expected WAV filename.
The chooser was canceled without selecting a recipient or sending another message.
This confirms the updated build's chooser handoff, not external-player playback or mixed-file delivery.
The ESP32 USB port remains absent, so firmware deployment is still blocked.
After the operator reconnected USB, the port remained stable through a fresh full-flash backup and app-only deployment.
Fresh backup: `build/deployment-validation/esp32-pre-vpn-session-24ed9bb.bin`, 8388608 bytes, SHA-256 `9a41e82c08459928ac6e56e229e7d65ebb97bb666b5936620f7a5ae5e06fc332`.
The backed-up partition table matched the candidate, with app0 at 0x10000 and size 0x300000; the OTA entry selected app0 with sequence 1 and valid state 2.
Esptool independently verified the candidate application digest and watchdog-rebooted successfully.
Postboot serial reports all 52 SD notes, original MAC and retained pairing.
Deployment logs: `build/deployment-validation/esp32-vpn-session-backup.log`, `esp32-vpn-session-app-write.log`, `esp32-vpn-session-verify-reset.log`.
The operator requested overnight connection/awake maintenance before going to bed.
`tools/device_keepalive.py` snapshots original settings, enables firmware STAYAWAKE, keeps the plugged-in Pixel screen awake and checks that it remains unlocked.
It never removes a lock credential, changes VPN settings, resets hardware or holds serial while the lead tests.
Its two-cycle physical smoke passed, then detached watcher PID 46504 was confirmed healthy; Mac idle sleep is inhibited while that watcher lives.
The independent critic rejected the initial watcher's transient-error handling and incomplete restore behavior.
The revised watcher retries transient failures with visible DEGRADED events and a bounded ten-consecutive-failure escalation.
It reads back and repairs the phone's awake settings, validates saved values before remote-shell use and attempts both device restores independently.
It archives the original snapshot only after successful restore verification.
Four safety unit tests passed, covering shell-value rejection, independent restore, setting repair and refusal to bypass a lock.
Restarting initialization during the long HTTP stream did not receive a serial acknowledgment within four seconds; the lead did not count that as confirmed configuration.
The revised watcher resumes with --monitor-only, leaving serial untouched and relying on the earlier acknowledged STAYAWAKE setting.
Its two-cycle physical smoke passed and detached PID 5203 reports HEALTHY; its own Mac idle-sleep inhibitor follows the Python process.
The independent critic re-read the revised script and safety tests and returned finite-scope PASS.
The watcher checks USB presence, not ESP32 liveness, while serial is released for the active HTTP transfer.
Keepalive work is tracked as issue #29.
Restore original settings after stopping the watcher with `python3 tools/device_keepalive.py --restore`.
These awake USB-powered runs are explicitly not battery-only or standby-power evidence.
An actual updated-app Sync command retained VPN transport, received wifi_up acknowledgment with LAN IP <device-lan-address> and entered Receiving notes.
The 0-54 resumable WAV grew from 116654080 to 117986304 bytes with the VPN still present.
That is progressing shared-network transfer, not a completed WAV, durable receipt or accepted ACK.
Later readback showed 134918144 resumable bytes with the revised watcher still reporting both devices healthy.
The lead added a read-only transfer observer that exits on repeated inspection errors, VPN loss, three minutes without byte progress or eight hours elapsed.
It does not retry sync, delete, ACK or reset either device.
It checks published WAV size/header, note persistence and durable receipt before reporting phone-receipt success; remote ACK and whole-product acceptance remain separate.
Its real representative WAV-header check passed against the retained six-second 0-53 audio, and an intentionally wrong size was rejected.

## October 4 morning readback

The live phone has a published 0-54 WAV of exactly 667430956 bytes; the resumable partial is no longer present.
The published RIFF and data-chunk lengths match that file size.
SHA-256: `7831c9cfd024aa617e41b1461a46e5a98bc95c0b820bd1284cb1e68b9a3808e8`.
The actual note JSON persists recordingContext, and the durable received ledger includes uid 0-54.
At the morning readback the note is TRANSCRIBING, not yet verified as enriched/Ready.
The repaired observer returned PHONE_RECEIPT_VALIDATED while explicitly leaving device ACK, ASR and context acceptance unverified.
The final observer critic returned finite-scope PASS; its remaining slow-failure edge when a published file vanishes is now bounded by the same post-publication deadline.
Keepalive logs report the Pixel unlocked and ESP32 USB present throughout the overnight run and into the morning.
Live serial readback confirms stayawake=1, charging=1, plug=1 and 95 percent battery.
This remains USB-powered awake evidence, not battery-only endurance or standby-power proof.
Authenticated device readback attempts did not obtain the remote note list, so device-side ACK/source-digest equality is not claimed.
The final independent merge-gate critic rejected merge pending the approved physical speaker, capture/transfer, sharing/playback, context/clock and battery gates.
The user asked to finish immediately; the lead has not interpreted urgency as authorization to waive those requirements.
The operator has been asked to reconnect the ESP32 and unlock the phone while unblocked software work continues.
GitHub reports both current PR build checks passed at `24ed9bb`; this does not clear the hardware gates.

## Required before merge

- Complete safe firmware backup/preflight, deployment and real acknowledgment of the newly implemented commands.
- Validate a representative short real WAV and frozen context through shared-network transfer with the selected-app VPN left on.
- Verify real capture during successful transfer, receipt integrity, retry/disconnect preservation and radio shutdown.
- Complete the remaining enrolled-voice consent/lifecycle and known-person calibration gates.
- Complete recording-context permission/revocation, clock/reboot/power-loss and battery-only sleep/endurance gates.
- Finish independent physical acceptance review, verify final CI and then merge PR #15.

PR #15 remains draft and unmerged; software PASS is not substituted for these physical gates.
