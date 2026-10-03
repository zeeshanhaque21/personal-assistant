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
| `e6d5d92` | round-1 gauntlet fix pass |
| `ebdea97` | PR body (round 1) |
| `5c760b0` | round-2 gauntlet fix pass (off-critical-path fix, atomic geocode merge) |
| `d1a8fff` | PR body host-test paths (round 2) |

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
rctx_lat, rctx_lon, rctx_approx, rctx_fix_ms, rctx_acc_m, rctx_time_ok, rctx_clock_ok, rctx_seg_ms`.
(`rctx_seg_unix` is still parsed for backward compatibility with the intermediate build, which wrote epoch
seconds; the current firmware writes `rctx_seg_ms` and never emits `rctx_seg_unix`.)
NVS keys in the `notebuddy` namespace: `rcv, rctime, rcsync, rctz, rctzoff, rclat, rclon, rcfix, rcacc,
rcapprox, rctok`. Stale-fix threshold 30 min (shared by firmware and `RecordingContext.STALE_FIX_MS`).

Numbers are parsed as whole tokens. `inf`, `nan`, letters, an empty value, exponent form (`1e9`) and trailing
garbage are all treated as **absent**, never coerced to `0` and never truncated to a fake precision.

`rctx_clock_ok` is the **device's** clock trust at snapshot time, distinct from the phone's `rctx_time_ok`.
Without a valid anchor (flat-RTC cold boot) it is `0`, `rctx_seg_ms` is omitted, and the wire omits
`startedAtUtcMs`; the cached location is still served with its `rctx_fix_ms` age. The phone's `rctx_time_ms`
(context-gather instant) is dropped from the snapshot when the device clock is untrusted.

Three payload budgets agree and are documented in `docs/PHONE_LINK_PROTOCOL.md`: **240** bytes for the BLE
command (one ATT write at MTU 247), **512** bytes for the firmware command-queue body, **480** bytes for the
HTTP `/api/v1/context` body. The full context object is ~265-277 bytes with a location, so the BLE path sends a
compact form of the same field names (coordinates at 4 dp, integer accuracy, no IANA id): ~180 bytes typical,
186 worst case.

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
- `core/.../store/NoteStore.kt` - codec encode/decode, `recordingContextObject`, `recordingContextJson`,
  `compactWire` (bounded BLE form).
- `core/.../util/Json.kt` - `optLongOrNull` / `optIntOrNull` / `optDoubleOrNull`.
- `core/.../device/DeviceHttp.kt` - `RemoteNote.context`, `sendContext` (bounded).
- `core/.../device/DeviceRepositoryImpl.kt` - requests one bounded fresh fix, then sends the `compactWire`
  context after `set_time` on BLE handshake; full context over Wi-Fi in `transferPending`.
- `core/.../device/NoteTransfer.kt` - device context -> `Note.recordingContext`.
- `core/.../device/RecordingContextProvider.kt` - foreground-only, best-effort fix; `requestFreshFix` bounded;
  `withNearbyAddress` / `reverseGeocodeInto` merge an address from the caller's coordinates only.
- `core/.../device/NativeReverseGeocoder.kt` - native `android.location.Geocoder`, cached, bounded retry,
  hard timeout; never blocks receipt or transcription.
- `core/.../record/PhoneRecorder.kt` - snapshot at start, after one bounded fresh fix.
- `core/.../NoteBuddyCore.kt` - one shared provider; `enrichAddressInBackground` reverse-geocodes a note's own
  frozen fix AFTER durable persistence, off the receipt/ACK path, for device and phone notes.
- `app/.../ui/note/NoteDetailScreen.kt` - `ContextCard` + optional foreground location opt-in.
- `core/src/main/AndroidManifest.xml` - foreground location permissions uncapped from API 32; no
  `ACCESS_BACKGROUND_LOCATION`.

## Exact commands

Firmware host test (from `firmware/note-buddy`):
```
c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_test.cpp -o /tmp/ctx-test && /tmp/ctx-test
c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_e2e_smoke.cpp -o /tmp/ctx-e2e && /tmp/ctx-e2e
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
  safety including hostile `.meta` values; strict whole-token parse for `inf`/`nan`/garbage/exponent/trailing
  garbage; device clock trust + segment start round trip; order-independent `rctx_seg_ms`/`rctx_seg_unix`
  precedence; no duplicate segment key on re-serialize; compact wire <= 240 bytes).
- Firmware compile: clean (sketch 1,826,718 bytes / 10%; globals 99,992 bytes / 30%).
- Android unit tests: 169 tests, 0 failures, 0 errors (adds `RecordingContextOrchestrationTest` 7 and keeps
  `RecordingContextEnrichmentTest` 10). The orchestration test uses a barrier (`CompletableDeferred`), not a
  sleep: it proves the start snapshot returns within a 1 s `withTimeout` while a gated fresh fix is blocked.
- `:app:assembleLiveDebug`: BUILD SUCCESSFUL.
- Representative host smoke `firmware/note-buddy/tools/recording_context_e2e_smoke.cpp`: firmware header +
  `.meta` parse replayed end to end. Before the fix it reproduced all four blockers; now all pass.

