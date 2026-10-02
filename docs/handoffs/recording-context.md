# Handoff: recording context (phone-supplied time + location)

Worker branch `feat/note-recording-context`, base `feat/note-context-speaker-library`, draft PR
[#20](https://github.com/zeeshanhaque21/personal-assistant/pull/20). Refs #14.

## Scope delivered

The device has no GPS. The phone supplies its clock and its latest permitted location fix; the device
freezes that snapshot into a note at recording **start** (manual, phone-triggered, and each always-on
segment open), never at finalize or sync.

Absence vs stale vs zero is load-bearing and preserved end to end:
- a missing coordinate is not `(0,0)`;
- a missing time is not epoch 0;
- an old fix stays identifiable as an old fix (`rctx_fix_ms` / `isStale`);
- an approximate fix is labelled approximate, never silently promoted.

## Commits

| SHA | What |
|-----|------|
| `40ca704` | `feat(firmware): phone-supplied recording context (time + location)` |
| `32b475e` | `feat(android): recording context, native reverse geocoding and location UI` |

## Wire schema (firmware v1.9.0)

BLE op `context`, or the body of `POST /api/v1/context` (max 480 bytes; BLE body limit 240 bytes).
All fields optional; absent means unknown, never zero.

| field | type | notes |
|-------|------|-------|
| `startedAtUtcMs` | uint64 | phone UTC at capture |
| `contextSyncedAtUtcMs` | uint64 | when the phone gathered the update |
| `timezoneId` | string | IANA id, best-effort |
| `timezoneOffsetMinutes` | int | UTC offset in effect |
| `latitude` / `longitude` | double | a pair; a lone value is not a fix |
| `locationFixUtcMs` | uint64 | when the fix was taken (may be older than the update) |
| `accuracyMeters` | float | horizontal accuracy |
| `approximate` | bool | Android reported an approximate location |
| `timeSynchronized` | bool | phone believed its clock was set |

Out-of-range / non-finite values are rejected **individually**; a bad coordinate does not discard a usable
time. An update with no usable field returns `ok:false, err:"bad_context"` and leaves the previous snapshot
untouched.

Device `.meta` keys are prefixed `rctx_`: `rctx_v, rctx_time_ms, rctx_sync_ms, rctx_tz, rctx_tz_off_min,
rctx_lat, rctx_lon, rctx_approx, rctx_fix_ms, rctx_acc_m, rctx_time_ok, rctx_seg_unix`.
NVS keys in the `notebuddy` namespace: `rcv, rctime, rcsync, rctz, rctzoff, rclat, rclon, rcfix, rcacc,
rcapprox, rctok`. Stale-fix threshold 30 min (shared by firmware and `RecordingContext.STALE_FIX_MS`).

`GET /api/v1/notes` now carries a nested `context` object per note (parsed from the note `.meta`), so the
phone persists the same frozen context the device recorded.

## Files

Firmware:
- `firmware/note-buddy/note_buddy/src/app/recording_context.h` - pure model: validation, absence/stale/zero,
  fixed-point formatting, `.meta` serialize + parse, wire JSON.
- `firmware/note-buddy/note_buddy/src/app/context_store.h` / `.cpp` - NVS store, `applyUpdate`,
  `snapshotToNote`.
- `firmware/note-buddy/note_buddy/src/app/notes.{h,cpp}` - `readNoteMetaRaw`, `appendNoteMetaBlock`,
  `isOwnedMetaKey`; `writeMetaAll` preserves non-owned `rctx_` lines.
- `firmware/note-buddy/note_buddy/src/app/phone_link.cpp` - `context` op, `handleContext()`, route, nested
  `context` in `handleNotes()`.
- `firmware/note-buddy/note_buddy/src/app/record.cpp` - snapshot at segment start.
- `firmware/note-buddy/note_buddy/config.h` - `FIRMWARE_VERSION` v1.9.0.
- `firmware/note-buddy/tools/recording_context_test.cpp` - host test.

Android (`app/android`):
- `domain/.../domain/Model.kt` - `RecordingContext`, `Note.recordingContext` (default null).
- `core/.../store/NoteStore.kt` - codec encode/decode, `recordingContextObject`.
- `core/.../util/Json.kt` - `optLongOrNull` / `optIntOrNull` / `optDoubleOrNull`.
- `core/.../device/DeviceHttp.kt` - `RemoteNote.context`, `sendContext` (bounded).
- `core/.../device/DeviceRepositoryImpl.kt` - context after `set_time` on BLE handshake; over Wi-Fi in
  `transferPending`.
- `core/.../device/NoteTransfer.kt` - device context -> `Note.recordingContext`.
- `core/.../device/RecordingContextProvider.kt` - foreground-only, best-effort fix; never a background
  request.
- `core/.../device/NativeReverseGeocoder.kt` - native `android.location.Geocoder`, cached, bounded retry,
  hard timeout; never blocks receipt or transcription.
- `core/.../record/PhoneRecorder.kt` - snapshot at start.
- `app/.../ui/note/NoteDetailScreen.kt` - `ContextCard` + optional foreground location opt-in.
- `core/src/main/AndroidManifest.xml` - foreground location permissions uncapped from API 32; no
  `ACCESS_BACKGROUND_LOCATION`.

## Exact commands

Firmware host test:
```
c++ -std=c++11 -Wall -Wextra -Werror firmware/note-buddy/tools/recording_context_test.cpp \
  -o build/recording-context-test && ./build/recording-context-test
```
Firmware compile (from `firmware/note-buddy`):
```
arduino-cli compile --fqbn esp32:esp32:esp32s3:PSRAM=opi,CDCOnBoot=cdc,FlashSize=8M,PartitionScheme=custom \
  --build-property "build.custom_partitions=$PWD/note_buddy/partitions.csv" note_buddy/note_buddy.ino
```
Android (from `app/android`):
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1
```

## Host-verified results

- Firmware host test: PASS (validation, absence/stale/zero, `.meta` serialize + parse round trip, JSON
  safety including hostile `.meta` values).
- Firmware compile: clean (sketch 1,825,950 bytes / 10%; globals 99,992 bytes / 30%).
- Android unit tests: 152 tests, 0 failures, 0 errors (`RecordingContextWireTest` 6,
  `NoteCodecTest` context cases, `NoteTransferTest` device-context + `sendContext` bound cases).
- `:app:assembleLiveDebug`: BUILD SUCCESSFUL.

## Incidental same-fixes (lead dedup - review builder owns)

These two base-branch compile failures are unrelated to this feature and blocked isolated validation:
- `core/.../NoteBuddyCore.kt:119` - `Context` shadowed `app.notebuddy.core.speaker.SpeakerLibrary`
  ("Unresolved reference 'notebuddy' on receiver of type 'Context'"). Fixed: import + short class name.
- `core/.../llm/CorrectionMemory.kt:29` - cross-module smart cast impossible on `transcript.review`.
  Fixed: bind `val review` then dereference.

## Hardware / physical gates (NOT run, NOT proven)

No physical-device proof is claimed. Still required on a real board + phone:
1. Real BLE handshake and Wi-Fi session both deliver context; the device stamps a real recording start.
2. Real native reverse geocode (online and offline), approximate labelling, and cache reuse.
3. Phone permission flows: deny -> time-only context (no fabricated location); grant -> fix attached;
   `ACCESS_BACKGROUND_LOCATION` never requested.
4. Clock/sleep/reboot: context survives deep sleep, reboot and cold power; record-start snapshot is
   immutable; a later update never rewrites an existing note.
5. Old-firmware compatibility: a v1.8.0 device answers `unknown_op` and the app swallows it.
6. Note-screen display on a real viewport (stale label, approximate label, no-location state).

## Out of scope

No change to the review/learning worker's LLM pipeline, the speaker library, or the grounding-date worker.
No Google API key or external geocoding provider. No background location permission.
