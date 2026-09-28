# Phone link firmware progress

Branch: `feat/phone-link` in `firmware/note-buddy`.
Pushed to `origin` (github.com/zeeshanhaque21/note-buddy). Never pushed to `upstream`.

## Commits

- 7185ac4 fix(ota): drop const for UpdateClass::write on core 3.2.0
- 82a7076 fix(touch): probe FT6336 once at boot, disable polling when absent
- e69244f feat(notes): transferred/phone_title meta + wav helpers
- 79a93ff feat(phone-link): BLE GATT + Wi-Fi HTTP transport
- e74981d feat(ui): phone link menu row + status line
- 1383a35 feat(app): wire into loop, `testnote` cmd, v1.6.0
- ca1a008 fix(phone-link): defer wifi connect off BLE callback + fix idle underflow
- 445c9c1 test(phone-link): PAIR serial command
- f636b6c test(sleep): suppress deep sleep while USB power in insecure test build
- 0269f91 fix(phone-link): route uid HTTP paths via onNotFound (core 3.2.0 Uri is exact-match)

## E2E status (insecure build, 2026-09-25)

Verified on hardware:

- BLE scan finds NoteBuddy-CB3F, protocol version 1, correct mfg flags.
- Info readable without bonding; name/fw/mac correct.
- `get_token` returns the 64-hex token.
- `wifi` op accepted; Status notified `wifi:up` + IP.
- `GET /api/v1/info` 200; `GET /api/v1/info` without bearer 401.
- `GET /api/v1/notes?pending=1` 200.
- Boot clean, no panic/Guru Meditation.
- Touch: one probe line, no NACK flood.
- Bug fixes 1 and 2 confirmed: Wi-Fi stayed up across many requests (deferred connect) and did not drop after the first request (idle underflow).

Not yet verified on hardware, fixes written + compiling + pushed:

- 0269f91 uid route dispatch. On the prior flash every `/api/v1/notes/<uid>...`
  request 404'd, because core 3.2.0 `Uri::canHandle` is exact string equality
  and the uid sub-paths fell through to `onNotFound`. That hook now dispatches
  GET audio, POST ack and DELETE by method and uid.
- Full download (byte count, Content-Length, WAV header), Range resume,
  ack, delete 409-then-204, and the 90 s Wi-Fi idle shutdown.

## Blockers

- The board dropped off USB again mid-run (no `/dev/cu.usbmodem*`) and did not
  return within 30 s. Flashing the uid-route fix and the secure v1.6.0 build is
  blocked until the board is back on USB with BOOT held.
- The secure v1.6.0 build is compiled clean but NOT flashed. The board last ran
  the insecure build *before* the uid-route fix, so the transfer tests could not
  pass yet.

## Build sizes

| Build | Flash | RAM |
| --- | --- | --- |
| baseline pre-BLE | 1,535,898 B (9%) | 70,804 B (21%) |
| secure v1.6.0 | 1,783,326 B (10%) | 80,176 B (24%) |
| insecure test | 1,789,278 B (10%) | 80,176 B (24%) |

## 2026-09-26 OTA over Wi-Fi (USB session 2)

- USB-flashed insecure v1.6.1 (Range + esp_read_mac + auto-sleep + OTA).
  Verified on hardware: name=NoteBuddy-EEC8 mac=ac:27:6e:d1:ee:c8; port stable
  3 min idle (auto-sleep fix); e2e 27 PASS / 0 FAIL incl. Range 206.
- rotate_token done; old token 401, new 200; .secrets/device.env updated.
- Fixed two OTA bugs found by hardware testing and pushed (ec6feb1):
  1. Core 3.2.0 WebServer buffers the POST body before the route handler, so
     /api/v1/ota now streams via the raw callback. Update.setMD5(nullptr)
     panicked (strlen(nullptr), Updater.cpp:488) - removed.
  2. verifyRollbackLater() is a C symbol; the override needed extern "C" or the
     weak default (false) won and Arduino auto-validated the OTA image.
- Good OTA PASSED: v1.6.3 -> v1.6.4, slot app0 -> app1, pending_verify false.
- BAD-image rollback test did not complete: board unresponsive (no USB serial,
  off LAN) after the abort cycle. Reported; awaiting recovery.

## 2026-09-26 rollback PASS (forensics)

Evidence in firmware-logs/rollback-forensics/:
- otadata.bin, sector 0: seq=1 state=VALID   (app0 = v1.6.4)
- otadata.bin, sector 1: seq=2 state=ABORTED (app1 = the bad v1.6.9)
  (state word is at offset 0x18 of each 4 KB ota_select entry, not 0x10)
- app0_head.bin strings: "=== Note Buddy v1.6.4 ==="
- app1_head.bin strings: "=== Note Buddy v1.6.9 ==="
=> Bootloader marked the pending bad image ABORTED and rolled back to app0.
   PASS rollback: bad OTA v1.6.9 aborted, previous slot v1.6.4 restored.
