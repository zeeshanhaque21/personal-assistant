# Phone link firmware progress

Branch: `feat/phone-link` in `firmware/amar-note`.
Pushed to `origin` (github.com/zeeshanhaque21/amar-note). Never pushed to `upstream`.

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

- BLE scan finds AmarNote-CB3F, protocol version 1, correct mfg flags.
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
