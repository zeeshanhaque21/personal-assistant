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
