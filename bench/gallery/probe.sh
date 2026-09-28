#!/usr/bin/env bash
# One clean probe: stream logcat (never `logcat -d`, which hangs on this device's
# wireless adb) while a deep-linked Agent Skills case runs, and dump the UI tree.
set -u
D="${1:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
OUT="${2:-bench/gallery/logs}"
SECS="${3:-150}"
mkdir -p "$OUT"

# NOTE: do not touch logd properties. `persist.log.semlevel` was tried at 0xFFFFFFFF and made
# no difference (Samsung's ewlogd already drops DEBUG from the buffers), and mutating persistent
# device state to chase a log level is not worth it. `setprop log.tag.<TAG> DEBUG` is also a
# no-op here. The capture path is therefore UI-based, not logcat-based.

adb -s "$D" logcat -c -b all >/dev/null 2>&1
adb -s "$D" shell "am force-stop com.google.ai.edge.gallery"
sleep 2

# stream in the background
adb -s "$D" logcat -b all -v threadtime > "$OUT/stream_raw.log" 2>&1 &
STREAM=$!

adb -s "$D" shell "am start -a android.intent.action.VIEW -d 'com.google.ai.edge.gallery://model/llm_agent_chat/Gemma-4-E4B-it?query=Please%20create%20a%20calendar%20event%20titled%20Budget%20Review%20tomorrow%20at%203pm'"

for i in $(seq 1 $((SECS / 30))); do
  sleep 30
  adb -s "$D" shell "uiautomator dump /sdcard/ui_$((i*30)).xml" >/dev/null 2>&1
  adb -s "$D" pull "/sdcard/ui_$((i*30)).xml" "$OUT/ui_$((i*30)).xml" >/dev/null 2>&1
  adb -s "$D" shell "screencap -p /sdcard/s_$((i*30)).png" >/dev/null 2>&1
  adb -s "$D" pull "/sdcard/s_$((i*30)).png" "$OUT/s_$((i*30)).png" >/dev/null 2>&1
  N=$(grep -cE "AG[A-Za-z]+|Run intent|Loading skill" "$OUT/stream_raw.log" 2>/dev/null || echo 0)
  echo "t=$((i*30))s agent_lines=$N"
done

kill $STREAM 2>/dev/null
wait $STREAM 2>/dev/null
echo "=== stream lines: $(wc -l < "$OUT/stream_raw.log")"
echo "=== D/ lines: $(grep -cE ' D/' "$OUT/stream_raw.log")"
echo "=== agent lines ==="
grep -E "AG[A-Za-z]+|Run intent|Loading skill" "$OUT/stream_raw.log" | head -30
echo "=== intents fired (ActivityManager) ==="
grep -E "START u0|act=android.intent.action.(SEND|INSERT|SENDTO|VIEW)" "$OUT/stream_raw.log" | head -20
