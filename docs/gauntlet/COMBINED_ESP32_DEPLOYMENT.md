# Combined ESP32 deployment and physical validation

## Verified deployment

The operator reconnected the ESP32 and requested immediate continuation of remaining acceptance work.
The lead confirmed `/dev/cu.usbmodem2101`, the Pixel ADB connection, no competing serial owner, and standby serial messages before resetting for backup.
The initial complete-flash read exceeded its 180-second deadline and produced no backup file; no firmware write was attempted against that incomplete read.
A bounded retry completed the full 8388608-byte backup.
Backup: `build/deployment-validation/esp32-pre-combined-7dae788-flash.bin`.
Backup SHA-256: `f882ed21895554d5cba4674600273cbfe98128e3369dcc713e4c3920fee4bec9`.
The actual ESP32-S3 MAC was `ac:27:6e:d1:ee:c8`.
The backed-up partition table matched the candidate exactly.
The OTA sequence selected app0 at `0x10000`, with a `0x300000` slot size.
The candidate bootloader matched the installed bootloader exactly.

Production Arduino compilation succeeded using the approved ESP32-S3 OPI PSRAM, custom partition, native CDC and 8 MB flash configuration.
The application image is 1831504 bytes and fits the existing app0 slot.
Application SHA-256: `7c5226b912b42abb51bf8d1ac1b99b5ef645af9d7ddf2ca125d75700847592ab`.
Only app0 was written; the bootloader, partition table, NVS and OTA selection were not written by the flash command.
The bundled esptool verified the written image hash but then rejected soft reset because that reset operation supports only ESP8266.
The lead did not treat the command's nonzero exit as whole-operation failure or blindly reflash.
Esptool 5.4.0 independently verified the application digest and issued the ESP32-S3 watchdog reset successfully.

## Actual boot and reconnection evidence

The real serial boot reports Note Buddy v1.9.0, 52 SD notes, original device name/MAC, bonded=1, BLE up and pending-note advertising.
The physical board reports no FT6336 touch controller and disables touch, rather than pretending touch hardware is available.
After phone reconnection, the board reports BLE connected, two successful command responses, then successful set-mode confirmation for always_on.
The phone Device screen displays the confirmed Always on mode only after that device response.
The phone Notes screen subsequently reports battery 80 percent, charging, one waiting note and Recording now.
The lead initiated Sync now from the actual Notes screen to test the production capture/transfer path.

The postboot OTA selection bytes match the complete backup exactly.
Postboot NVS bytes differ, so byte-for-byte NVS preservation is not claimed; boot and phone evidence establish retained identity/pairing, and context synchronization may legitimately update NVS.
No whole-product PASS, cold-power uncertainty, location revocation, transfer integrity or battery-only endurance result is claimed yet.
PR #15 remains draft and unmerged.

## Independent review and newly reproduced transfer blocker

An independent Sonnet reviewer checked the actual binary/log evidence and returned PASS for the finite flash-and-boot scope.
The reviewer performed no device, build, deployment or write operation and did not claim whole-product acceptance.

Sync now in the real Pixel UI failed while the selected-app Tailscale VPN was active.
Production context HTTP and note-list HTTP both failed with `SocketException: Binding socket to network 110/111 failed: EPERM`.
The VPN reports bypassable=false and includes Note Buddy UID 10337.
The direct-device hotspot path binds its HTTP socket factory to the Android local Wi-Fi network; this operation is rejected by the active VPN policy.
An initial default-route ping probe also received no reply, so bypassing the bind is not yet established as a safe working fix.
The lead requested Standby through the actual device screen to finalize the continuous-capture sample without resetting an active recording.
Transfer integrity, capture during successful transfer and delivery of new frozen recording context remain blocked by this reproducible networking failure.
The previously completed remote-enrichment sample still establishes the selected backend path, not simultaneous hotspot/VPN compatibility.

## Private local evidence

- `build/deployment-validation/esp32-pre-combined-backup-retry.log`: full backup completion and chip identity.
- `build/deployment-validation/esp32-combined-app-only-flash.log`: app-only write and hash verification, followed by unsupported soft reset.
- `build/deployment-validation/esp32-combined-verify-reset.log`: independent digest match and successful watchdog reset.
- `build/deployment-validation/esp32-combined-runtime.log`: actual boot and retained SD/pairing state.
- `build/deployment-validation/esp32-post-combined-nvs-ota.bin`: bounded postboot persistence readback.
- `build/deployment-validation/esp32-post-phone-reconnect.log`: firmware self-test, BLE/context handshake response sequence and always_on confirmation.

Flash dumps, settings, audio and private logs remain uncommitted.
