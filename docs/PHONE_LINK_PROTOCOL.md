# Note Buddy phone link protocol (v1)

Contract between the ESP32-S3 firmware (`firmware/note-buddy`) and the Android app engine (`app/android/core`) in this repository.
Both sides implement exactly this document.
Changes go through the orchestrator; do not change it unilaterally.

## Roles

- Bluetooth LE: pairing, Wi-Fi provisioning, status, waking the phone, handing over the HTTP address and token.
- Wi-Fi HTTP: bulk audio transfer from device to phone (the device is the server, the phone pulls).
- The phone does all speech-to-text and diarization; the device never receives transcripts except an optional title.
- Existing device features (captive portal, cloud STT, GitHub sync, OTA) keep working; phone link is an additional transfer mode.

## Device clock

- At boot the device loads the time from the PCF85063 RTC, which keeps running on the LiPo.
- If the RTC was never set (or the battery ran flat) and Wi-Fi is configured, the device brings Wi-Fi up once at boot and fetches NTP in the background, then writes the RTC.
- The phone also sends `set_time` on every connection, which corrects drift and the timezone.
- Notes recorded before any of these succeed carry `created = 0`; the phone lists them under "Date unknown" after all dated notes.

## Recording context (time + location)

Firmware v1.9.0 adds a versioned phone-supplied context update. The device has no GPS: the phone sends its own clock and its latest permitted location fix, and the device freezes that snapshot at recording start.

### Context update wire object

Sent as the BLE `context` op payload, or as the body of `POST /api/v1/context`. All fields are optional; absent means unknown, never zero.

| Key | Type | Meaning |
|---|---|---|
| `startedAtUtcMs` | uint64 | Phone UTC time when the update was sent. |
| `contextSyncedAtUtcMs` | uint64 | When the phone gathered this update. |
| `timezoneId` | string | IANA id (best-effort, e.g. `America/Los_Angeles`). Max 40 chars. |
| `timezoneOffsetMinutes` | int32 | UTC offset in effect at the fix/sync time. Range ±960. |
| `latitude`, `longitude` | double | Latest permitted fix; accepted only as a pair, in range, finite. |
| `locationFixUtcMs` | uint64 | When the fix was taken (may be older than the update). |
| `accuracyMeters` | float | Horizontal accuracy, finite, 0..1e6. |
| `approximate` | bool | Android reported an approximate-location result. |
| `timeSynchronized` | bool | The phone believed its clock was set. |

Out-of-range and non-finite values are rejected individually; a bad coordinate does not discard a usable time update. An update with no usable field returns `ok:false, err:"bad_context"` and leaves the previous snapshot untouched.

