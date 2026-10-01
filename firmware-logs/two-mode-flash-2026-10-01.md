# Two-mode firmware flash

The production two-mode build flashed successfully on 2026-10-01.
This supersedes the earlier disconnected-board flashing blocker, not the remaining full-stack hardware acceptance gates.

- Source commit: `5eb54ead1c67457a1893b8f34f47824622404a10`.
- Verified USB identity and esptool MAC: `ac:27:6e:d1:ee:c8`.
- Port: `/dev/cu.usbmodem1101`.
- Chip: ESP32-S3-PICO-1, revision v0.2, embedded 8 MB flash and 8 MB PSRAM.
- Application: `build/two-mode-stack/note_buddy.ino.bin`, 1,814,704 bytes.
- Application SHA256: `0c5a80fd4b8bab2224eae966dffe5ca287ae621612971e6945e76e29457db2f4`.
- Upload exit: `0`; esptool verified hashes for bootloader, partition table, boot-app data and application, then reset the board.
- Post-flash serial output confirmed BLE startup, 22 pending notes and successful OTA boot self-test.

```text
[phone] BLE up, name=NoteBuddy-EEC8 passkey=000000
[phone] advertising (flags=0x01 pending=22)
[phone] wifi down (idle)
[phone] sync window ended, failures=1
[ota] self-test passed, app marked valid (err=0)
```

The pending count is a firmware observation, not verification of all 22 recordings' contents.
No Android installation, hotspot transfer, capture endurance or battery-powered acceptance run was performed in this retry.

```sh
arduino-cli upload \
  --fqbn 'esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M' \
  --port /dev/cu.usbmodem1101 \
  --input-dir build/two-mode-stack \
  firmware/note-buddy/note_buddy
```
