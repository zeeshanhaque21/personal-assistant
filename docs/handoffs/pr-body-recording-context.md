# Recording context: phone-supplied time + location, native reverse geocoding

Worker branch for the recording-context slice of the note context and speakers plan (`Refs #14`).
Base integration branch: `feat/note-context-speaker-library`.

## What this does

The device has no GPS. This adds a versioned context extension so the phone supplies its clock and its
latest permitted location fix, and the device freezes that snapshot into a note at recording **start**:

- **Firmware**: `context` BLE op and `POST /api/v1/context`; validated NVS store; `.meta` snapshot at
  segment start (manual + always-on open); nested `context` object on `GET /api/v1/notes`.
- **Android**: `RecordingContext` domain type, codec, send on the BLE handshake and the Wi-Fi session path,
  note-receipt mapping, phone-recorder snapshot, native reverse geocoding, and location display/permission UI.

Absence vs stale vs zero is preserved end to end: a missing coordinate is not `(0,0)`, a missing time is
not epoch 0, and an old fix stays identifiable as an old fix.

## Verification (run on this worktree)

Firmware host test (from `firmware/note-buddy`):
```
c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_test.cpp -o build/ctx-test && ./build/ctx-test
c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_e2e_smoke.cpp -o build/ctx-e2e && ./build/ctx-e2e
```
Firmware compile:
```
arduino-cli compile --fqbn esp32:esp32:esp32s3:PSRAM=opi,CDCOnBoot=cdc,FlashSize=8M,PartitionScheme=custom \
  --build-property "build.custom_partitions=$PWD/note_buddy/partitions.csv" note_buddy/note_buddy.ino
```
Android:
```
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1
```
Result: firmware compiles clean (sketch 1,826,718 B / 10%, globals 99,992 B / 30%); android unit tests
169 tests / 0 failures / 0 errors; app assembles.

## Gauntlet fix pass (harsh-critic FAIL on `a4eaabc`)

A fresh-context critic failed the first candidate on four blockers; each is fixed at its responsible seam
with end-to-end host tests, not helper-only tests:

1. **Fresh fix / geocode had no production callers.** The BLE handshake and phone-record start now request
   one bounded fresh fix; `NoteBuddyCore.enrichAddressInBackground` reverse-geocodes each note's own frozen
   fix after durable persistence and off the receipt/ACK path.
2. **BLE context never fit and was silently skipped.** A full context with a location is ~265-277 B against
   the 240-byte single ATT write. `NoteCodec.compactWire` now sends a bounded form (~180 B typical, 186
   worst) using the field names the firmware already validates.
3. **Strict `.meta` parse.** `inf`/`nan`/garbage/exponent/trailing-garbage numbers are absent, never coerced
   to `0` or truncated; a malformed coordinate is not a fix.
4. **Cold-boot precise time without trust.** The snapshot encodes the device's own clock trust
   (`rctx_clock_ok`) and the real segment start (`rctx_seg_ms`); a precise start is written only when the
   clock is anchored, otherwise it is omitted, never substituted from the last sync time.

The single payload budget set is now documented consistently (240 BLE / 512 queue / 480 HTTP) in
`docs/PHONE_LINK_PROTOCOL.md`.

## Gauntlet fix pass 2 (harsh-critic FAIL on `ebdea97`)

The round-1 fix moved the fresh-fix await onto the recording and handshake critical paths. Each finding is
fixed and covered by a JVM/firmware test that fails without the fix:

1. **Recording start blocked up to 8 s on a fix.** `PhoneRecorder.start` now snapshots the context from the
   CACHE only (`snapshotStartContext`, no `requestFreshFix` call), opens capture, and only then refreshes the
   fix on the engine scope for the NEXT recording. Cancellation propagates.
2. **BLE handshake held the link for a fix.** `sendContextOverBle` sends the cached context immediately and
   refreshes independently afterwards, so pairing (before the token fetch) and every reconnect do not wait on
   location. The Wi-Fi path already used the cached fix.
3. **Background geocode was a blind full-note overwrite / could resurrect a delete.**
   `NotesRepositoryImpl.applyNearbyAddress` re-reads the CURRENT note under the existing mutex, refuses when
   the note is gone or its frozen fix changed, and merges only the address fields. The network lookup runs
   outside the lock.
4. **Segment-key precedence was order-dependent.** `parseMeta` prefers `rctx_seg_ms` over legacy
   `rctx_seg_unix` regardless of order; `appendNoteMetaBlock` strips prior `rctx_` lines so repeats never
   duplicate keys.
5. **4 dp quantization vs accuracy claim.** The compact wire raises `accuracyMeters` to at least the rounding
   error and flags `approximate`; the note screen shows 4 dp and labels an approximate fix's distance.
6. **`rctx_time_ok` vs `rctx_clock_ok`.** Documented: phone clock claim vs device clock trust.

## Not yet proven

No physical-device proof is claimed. The board/Android association, real reverse-geocode, real
clock/sleep/reboot behaviour and the phone permission flows remain required hardware gates (see
`docs/handoffs/recording-context.md`).

## Incidental same-fixes included for compilation

Two base-branch failures unrelated to this feature blocked isolated validation and are fixed here so the
branch compiles. They are recorded for lead deduplication; the review builder owns them:
- `NoteBuddyCore.kt`: `Context` shadowed `app.notebuddy.core.speaker.SpeakerLibrary` -> import + short name.
- `CorrectionMemory.kt`: cross-module smart cast on `transcript.review` -> bind `val review` then dereference.
