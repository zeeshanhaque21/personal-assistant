#!/usr/bin/env bash
# Wait until the phone is cool (thermal status 0), then run one config.
# usage: cooldown_run.sh <config-name> <selftest-json>
set -euo pipefail
NAME="$1"; REQ="$2"
S="${ANDROID_SERIAL:?Set ANDROID_SERIAL to the phone adb serial}"
ROOT=/Users/zeeshanhaque/Projects/ai-tools/personal-assistant/bench/nemotron3-diar

echo "=== cool-down poll (max 10 min) ==="
COOL=0
for i in $(seq 1 30); do
  TS=$(adb -s "$S" shell "cat /sys/class/thermal/thermal_zone*/temp 2>/dev/null | sort -n | tail -1" 2>/dev/null || echo 0)
  ST=$(adb -s "$S" shell dumpsys thermalservice 2>/dev/null | grep -o "Thermal Status: [0-9]*" | head -1 || true)
  echo "poll $i: max_zone_temp_raw=$TS $ST"
  if echo "$ST" | grep -q "Thermal Status: 0"; then COOL=1; break; fi
  sleep 20
done
[ "$COOL" = 1 ] || echo "WARNING: phone never reached thermal status 0"

echo "=== run $NAME ==="
bash "$ROOT/run_config.sh" "$NAME" "$REQ"
