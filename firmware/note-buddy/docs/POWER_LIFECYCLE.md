# Two-mode power lifecycle

Tracked by [issue #7](https://github.com/zeeshanhaque21/note-buddy/issues/7).
The feature PR is based on the preserved `wip/firmware-optimization-base` checkpoint.

## Implemented

Always-on OFF keeps the normal two-minute UI inactivity timeout but replaces the five-minute post-recording awake hold with a 30-second phone discovery window.
A connected phone or active Wi-Fi session has a hard three-minute coordination/transfer deadline.
HTTP handlers finish before the sleep decision, and an active OTA upload or pending OTA boot verification prevents sleep.
USB power, explicit stay-awake, active recording and pairing still prevent ordinary deep sleep.

When unsent notes remain, the first failed check schedules a wake after five minutes.
Further failures schedule ten, twenty and forty minutes respectively.
The fifth failed check disables timer wakes and leaves button wake enabled.
The retry count and pending-note snapshot survive deep sleep in RTC memory.
Cold reset initializes a fresh retry budget, while every full boot reconciles the pending count against SD metadata.
An empty or exhausted timer wake skips display, audio, SD and radio initialization unless USB or OTA verification requires normal boot.

A newly saved note, a manual sync request or a durably accepted phone acknowledgement resets the failure count.
Partial acknowledgements retain the remaining pending count.
An acknowledgement whose transferred flag cannot be read back from SD returns HTTP 500 rather than falsely reporting success.
Recordings are not deleted by this lifecycle.

The final e-paper image shows the unsent count and next retry interval, or button-only wake when retries are exhausted.
A button wake after exhaustion offers sync rather than immediately recording.
The wake press itself is suppressed until release, so it cannot also accept that offer.
The display and audio rails are held off through deep sleep while the battery latch is held on.
NimBLE is not deinitialized at the sleep boundary, avoiding the repeated teardown failure exposed by the power sweep.

Always-on ON runs the existing capture/segmentation path at 80 MHz and restores the caller's CPU frequency on every exit.
It keeps the existing no-refresh capture loop rather than adding display activity during quiet periods.
Settings touch targets now match the rendered eight-row layout, including stay-awake.

## Transport boundary

The existing BLE-controlled Wi-Fi STA transfer protocol remains compatible with the current phone client.
It can join the configured home network and fall back to the phone hotspot.
The separately agreed device-hotspot transport still requires firmware protocol and Android-client work.
This power lifecycle does not silently substitute the existing phone-hotspot path for that requirement.

## Validation

Run the retry/deadline test:

```sh
c++ -std=c++11 -Wall -Wextra -Werror tools/sync_policy_test.cpp -o build/sync_policy_test
build/sync_policy_test
```

Render the actual drawing code:

```sh
bash tools/screen-sim/render.sh build/power-lifecycle-screens
```

Build the production firmware:

```sh
arduino-cli compile --fqbn 'esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M' --build-path build/power-lifecycle note_buddy
```

Both the initial production build and the final button/deadline refinement build passed.
The final image uses 1,807,746 bytes of flash and 99,736 bytes of static RAM.
It flashed successfully to the verified ESP32-S3 device, and the complete ten-second-per-step power-sweep regression passed with timer wake and zero dropped frames.
Host tests cover pending reconciliation, partial acknowledgement, backoff, exhaustion, reset, stalled sessions and elapsed-time wraparound.
The simulator rendered 54 screens; the notes-waiting and sync-offer screens were visually inspected.
The hardware record/sleep/timer-wake/phone-transfer/acknowledgement sample and battery-powered retry exhaustion are not yet established.
The inline USB power measurements and validated sweep remain available, but they are not proof of this new lifecycle.
The full-stack scope and remaining integration gaps are recorded in `docs/TWO_MODE_STACK.md`.
