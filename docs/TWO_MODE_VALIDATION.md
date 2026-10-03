# Two-mode implementation validation

Implementation: [PR #12](https://github.com/zeeshanhaque21/personal-assistant/pull/12), tracking [issue #11](https://github.com/zeeshanhaque21/personal-assistant/issues/11).
The firmware import is already merged through PR #10.
This report records software validation on 2026-10-01, not hardware acceptance or measured battery savings.

## Implemented

- Device-owned, NVS-persisted always-on/standby mode, selected through device confirmation or authenticated BLE.
- Independent I2S producer with a cooperative application-owned consumer, completed-note indexing and capture drain during HTTP streams.
- Mode commands and REC confirmation serviced during completed-file streams; other BLE operations return busy rather than mutating that transport.
- 80 MHz capture, a yielding control tick, silence suppression, idle display-rail shutdown and restoration of the panel base image before redraw.
- Capture-stop and ring-overrun status surfaced to Android rather than claiming every recording is clean.
- Existing standby RTC state, bounded discovery, 5/10/20/40-minute waits, five-failure exhaustion and retained waiting-note image.
- Private, session-credential WPA2 device AP, authenticated HTTP, progress-based inactivity expiry and explicit session completion.
- Android network-bound device HTTP sockets/DNS, with no process-wide internet rebinding, and deterministic network/GATT cleanup.
- Verified, fsynced WAV publication and local receipt before ACK; failed ACK retry without duplicate audio or notes; remote deletion only after ACK.
- Confirmed Android mode controls, expected standby disconnection, API-specific Wi-Fi permissions and intervention notifications.
- Legacy LAN/phone-hotspot transfer retained when the device lacks the AP capability.

## Passing checks

| Check | Evidence |
|---|---|
| Production firmware compile | ESP32 core 3.2.0, NimBLE 2.5.1, OPI PSRAM, custom partition map; application image 1,814,704 bytes, reported static RAM 99,976 bytes. |
| Firmware host checks | Sync policy/mode parser, segmenter, note numbering, WAV headers and meter steps pass with warnings treated as errors. |
| Software transfer smoke | Real HTTP test peer and production `DeviceHttp`/`receiveCompletedNotes`: verified WAV, failed local persistence, failed remote ACK, recreated receipt ledger, one download/note, ACK repair and ACK-before-delete ordering. |
| Resume validation | Wrong Content-Range rejected without appending; correct resume reproduces the original WAV exactly. |
| Mode store checks | Confirmed mode survives identity refresh, clears on a different pairing, and missing/unknown mode does not become an optimistic selection. |
| Android JVM suite | 139 tests, zero failures, two optional real-model probes skipped because `NOTEBUDDY_LLM_PROBE_DIR` was not supplied. |
| Android builds | `:app:assembleLiveDebug` and `:app:assembleDemoDebug` pass; neither build was installed on a physical phone during this continuation. |
| Android lint | Standalone `:app:lintLiveDebug --max-workers=1 --no-parallel` passes without disabling checks. |
| Firmware screen smoke | Real drawing code renders the listening screen; simulated display rail sleeps and wakes; rendered image visually inspected for clipping. |

An earlier combined build/lint invocation hit a lint `ZipException: zip END header not found` in its API detector.
All 106 project JAR archives were valid when inspected afterward, and standalone serialized lint passed.
The cause of that transient failure is unproven; this is not evidence that a particular dependency or Gradle race was fixed.
Dependency-update and other non-failing lint advisories are not a reason to upgrade the stack in this feature.

## Firmware UI evidence

This is a host rendering of the actual firmware drawing code, not a photograph of the board.

![Always-on listening screen](evidence/two-mode/firmware-always-on.png)

## Reproduction commands

Run Android builds/tests first, then lint as a separate invocation.

```sh
cd app/android
export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug :app:assembleDemoDebug
./gradlew :app:lintLiveDebug --max-workers=1 --no-parallel
```

Run firmware commands from the project root.

```sh
arduino-cli compile \
  --fqbn 'esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M' \
  --build-property "build.custom_partitions=$PWD/firmware/note-buddy/note_buddy/partitions.csv" \
  --build-path build/two-mode-stack firmware/note-buddy/note_buddy
c++ -std=c++17 -Wall -Wextra -Werror \
  firmware/note-buddy/tools/sync_policy_test.cpp -o build/two-mode-sync-policy-test
build/two-mode-sync-policy-test
SCREEN_SIM_ONLY=52-alwayson-listening \
  bash firmware/note-buddy/tools/screen-sim/render.sh build/two-mode-screen-smoke
```

## Required hardware acceptance

No ESP32 USB serial port was detected during this continuation; flashing was not possible.
No new firmware release was published, no physical phone was updated, and no endurance or battery run was started.
PR #12 stays draft and issue #11 stays open.

1. Reconnect the board and verify its identity before flashing the production image.
2. On an approved phone, back up the existing app data and install only the live build in place.
3. Validate one real speech recording end to end: closed WAV on SD, Android AP approval/join, exact downloaded audio, durable note/receipt, ACK and AP/network release.
4. Validate mode changes from both device buttons and Android, across reboot and active capture, with no truncated take.
5. Inspect display wake after rail shutdown on the actual panel; the simulator cannot prove controller timing or ghosting.
6. Exercise control latency and audio continuity during slow/large downloads, storage stalls and transfer interruption; inspect dropped-chunk counters and the recorded audio.
7. With the battery connected and USB detached, exercise standby sleep, timer wake, partial ACK, failed association, all retry waits, fifth-failure exhaustion and manual reset of the budget.
8. Measure radio/display/audio shutdown and the complete board's battery-side draw before reporting savings or battery life.

Always-on production stops advertising between coordination windows but does not repeatedly deinitialize/reinitialize NimBLE.
The previous repeated-teardown crash is not established as fixed, and BLE-controller idle consumption still needs measurement.
