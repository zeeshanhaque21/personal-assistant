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

Firmware host test:
```
c++ -std=c++11 -Wall -Wextra -Werror firmware/note-buddy/tools/recording_context_test.cpp -o build/recording-context-test && ./build/recording-context-test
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
Result: firmware compiles, android unit tests 152/0 failures, app assembles.

## Not yet proven

No physical-device proof is claimed. The board/Android association, real reverse-geocode, real
clock/sleep/reboot behaviour and the phone permission flows remain required hardware gates (see
`docs/handoffs/recording-context.md`).

## Incidental same-fixes included for compilation

Two base-branch failures unrelated to this feature blocked isolated validation and are fixed here so the
branch compiles. They are recorded for lead deduplication; the review builder owns them:
- `NoteBuddyCore.kt`: `Context` shadowed `app.notebuddy.core.speaker.SpeakerLibrary` -> import + short name.
- `CorrectionMemory.kt`: cross-module smart cast on `transcript.review` -> bind `val review` then dereference.
