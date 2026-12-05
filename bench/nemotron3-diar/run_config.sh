#!/usr/bin/env bash
# Run one benchmark configuration on the phone under the shared phone lock.
# usage: run_config.sh <config-name> <selftest-json>
set -euo pipefail

NAME="$1"
REQUEST="$2"
S="${ANDROID_SERIAL:?Set ANDROID_SERIAL to the phone adb serial}"
PKG=com.nemotron3diar
ROOT=/Users/zeeshanhaque/Projects/ai-tools/personal-assistant/bench/nemotron3-diar
LOGS="$ROOT/logs"
mkdir -p "$LOGS"

# stage the request as a local file so no shell layer can mangle the JSON
TMPREQ=$(mktemp -t n3dreq.XXXXXX.json)
printf '%s' "$REQUEST" > "$TMPREQ"

adb -s "$S" logcat -c
adb -s "$S" shell am force-stop "$PKG"
adb -s "$S" push "$TMPREQ" /data/local/tmp/n3d_selftest.json >/dev/null
adb -s "$S" shell "run-as $PKG sh -c 'cp /data/local/tmp/n3d_selftest.json files/selftest.json; rm -f files/selftest.done'"
adb -s "$S" shell rm /data/local/tmp/n3d_selftest.json
rm -f "$TMPREQ"

# clear previous external output for this run
adb -s "$S" shell "rm -rf /sdcard/Android/data/$PKG/files/n3d"

adb -s "$S" shell am start -n "$PKG/.MainActivity" >/dev/null

# sanity: the request round-tripped byte for byte
GOT=$(adb -s "$S" shell "run-as $PKG cat files/selftest.json")
if [ "$GOT" != "$REQUEST" ]; then echo "REQUEST MISMATCH"; echo "sent: $REQUEST"; echo "got : $GOT"; echo "RESULT=2"; exit 2; fi

# wait for DONE or FAILED in status.txt; hard-stop after 3 min of no progress
DONE=0
noprog=0
last=""
for i in $(seq 1 240); do
  sleep 5
  ST=$(adb -s "$S" shell "cat /sdcard/Android/data/$PKG/files/n3d/*/status.txt 2>/dev/null | tail -3" || true)
  if echo "$ST" | grep -q "DONE"; then DONE=1; break; fi
  if echo "$ST" | grep -qE "ABORTED|FAILED"; then DONE=2; break; fi
  if adb -s "$S" logcat -d -s N3D:* 2>/dev/null | grep -q "self-test aborted"; then DONE=2; break; fi
  if [ "$ST" = "$last" ]; then noprog=$((noprog+1)); else noprog=0; last="$ST"; fi
  if [ "$noprog" -ge 36 ]; then echo "NO PROGRESS 3 min"; DONE=3; break; fi
done

# capture the delegation line(s) from logcat
adb -s "$S" logcat -d > "$LOGS/$NAME.logcat.txt" 2>/dev/null || true
grep -iE "Replacing [0-9]+ out of|ops are delegated|ML Drift|LITERT_CL" "$LOGS/$NAME.logcat.txt" > "$LOGS/$NAME.delegate.txt" 2>/dev/null || true

# pull the whole n3d tree
rm -rf "$LOGS/$NAME.out"
mkdir -p "$LOGS/$NAME.out"
adb -s "$S" pull "/sdcard/Android/data/$PKG/files/n3d/." "$LOGS/$NAME.out/" >/dev/null 2>&1 || true

echo "RESULT=$DONE"
find "$LOGS/$NAME.out" -name status.txt -exec cat {} \; 2>/dev/null | tail -5
