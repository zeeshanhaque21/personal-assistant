#!/usr/bin/env bash
# Flash the last Note Buddy build to the board.
#
# Usage: tools/fw-flash.sh
#
# Auto-detects the /dev/cu.usbmodem* port and uploads from the build dir
# produced by tools/fw-build.sh. Success = "Hash of data verified" per region.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="${FW_BUILD_DIR:-$REPO/firmware-logs/build}"
FQBN="esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M"

PORT="$(ls /dev/cu.usbmodem* 2>/dev/null | head -1 || true)"
if [ -z "$PORT" ]; then
  echo "ERROR: no /dev/cu.usbmodem* port found" >&2
  exit 1
fi
echo "Using port: $PORT"

# esptool's default --after hard_reset pulses RTS, which on this board leaves
# the chip in ROM download mode (rst:0x15 USB_UART_CHIP_RESET) because the
# battery keeps it powered - unplugging USB does not reset it either.  It then
# sits silent and never runs the app.  --after watchdog-reset reboots into the
# application normally.  Override the upload recipe's pattern_args to pass it.
UPLOAD_PATTERN_ARGS='--chip {build.mcu} --port "{serial.port}" --baud {upload.speed} {upload.flags} --before default_reset --after watchdog-reset write_flash {upload.erase_cmd} -z --flash_mode keep --flash_freq keep --flash_size keep {build.bootloader_addr} "{build.path}/{build.project_name}.bootloader.bin" 0x8000 "{build.path}/{build.project_name}.partitions.bin" 0xe000 "{runtime.platform.path}/tools/partitions/boot_app0.bin" 0x10000 "{build.path}/{build.project_name}.bin" {upload.extra_flags}'

exec arduino-cli upload \
  --fqbn "$FQBN" \
  --port "$PORT" \
  --input-dir "$BUILD_DIR" \
  --upload-property "tools.esptool_py.upload.pattern_args=$UPLOAD_PATTERN_ARGS" \
  "$REPO/firmware/note-buddy/note_buddy"
