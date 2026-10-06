# Device-hotspot transfer rejected by non-bypassable selected-app VPN

## Real-user reproduction

1. Connect the paired ESP32 running the combined validated firmware.
2. Include Note Buddy in Tailscale App split tunneling, as required for the selected tailnet enrichment backend.
3. Open Notes and press Sync now.
4. Let the production BLE handshake start the private device hotspot and Android's local Wi-Fi session.

Observed on the Pixel: context POST and note-list GET fail with `java.net.SocketException: Binding socket to network 110/111 failed: EPERM (Operation not permitted)`.
The Android VPN NetworkAgent reports `bypassable=false`, with Note Buddy UID 10337 included.
The failure is at `Network.bindSocket`, before the device receives the HTTP request.
The responsible seam is the device-hotspot HTTP client built with `network.socketFactory` in `DeviceRepositoryImpl.transferPending`.

## Preservation and successful independent paths

Remote enrichment succeeds after Note Buddy is included in the VPN.
The combined firmware boot, SD inventory, identity/pairing, BLE context-response sequence and acknowledged mode changes pass physical checks.
The app does not lose the pending recording after the rejected transfer.
The lead finalized the continuous-capture sample by requesting Standby, rather than resetting an active recording.
The existing 32-minute recording remains deliberately paused and was not resumed as part of this reproduction.

## Investigation limits

Default-route ping probes did not receive replies, but later bounded probes did not observe an active device-hotspot network; those results do not prove a default-route HTTP fallback cannot work.
Do not implement an unconditional unbound-socket fallback based on these probes.
Do not bypass the VPN's policy, remove the operator's app selection permanently, disable pairing/authentication, expose the bearer token or send audio to the remote model as a workaround.
Next controlled comparison should hold the actual hotspot connection open long enough to compare bound and default-route HTTP under the same app UID and same device address.
If Android's VPN policy genuinely prevents coexistence, the product must surface an actionable error and use a validated alternate transport rather than silently leaving one pending note forever.

## Controlled comparison outcome

Tailscale was temporarily paused through its actual Android connection switch; dumpsys confirmed no active VPN agent.
The same real Sync now action established the private hotspot and advanced to Receiving notes without the prior bind error.
The resumable download of pending `0-54` grew steadily, rather than stalling before HTTP.
Inspection of the first 44 WAV bytes revealed the retained recording is 667430956 bytes, mono 16 kHz/32000 bytes per second, about 20857 seconds long.
This is not a short acceptance sample, so the lead ended the diagnostic comparison instead of treating this as a batch/endurance run.
Tailscale was restored through the same switch, the UI showed Connected, the VPN agent returned and Note Buddy UID 10337 remained selected.
The partial WAV remained present at 116654080 bytes at restoration.
The recording was not deleted or acknowledged as complete.
This comparison isolates VPN policy as the boundary preventing transfer startup; it does not prove full WAV integrity or simultaneous capture/transfer.

## Remaining acceptance

- Prove a real pending WAV arrives with the frozen recording context and matching audio hash before acknowledgment.
- Preserve the selected remote-enrichment backend and restore any temporary diagnostic VPN selection changes.
- Exercise capture during a successful transfer, not merely during an attempted transfer that fails before HTTP.
- Reproduce and bound failure, retry and disconnect cleanup without losing recordings or pending acknowledgments.
