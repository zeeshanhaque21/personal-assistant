# Note Buddy firmware

ESP32-S3 firmware for the Note Buddy voice-recording pendant.
The device records audio to its SD card and sends completed recordings to the Android companion app over BLE-coordinated Wi-Fi transfers.
The phone handles transcription, speaker diarization and action suggestions locally.

This directory is part of the [personal-assistant repository](https://github.com/zeeshanhaque21/personal-assistant), alongside the [Android app](../../app/android/).
It is ordinary tracked source, not a separate repository or submodule.
Clone the parent repository and use its branches, issues and PRs for firmware changes.
The old firmware repository remains available for historical releases and issues.

## Hardware

- Waveshare ESP32-S3-ePaper-1.54 V2, with optional touch support on the Touch variant.
- ESP32-S3-PICO-1-N8R8: 8 MB flash and 8 MB OPI PSRAM.
- 200 x 200 e-paper display, ES7210 microphone input, ES8311 codec and SD card.
- Two hardware buttons and an optional 1S LiPo battery.

The older 4 MB flash / 2 MB PSRAM V1 board is not supported by this build configuration.
See the [hardware guide](../../docs/HARDWARE.md) for board details and the [enclosure files](../../hardware/enclosure/) for the printable case.

## Current behavior

- Manual recording with streamed WAV writes, pre-roll for always-on segments and boot-time header recovery.
- WAV audio: 16 kHz, mono, signed 16-bit PCM, stored under `/notes/` on the SD card.
- Encrypted BLE pairing, device status and authenticated transfer coordination with the phone.
- Private device-hotspot HTTP downloads, with existing LAN / phone-hotspot transport retained for compatibility.
- E-paper controls, notes/tags, settings, USB mass storage, captive portal and OTA updates.
- Optional legacy cloud transcription, AI enrichment and GitHub-vault sync through the portal.
  These need provider credentials and are separate from the phone's local processing path.

The BLE and HTTP contract is documented in [PHONE_LINK_PROTOCOL.md](../../docs/PHONE_LINK_PROTOCOL.md).
The device advertises as `NoteBuddy-XXXX` and stores runtime settings in the `notebuddy` NVS namespace.

### Recording and power modes

The agreed product modes are **Always-on recording** and **Low-power standby**.
The coordinated firmware and Android implementation is on PR #12; hardware acceptance remains pending.

Always-on currently uses speech segmentation to avoid writing silence and an 80 MHz capture clock with clock restoration on exit.
Continuous microphone capture cannot use ordinary deep sleep.
The I2S producer runs independently while the application owner drains audio, services controls and indexes completed notes.
Completed-file streams also drain capture and service mode changes on that same owner, avoiding concurrent SD metadata mutation.
The display image is retained while its controller rail is cut between idle refreshes; redraw restores both panel RAM planes.

Standby groundwork includes RTC-retained pending/retry state, bounded BLE discovery, 5/10/20/40-minute retry backoff and a five-failure ceiling.
Waiting-note and sync-offer screens retain useful state between wakes.
USB-connected development and explicit stay-awake suppress ordinary sleep.

The device owns a persisted always-on/standby setting, selectable by REC confirmation or an authenticated BLE command.
Android shows only device-confirmed mode changes and binds device-download HTTP traffic to the private AP network without rebinding the app's internet traffic.
Transfer cleanup releases the AP/network and BLE connection; durable local receipt survives a failed remote ACK and retries it without duplicate downloads.
Android can require a Wi-Fi association approval, so silent background joins are not guaranteed.
The real battery-powered record/sleep/wake/transfer/acknowledgement workflow and concurrent-capture endurance have not been validated for this implementation.
See [implementation validation](../../docs/TWO_MODE_VALIDATION.md) for the checks and remaining hardware gates.
See [the full-stack plan](docs/TWO_MODE_PLAN.md), [integration status](docs/TWO_MODE_STACK.md) and [validated power groundwork](docs/POWER_LIFECYCLE.md).
USB-input power measurements are whole-board observations, not verified battery-life estimates.

## Build

Run these commands from the `personal-assistant` project root.
Install `arduino-cli` first; on macOS, use `brew install arduino-cli`.

Configure the ESP32 core and libraries once:

```sh
arduino-cli config init
arduino-cli config add board_manager.additional_urls \
  https://raw.githubusercontent.com/espressif/arduino-esp32/gh-pages/package_esp32_index.json
arduino-cli core update-index
arduino-cli core install esp32:esp32@3.2.0
arduino-cli lib install \
  'ArduinoJson@7.3.1' \
  'NimBLE-Arduino@2.5.1' \
  'Adafruit GFX Library'
```

Compile with OPI PSRAM and the checked-in custom partitions:

```sh
arduino-cli compile \
  --fqbn 'esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M' \
  --build-property "build.custom_partitions=$PWD/firmware/note-buddy/note_buddy/partitions.csv" \
  --build-path build/firmware-monorepo \
  firmware/note-buddy/note_buddy
```

The custom partition table is required for the firmware's OTA slots.
Do not substitute the board's smaller default partition layout.
`secrets.h` contains placeholders only; provision actual credentials at runtime rather than committing them.

## Flash and updates

Find the serial port with `arduino-cli board list`.
Replace the example port below with the actual device port:

```sh
arduino-cli upload \
  --fqbn 'esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M' \
  --port /dev/cu.usbmodemXXXX \
  --input-dir build/firmware-monorepo \
  firmware/note-buddy/note_buddy
```

If the device is asleep or unreachable, hold REC/BOOT while connecting USB to enter the flashing path.
Flashing is a deliberate hardware operation; building does not flash the device.

The portal's `/ota` page supports a manual firmware upload.
Use the standard `note_buddy.ino.bin` application image, not an `.ota.bin`, merged image, bootloader or partition binary.
New builds check `zeeshanhaque21/personal-assistant` for GitHub releases.
Already flashed builds keep their previous OTA source until updated by USB or manual portal upload.
The repository migration does not publish a release or bump the firmware version.

## Pairing and daily use

Open pairing from the device controls and connect through the Android app's Device screen.
The phone supplies time and coordinates downloads of completed recordings.
It can process those recordings after the device's transfer session ends.

For Wi-Fi provisioning or legacy cloud/vault features, use the captive portal.
On a fresh device without saved Wi-Fi, look for `NoteBuddy-Setup`.
Cloud API keys and a GitHub token are not requirements for the phone's local speech-processing pipeline.

USB Drive exposes the SD card as mass storage.
Safely eject it on the host before exiting that mode on the device.
Do not access the card concurrently through firmware and the host.
Factory reset and note deletion are destructive; back up recordings before using them.

## Tests and diagnostics

The firmware workflows are in the parent repository's root `.github/workflows/` directory.
They run from `firmware/note-buddy` and publish the standard application binary as a build artifact.
Manual release builds use the same PSRAM and NimBLE configuration.

Run a representative host policy check from the project root:

```sh
mkdir -p build
c++ -std=c++11 -Wall -Wextra -Werror \
  firmware/note-buddy/tools/sync_policy_test.cpp \
  -o build/sync-policy-test
./build/sync-policy-test
```

Additional checks in `tools/` cover segmentation, WAV headers, note numbering and meter repaint behavior.
The screen simulator's entry point is [tools/screen-sim/render.sh](tools/screen-sim/render.sh).
The opt-in [power sweep](tools/POWER_SWEEP.md) is a diagnostic, not proof that normal standby and phone transfer work end to end.
Validate one complete real workflow before long recordings or repeated battery-cycle tests.

## Licence and credits

Firmware is licensed under [MIT](LICENSE).
It descends from Forrest Note and the original [Pala Note](https://ko-fi.com/s/674a1a82e0), which provided the hardware bring-up, recording engine, audio/display drivers and device UI.
The virtual-pet module derives from [pala-nekogotchi](https://github.com/defcon1702/pala-nekogotchi) by defcon1702.
Those upstream contributions and their notices remain preserved in the source.

See [FIRMWARE_IMPORT.md](../../docs/FIRMWARE_IMPORT.md) for repository ownership, preserved history and migration details.
