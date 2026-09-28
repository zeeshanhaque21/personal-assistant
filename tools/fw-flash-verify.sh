#!/usr/bin/env bash
# Flash the current firmware and prove the board came up the way it should.
#
# One command because both halves fail together: a board that deep-sleeps and cuts
# its USB (see docs/HARDWARE.md) looks identical to a board with a dead host USB
# stack, and the only way to tell them apart is to see the console.
#
# Run this with the board awake. If "Waiting for the port" expires, press PWR on
# the board and, if that is not enough, unplug and replug the USB cable.
#
#   tools/fw-flash-verify.sh
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FW_DIR="$REPO/firmware/note-buddy"
FQBN="esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M"
BUILD_DIR="${FW_BUILD_DIR:-/tmp/fw-verify}"
PORT="$(ls /dev/cu.usbmodem* 2>/dev/null | head -1 || true)"
LOG="$REPO/firmware-logs/boot-verify.log"

[ -n "$PORT" ] || { echo "no /dev/cu.usbmodem* port; plug the board in" >&2; exit 1; }
echo "port: $PORT"

echo "=== building ==="
arduino-cli compile -b "$FQBN" --build-path "$BUILD_DIR" "$FW_DIR/note_buddy" >/dev/null

echo "=== flashing ==="
FW_BUILD_DIR="$BUILD_DIR" "$REPO/tools/fw-flash.sh" 2>&1 | tail -3

echo "=== reading the console (18 s) ==="
# The board is already booting by the time the flash's reset lands, so reset again
# to catch the whole startup: settings migration, SD scan, BLE, mDNS.
sleep 1
"/usr/bin/python3" "$REPO/tools/serial_tail.py" 18 < /dev/null > "$LOG" 2>&1 || true
tail -40 "$LOG"

echo "=== verdict ==="
# Each line the boot should contain. A missing one is a real problem, not noise.
for want in \
  'migrated [1-9][0-9]* key' \
  'Note Buddy' \
  '\[SD\] [0-9]* notes' \
  'BLE up' \
  'notebuddy'
do
  if grep -qE "$want" "$LOG"; then
    echo "  ok      $want"
  else
    echo "  MISSING $want"
  fi
done
grep -qE 'migrated [1-9][0-9]* key' "$LOG" \
  || echo "  note: 0 keys migrated means either the old namespace was already gone, or the settings were lost"
echo "log: $LOG"