Three payload budgets apply, and they must agree: **240 bytes** for the BLE command (one ATT write at MTU 247, 244 minus the client's safety cap), **512 bytes** for the firmware command-queue body, and **480 bytes** for the HTTP `POST /api/v1/context` body.

The full object above exceeds 240 bytes as soon as a location is present (about 265-277 bytes with a long IANA id), so the BLE path sends a **compact** form of the same field names: `contextSyncedAtUtcMs`, `timezoneOffsetMinutes`, `latitude`/`longitude` trimmed to 4 decimal places (~11 m), `approximate`, `locationFixUtcMs`, and `accuracyMeters`. `timezoneId` and the precise start are omitted on BLE (they travel over Wi-Fi). A compact object measures about 180 bytes typical and 186 bytes worst case. The phone never silently drops a context that does not fit: it asserts the compact form is within budget, and logs if a future field pushes it over.

Because trimming to 4 decimal places moves the point, the compact form never advertises a finer accuracy than the rounding: `accuracyMeters` is raised to at least the displacement the rounding introduced, and the context is flagged `approximate`. A device note therefore cannot claim the phone's submeter accuracy at rounded coordinates.

### Snapshot semantics

- The context is snapshotted into a note's `.meta` at recording **start** (manual recording, phone-triggered recording, and each always-on segment's open), never at finalize or sync time. The start time is the device's own clock read at segment open (`rctx_seg_ms`), independent of when the location was gathered.
- A precise recording-start UTC (`rctx_seg_ms`, and the wire's `startedAtUtcMs`) is written only when the device clock was anchored. After a cold power cycle with an invalid clock, the start is absent rather than guessed from the last sync time.
- Later context updates never rewrite an existing note's snapshot. A fix that grows old stays identifiable as an old fix via `rctx_fix_ms`.
- The context survives deep sleep and reboot because it lives in NVS; a cold boot with no stored context simply writes no context keys.
- The device never presents the phone's cached fix as the device's current physical position. `approximate` is preserved so the phone can label a nearby address as approximate.

### Note metadata keys

At recording start the following lines are appended to `note_NNN.meta` (only for fields that are present):

```
rctx_v=1
rctx_time_ms=<phone UTC ms>
rctx_sync_ms=<context sync UTC ms>
rctx_tz=<IANA or POSIX id>
rctx_tz_off_min=<offset>
rctx_lat=<double>
rctx_lon=<double>
rctx_approx=<0|1>
rctx_fix_ms=<fix UTC ms>
rctx_acc_m=<metres>
rctx_time_ok=<0|1>
rctx_clock_ok=<0|1, the DEVICE clock was anchored at snapshot time>
rctx_seg_ms=<this segment's real device start (UTC ms), only when the clock was trusted>
```

`rctx_clock_ok` is the device's own clock trust, distinct from the phone's `rctx_time_ok`. On a flat-RTC cold boot without a valid anchor it is `0` and `rctx_seg_ms` is absent, so a precise recording-start UTC is never manufactured; the wire then omits `startedAtUtcMs`. The cached location is still written (age known from `rctx_fix_ms`). The phone's `rctx_time_ms` is the context-gather instant and is dropped from the snapshot when the device clock is untrusted. `rctx_time_ok` is the phone's own clock claim and never substitutes for `rctx_clock_ok`.

`rctx_seg_ms` takes precedence over the legacy `rctx_seg_unix` (epoch seconds) whenever both are present, regardless of line order, and a re-snapshot replaces prior `rctx_` lines rather than appending duplicates.

Numbers are parsed as whole tokens: `inf`, `nan`, letters, empty values, exponent form (`1e9`), and trailing garbage are all treated as **absent**, never coerced to `0` or truncated. A coordinate only counts when both `rctx_lat` and `rctx_lon` are present and in range, so a legacy note never looks geolocated.

A note with no stored context has no `rctx_` keys, so older notes and older firmware stay compatible: absent fields read as unknown, not as zero coordinates or a guessed date. The `.meta` writer preserves every key it does not own, so these lines survive later tag/title/ack rewrites.

The `GET /api/v1/notes` entry carries the same context as a nested `context` object (present only when the note has one) so the phone can persist it without a second round trip.

## Recording format

- WAV, PCM s16le, 16000 Hz, mono, from `/notes/note_NNN.wav` on the SD card.
- Maximum recording length is 12 hours (`MAX_REC_MS`), so one file is at most about 1.38 GB (16 kHz × 2 bytes × 43 200 s = 1 382 400 000 bytes). All size fields on both sides are 32-bit: `bytes`, `Content-Length` and the WAV RIFF/data sizes all fit in `uint32` (max 4 294 967 295), and `duration_ms` at 12 h is 43 200 000.
- The device refreshes the WAV header sizes every 60 s while recording (`REC_HDR_EVERY_MS`), and repairs any stale header from the actual file length at boot, so a note left behind by a power cut still parses. Until that repair runs the header sizes of an interrupted recording are stale — readers must trust the file length (the `bytes` field and `Content-Length`), not the RIFF/data sizes.
- The device's own cloud STT upload is capped at 25 MB by the provider, so a note longer than about 13.6 min (`WHISPER_MAX_BYTES`) is never sent from the device: the sync skips it, shows "too long - phone" on the transcribing screen, and logs `too long (N B) - transcribe on phone`. Those notes must be transcribed on the phone, which has no upload limit.
- Note identity: `uid = "<created_unix>-<num>"`, where `num` is the device note number and `created_unix` is the recording start time in UTC seconds.
  Note numbers can be reused after deletion, so the phone keys notes on `(device_mac, uid)`.

## Bluetooth LE

- Device name in advertising: `NoteBuddy-XXXX` (last 4 hex digits of the Wi-Fi MAC, upper case).
  Firmware before v1.8.0 (the Note Buddy name) used `NoteBuddy-XXXX`; the phone accepts both.
  The mDNS service type stays `_notebuddy._tcp` and the NVS namespace stays `notebuddy`, so renaming did not change the protocol or wipe settings.
- Primary service UUID: `7b3e0001-8c4a-4e0f-9d7a-2f1c5a6b9e10`.

| Characteristic | UUID | Properties | Content |
|---|---|---|---|
| Info | `7b3e0002-8c4a-4e0f-9d7a-2f1c5a6b9e10` | read | JSON `{"v":1,"name":"NoteBuddy-C8E1","fw":"v1.6.0","mac":"ac:27:6e:d1:ee:c8"}` |
| Status | `7b3e0003-8c4a-4e0f-9d7a-2f1c5a6b9e10` | read, notify | JSON status object (below) |
| Command | `7b3e0004-8c4a-4e0f-9d7a-2f1c5a6b9e10` | write (with response) | JSON command object (below) |
| Response | `7b3e0005-8c4a-4e0f-9d7a-2f1c5a6b9e10` | notify | JSON `{"id":<cmd id>,"ok":true,...}` or `{"id":..,"ok":false,"err":"<code>"}` |

- The phone requests MTU 247, so one ATT write carries at most 244 bytes; the phone caps the context command at 240 bytes.
  The single payload budget is therefore 240 bytes for BLE, 512 bytes for the firmware command queue body, and 480 bytes for the HTTP `/api/v1/context` body. The full context object does not fit 240 bytes once a
  location is present, so the BLE path sends a compact form (see the context extension below); the HTTP path sends the full object.
- Status object: `{"bat":87,"chg":false,"rec":false,"pending":3,"wifi":"up|connecting|down|unconfigured","ip":"192.168.68.140","port":80,"ssid":"home"}`.
  Status is notified on every change of any field.
  Two-mode firmware additionally reports `mode:"standby|always_on"`, `capture:<bool>`, `drops:<capture ring overruns>`, `device_ap:true` and `net:"home|fallback|device_ap"`.
  `rec` is true during manual recording or continuous always-on capture, while `capture` specifically identifies the always-on engine.
  Only completed indexed notes are downloadable; the open capture file is not exposed.

### Security and pairing

- Info is readable without bonding. Status, Command and Response require an encrypted, bonded link.
- Bonding uses LE Secure Connections with passkey entry; the device has IO capability DisplayOnly and shows the 6-digit passkey on the e-paper.
- The device accepts new bonds only in pairing mode: entered from the device menu (Settings > Phone > Pair) or automatically on first boot when no bond exists.
  Pairing mode lasts 3 minutes; the device keeps at most one bonded phone and replaces it on a new pairing.
- After bonding, the phone sends `get_token` once and stores the HTTP token in Android Keystore-backed storage.
- Test builds may define `PHONE_LINK_INSECURE_TEST=1` to drop the encryption requirement for automated Mac testing; release builds never set it.

### Commands

Every command carries an integer `id` that the response echoes.

| Command | Effect | Response extras |
|---|---|---|
| `{"id":1,"op":"get_token"}` | Returns the HTTP bearer token (32 random bytes, lowercase hex), created once and kept in NVS. | `"token":"<64 hex>"` |
| `{"id":2,"op":"wifi","ssid":"..","pass":".."}` | Stores Wi-Fi credentials (same NVS keys as the captive portal) and connects. | `"ip":".."` once connected, or `ok:false, err:"wifi_failed"` after 20 s |
| `{"id":3,"op":"wifi_up"}` | Brings Wi-Fi and the HTTP server up now (stays up per the idle rule below). | `"ip":"..","port":80` |
| `{"id":4,"op":"rotate_token"}` | Replaces the HTTP token. | `"token":".."` |
| `{"id":5,"op":"set_time","unix":1790400000,"tz":"PST8PDT,M3.2.0,M11.1.0"}` | Sets the RTC and POSIX timezone. | none |
| `{"id":6,"op":"unpair"}` | Deletes the bond and the token. | none |
| `{"id":7,"op":"set_mode","mode":"always_on"}` | Starts capture and persists device-owned mode; `standby` drains and closes the active note. | Confirmed `"mode":"always_on|standby"`; failure leaves mode unconfirmed. |
| `{"id":8,"op":"ap_start","retry":false}` | Opens a private WPA2 device AP and HTTP server for bulk transfer. A user-initiated retry sends `retry:true` to reset the failure budget; automatic attempts do not. | `"ssid":"NoteBuddy-XXXX","pass":"<session secret>","ip":"192.168.4.1"` |
| `{"id":9,"op":"sync_done"}` | Confirms session completion, then closes Wi-Fi and the BLE connection after a short response-drain delay. | none |
| `{"id":10,"op":"wifi_down"}` | Closes the legacy STA HTTP transport. | none |
| `{"id":11,"op":"context", ...}` | Stores a validated phone time/location update in NVS for later recording-start snapshots. All fields optional; see "Recording context" below. | none, or `ok:false, err:"bad_context"` when nothing usable or every value is out of range. |

Mode changes and AP credentials require an authenticated encrypted control link.
Commands are queued out of NimBLE callbacks and executed by the application owner.
While a completed file streams, mode changes remain serviced; unrelated commands receive `busy` rather than changing the stream's transport underneath it.

Unknown ops return `ok:false, err:"unknown_op"`.

### Advertising and waking the phone

- Advertising packet: flags, the complete 128-bit service UUID, and manufacturer data with company ID `0xFFFF` followed by 4 bytes `[1 (protocol version), flags, pending (0-255), battery %]`.
  Flag bits: bit0 notes pending, bit1 recording, bit2 Wi-Fi up, bit3 pairing mode.
- The scan response carries the device name.
- The device advertises (interval 100-200 ms) in pairing mode, for a bounded 30-second discovery window after a saved recording, from any wake until it goes back to sleep (2 minutes idle), and while USB power is present.
  Pending bonded notes use RTC-retained retry waits of 5/10/20/40 minutes and stop timed wakes after the fifth failed opportunity.
  An acknowledged recording resets the failure budget while preserving the remaining pending count.
  "USB power present" is currently detected as a USB host being connected (`Serial.isPlugged()`) or the battery voltage reading as charging; a wall charger with a full battery looks like battery power, so the board may deep-sleep on it.
  Open question: whether VBUS or the ETA6098 CHRG pin reaches a GPIO on this board (check the schematic); if so, switch to that signal.
  Otherwise it does not advertise, so deep sleep stays cheap.
- The phone keeps a background BLE scan filtered on the manufacturer data (PendingIntent scan), and starts a transfer when it sees bit0 set.
  (The Galaxy Note 10+ controller never matched a service UUID filter, so the phone filters on company ID `0xFFFF` and version byte `1` instead.)

## Wi-Fi HTTP API

- Plain HTTP on port 80 on the device AP or legacy LAN address (from BLE). Legacy mDNS: host `notebuddy-xxxx.local`, service `_notebuddy._tcp`.
- Every request needs `Authorization: Bearer <token>`; otherwise the response is `401`.
- Errors are JSON `{"err":"<code>"}` with a matching HTTP status.

| Method and path | Response |
|---|---|
| `GET /api/v1/info` | `{"v":1,"name":"..","fw":"..","mac":"..","bat":87,"chg":false,"sd_used_mb":120,"sd_total_mb":30436,"notes":12,"pending":3}` |
| `GET /api/v1/notes?pending=1` | `[{"uid":"1790400000-7","num":7,"created":1790400000,"duration_ms":42310,"bytes":1353964,"tags":["work"],"transferred":false,"context":{...}}]`, oldest first. Without `pending=1`, all notes. |
| `GET /api/v1/notes/{uid}/audio` | The WAV file, `Content-Type: audio/wav`, exact `Content-Length`. Supports a single `Range: bytes=N-` for resume (`206`, `Content-Range`). |
| `POST /api/v1/notes/{uid}/ack` | Body `{"title":"optional, max 40 chars"}`. Marks the note transferred (persisted in its meta file); the title, if given, replaces the date label in the device note list. `204`. |
| `DELETE /api/v1/notes/{uid}` | Deletes the note from the SD card. Allowed only if transferred, otherwise `409 {"err":"not_transferred"}`. `204`. |
| `POST /api/v1/context` | Body: the same bounded JSON context object as the BLE `context` op (max 480 bytes). Stores it for later snapshots. `200 {"ok":true}` or `400 {"err":"bad_context"}`. |

- The phone verifies each download: byte count equals `bytes` and `Content-Length`, the RIFF header parses, format is 16 kHz mono s16, and the data chunk length matches.
  Only then does it send `ack`.
- Legacy Wi-Fi idles down after 90 seconds without authenticated HTTP activity.
  AP sessions end on `sync_done` or 180 seconds without authenticated progress; successful stream writes refresh progress, so file size alone does not expire a healthy transfer.
  Manual recording takes priority and refuses transfers with `503 {"err":"recording"}`.
  Always-on capture continues during completed-file transfers; OTA, USB mass storage, playback and legacy cloud sync require standby.
- The device serves one request at a time; the phone downloads sequentially.

## Firmware update over Wi-Fi

Lets the Mac (and later the phone app) update firmware without USB; USB stays the recovery path.

| Method and path | Behaviour |
|---|---|
| `POST /api/v1/ota` | Body: the raw app image (`note_buddy.ino.bin`, not the merged image), `Content-Type: application/octet-stream`, exact `Content-Length`, header `X-Firmware-SHA256: <64 hex>` of the body. The device streams it into the inactive OTA slot while hashing it. Responses: `200 {"ok":true,"fw":"<new version>","reboot_in_ms":1500}` then reboot into the new slot; `400 {"err":"sha_mismatch"}`, `400 {"err":"bad_image"}` (not a valid ESP32-S3 app image), `413 {"err":"too_large"}` (bigger than the slot), `503 {"err":"recording"}`, `409 {"err":"low_battery"}` (below 30% and not charging). A failed upload never touches the running slot. |

- `GET /api/v1/info` gains `"ota":{"slot":"app0|app1","pending_verify":false}`.
- Rollback: the new image boots in pending-verify state.
  It marks itself valid (`esp_ota_mark_app_valid_cancel_rollback()`) only after a boot self-test passes: display initialised, SD mounted, BLE started, and the main loop alive for 30 s.
  If it crashes or resets before that, the bootloader boots the previous slot again (`verifyRollbackLater()` returns true so Arduino does not auto-validate).
- Uploads use the same bearer token as the rest of the API.
- Mac tool: `tools/fw-ota.sh <path/to/note_buddy.ino.bin>` reads the device address and token from `.secrets/device.env` (`DEVICE_IP`, `DEVICE_TOKEN`), uploads, waits for the reboot, and confirms the new version via `GET /api/v1/info`.

## Phone-side transfer sequence

1. Background scan sees the advertisement with the pending flag, or the user taps Sync.
2. Connect GATT and read Status.
   If `device_ap` is true, request `ap_start`, join the private hotspot with Android's local-only network request, and bind only device HTTP sockets/DNS to that network.
   If Android requires association approval, the user must approve it; background joins are not promised to be silent.
   Older firmware without this capability uses `wifi_up` and the existing LAN/phone-hotspot route.
3. `GET /api/v1/notes` (all notes, not `pending=1`) and cross-check each uid against the phone's own record of notes it has received from this device.
   For each new note: download audio to private storage, verify the byte count/range and WAV structure, fsync audio, atomically publish it, persist the note, fsync receipt, and only then `ack` if it is not already `transferred`.
   For a received note whose remote ACK is still missing, retry ACK without downloading or creating the note again.
   `transferred` only means some phone took the note, so a second phone paired later still catches up on everything still on the SD card.
   A note deleted in the app stays recorded as received and is not downloaded again.
   The pending count and flag only wake phones for notes no phone has taken yet; catching up older notes happens on the next sync.
4. Queue each verified note for transcription and diarization on the phone.
5. Finish with `sync_done` for the device AP, or `wifi_down` for legacy STA, then release the requested Android network and GATT connection.
   Failed shutdown commands do not discard local recordings; the device's inactivity deadline is the fallback.

## Validation status

Build, host policy, screen-simulator and software HTTP transaction evidence is tracked in [TWO_MODE_VALIDATION.md](TWO_MODE_VALIDATION.md).
The physical board/Android association and battery-powered lifecycle remain required acceptance gates.