## Gauntlet fix pass (critic FAIL on a4eaabc)

Four blockers fixed at their responsible seams:

1. **Geocode / fresh-fix had no production callers.** `DeviceRepositoryImpl.sendContextOverBle` now requests
   one bounded `requestFreshFix` before building; `PhoneRecorder.buildRecordingContext` does the same at
   record start. `NoteBuddyCore.enrichAddressInBackground` reverse-geocodes a note's own frozen fix AFTER
   `notes.upsert` (durable), launched on the app `scope`, so it is off the receipt/ACK path and never delays a
   transfer, recording, or transcription. Addresses always describe the frozen coordinates.
2. **BLE 240-byte payload silently skipped real fixes.** A full context with a location is ~265-277 bytes and
   never fit, so every location was dropped. `NoteCodec.compactWire` builds a bounded object (same field
   names, 4 dp coordinates, integer accuracy, no IANA id) at ~180 bytes typical / 186 worst case. Budgets
   (240 BLE / 512 queue / 480 HTTP) are now documented consistently in `docs/PHONE_LINK_PROTOCOL.md`.
3. **Strict `.meta` parse.** `parseDouble`/`parseU64`/`parseInt32` now reject the whole token; `inf`, `nan`,
   garbage, exponent form and trailing garbage are absent, not `0` or truncated. A bad coordinate leaves
   `hasLocation=false`, so a legacy note never looks geolocated.
4. **Cold-boot precise time without trust.** `snapshotToNote(num, startUnix, clockTrusted)` encodes the
   device's own clock trust (`rctx_clock_ok`) and the real segment start (`rctx_seg_ms`); a precise start is
   written only when anchored, and the wire omits `startedAtUtcMs` otherwise. The phone cannot assert this.

Secondary: snapshot start is the device clock read at capture/segment open, independent of location gather;
the `.meta` writer still preserves unrelated `rctx_` keys; the `rctx_seg_unix` reader is retained for the
intermediate build only.

## Gauntlet fix pass 2 (critic FAIL on ebdea97; review `40c605b:docs/gauntlet/CONTEXT_CANDIDATE_REVIEW_V2.md`)

The round-1 fix moved the 8 s fresh-fix await onto the recording and handshake critical paths. Fixed by
separating "snapshot from cache" from "refresh independently":

1. **BLOCKER-1: capture start no longer awaits a fix.** `PhoneRecorder.start` snapshots the context from the
   CACHE only via `snapshotStartContext(source)` (never calls `requestFreshFix`), then opens the hub and sends
   `ACTION_START`. The fresh fix is requested after capture is open, on the engine `scope`, so it benefits the
   NEXT recording and never delays this one. Cancellation propagates (a `CancellationException` is rethrown,
   not swallowed).
2. **HIGH-2: the BLE handshake no longer holds the link for a fix.** `DeviceRepositoryImpl.sendContextOverBle`
   builds the compact context from the cached fix and sends it immediately; the fresh-fix refresh is launched
   after the command, off the handshake. `setTime` (pairing, before token fetch, and every reconnect) therefore
   returns without waiting on location.
3. **HIGH-3: background geocode is a field-level merge, not a blind upsert.**
   `NotesRepositoryImpl.applyNearbyAddress(uid, expected, enriched)` re-reads the CURRENT note under the
   existing mutex, refuses when the note is gone or its frozen fix changed, and writes only the address fields
   (`nearbyAddress`/`geocodingProvider`/`geocodedAtUtcMs`), preserving title/tags/speakers/review. A delete
   during the geocode is not resurrected on disk or in the index. The network lookup runs OUTSIDE the lock.
4. **MEDIUM-4: segment-key precedence is explicit and order-independent.** `parseMeta` prefers `rctx_seg_ms`
   and ignores `rctx_seg_unix` whenever the ms form was seen, whatever the line order.
   `appendNoteMetaBlock` now strips prior `rctx_` lines before appending, so repeated snapshots never leave
   duplicate keys.
5. **MEDIUM-5: quantization is not hidden.** `NoteCodec.compactWire` raises the sent `accuracyMeters` to at
   least the 4 dp rounding error and flags `approximate`, so a device note cannot claim the phone's submeter
   accuracy at rounded coordinates. The note screen formats coordinates to 4 dp and labels the distance
   "Approximate location, within about N m" for an approximate fix.
6. **LOW-6: provenance documented.** `rctx_time_ok` is the phone's own clock claim; `rctx_clock_ok` is device
   trust. Commented at the serializer and on the domain field.

New tests: `RecordingContextOrchestrationTest` (7) proves the start snapshot completes while a gated fresh fix
is still blocked (`withTimeout(1_000)`), fast and stalled fixes yield the same snapshot, a title edit during a
delayed geocode survives, a delete during the geocode is not resurrected, a geocode against a changed fix is
refused, and a legacy note has no context object. Firmware host test adds order-independent segment-key
precedence and no-duplicate-key on re-serialize.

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
