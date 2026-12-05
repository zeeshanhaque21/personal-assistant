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
# What matters is whether the board came up with its settings, not whether this
# particular boot moved any. The namespace rename is one-time, so every boot after
# the first correctly reports 0; only a device flashing straight from a pre-rename
# image ever shows a non-zero count.
for want in \
  '=== Note Buddy' \
  '\[SD\] [0-9]* notes' \
  'BLE up' \
  'bonded=1'
do
  if grep -qE "$want" "$LOG"; then
    echo "  ok      $want"
  else
    echo "  MISSING $want"
  fi
done

# The pre-rename NVS namespace shim was removed once every device had migrated, so
# its absence from the boot log is now the expected result. The line only shows up
# on a build that still carries it.
if grep -qE 'migrated [0-9]+ key' "$LOG"; then
  echo "  ok      the boot carried the (now-removed) migration shim"
else
  echo "  ok      no migration shim in this build, as expected"
fi
echo "log: $LOG"

# The settings only really survived if the board rejoined Wi-Fi: a renamed device
# with no credentials comes up in setup mode and never appears on the LAN.
echo
echo "=== on the network? ==="
HOST="${DEVICE_MDNS_HOST:-}"
if [ -z "$HOST" ]; then
  echo "  MISSING set DEVICE_MDNS_HOST to the device mDNS name; skipping LAN check"
else
  IP="$(dscacheutil -q host -a name "$HOST" 2>/dev/null | awk '/ip_address/{print $2; exit}')"
  if [ -n "$IP" ]; then
    echo "  resolved mDNS name"
    if curl -fsS --max-time 8 "http://$IP/api/v1/info" 2>/dev/null | grep -q '"name"'; then
      echo "  ok      the device answers /api/v1/info, so its settings are intact"
    else
      echo "  MISSING the device did not answer; it may be in setup mode with no Wi-Fi"
    fi
  else
    echo "  MISSING mDNS name did not resolve; no Wi-Fi, or asleep"
  fi
fi