- Root cause of the earlier "unresponsive board": NOT a board fault.  esptool's
  --after hard_reset (RTS) left the chip in ROM download mode
  (rst:0x15 USB_UART_CHIP_RESET, boot:0x20 DOWNLOAD).  Battery keeps it powered
  so unplugging USB does not reset.  Use --after watchdog-reset.  tools/fw-flash.sh
  now overrides the upload recipe with --after watchdog-reset.

## 2026-09-26 wrong-SHA + secure OTA

- Wrong X-Firmware-SHA256: POST /api/v1/ota with a bogus 64-hex digest returned
  HTTP 400 {"err":"sha_mismatch"}; running version unchanged (still v1.6.4).
  PASS wrong-sha rejection.
- Secure v1.6.5 built (no PHONE_LINK_INSECURE_TEST, 1,786,234 bytes,
  sha256 c09a517f...). OTA'd over Wi-Fi: HTTP 200, body
  {"ok":true,"fw":"v1.6.4","reboot_in_ms":1500}, serial showed
  "[ota] image ok ... rebooting" then rst:0xc (RTC_SW_CPU_RST).  The image was
  accepted and the device rebooted.
- BLOCKER: after the secure image booted it ran the normal auto-sleep path
  (secure build = auto-sleep enabled) and entered ultra sleep.  USB fully
  de-enumerated, BLE stopped advertising, LAN down.  The port later
  re-enumerated (usbmodemRF8MA3AWAGZ2) but the SoC does not respond to esptool
  (no serial data), so the secure checks (Info without bonding, Command
  rejected without bonding, pairing-mode advertising, clean boot, no NACK
  flood) could NOT be run and are NOT claimed as passing.  Needs a physical wake.
- tools/fw-flash.sh now uses --after watchdog-reset (see rollback note above).

## 2026-09-26 sleep bug: secure build deep-sleeps on USB power

Root cause of the unreachable board after the secure OTA:
- The USB-power suppression in enterUltraSleep() was compiled ONLY under
  PHONE_LINK_INSECURE_TEST.  The secure build ran the normal auto-sleep path,
  and because isBatteryCharging() reads false on a settled full pack, it called
  esp_deep_sleep_start() while on USB - cutting USB-Serial/JTAG and BLE.
  The port re-enumerates (VBUS powers the USB PHY) but the SoC is not running,
  so esptool gets "No serial data received".
- Fix: move the isBatteryCharging() || Serial.isPlugged() guard out of the
  #ifdef so EVERY build keeps the board alive while on USB power.  A board
  on USB must never deep-sleep (user debugging over serial depends on it).
- Rebuilt secure v1.6.6 (1,786,314 bytes, sha256 1fc06ffb...).  Could not
  USB-flash it: the sleeping chip does not accept a sync.  Needs a physical
  wake/button press to recover, after which fw-flash.sh (--after watchdog-reset)
  will install v1.6.6.

## 2026-09-26 SECURE v1.6.6 verified on hardware (PASS)

Board recovered by user PWR press; USB-flashed secure v1.6.6 via
tools/fw-flash.sh (--after watchdog-reset), "Hash of data verified".

- PASS clean boot: "=== Note Buddy v1.6.6 ===", [SD] 6 notes,
  [phone] name=NoteBuddy-EEC8 mac=ac:27:6e:d1:ee:c8 bonded=0,
  [ota] self-test passed, app marked valid (err=0).
- PASS USB sleep fix: 5-min idle capture shows
  "[sleep] USB power present, sleep suppressed" at t=76s/196s/316s; the serial
  port stayed open the whole time (no deep sleep on USB).
- PASS NACK flood FIXED: exactly 3 "i2c.master" lines at the one-time boot
  FT6336 probe ([touch] no FT6336 at 0x38; touch disabled); ZERO NACK lines in
  the 5-minute idle capture.
- PASS Info readable without bonding:
  {"v":1,"name":"NoteBuddy-EEC8","fw":"v1.6.6","mac":"ac:27:6e:d1:ee:c8","ota":{"slot":"app0","pending_verify":false}}
- PASS Command write rejected without bonding:
  BleakGATTProtocolError (15, 'GATT Protocol Error: Insufficient Encryption').
- PASS pairing-mode advertising: NoteBuddy-EEC8, advertises at boot with
  manufacturer data 01 09 06 64 (flags 0x09, pending=6, battery=100%).
- Note: the serial "PAIR" command and "testnote" are compiled only under
  PHONE_LINK_INSECURE_TEST, so on a secure build pairing mode is entered from
  the device menu (PWR into menu, PWR x3 to Settings, REC, PWR x3 to "phone",
  REC, REC on "Pair"); the boot window also advertises.
