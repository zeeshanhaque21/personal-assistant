#!/usr/bin/env bash
# Runs the debug PipelineProbeService for one WAV from a normal app process, under the pixel lock, and captures
# the delegation logcat line plus /proc/<pid>/cgroup. Usage: run_probe.sh <wav-name> [tag]
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"

WAV="$1"
TAG="${2:-$WAV}"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_probe/$TAG"
mkdir -p "$OUT"

sh() { "$ADB" -s "$SERIAL" shell "$@"; }

sh "am force-stop $PKG"
"$ADB" -s "$SERIAL" logcat -c 2>/dev/null || true
sh "rm -f $EXT/$WAV.json $EXT/$WAV.log $EXT/$WAV.txt $EXT/$WAV.rttm" 2>/dev/null || true

echo "=== starting probe for $WAV @ $(date +%T) ==="
sh "am start-foreground-service -n $SVC --es wav $WAV"

PID=""
for i in $(seq 1 30); do
  PID=$(sh "pidof $PKG" 2>/dev/null | tr -d '\r')
  [ -n "$PID" ] && break
  sleep 1
done
if [ -n "$PID" ]; then
  echo "pid=$PID"
  sh "cat /proc/$PID/cgroup" | tee "$OUT/cgroup.txt"
  sh "grep -i sherpa /proc/$PID/task/*/comm 2>/dev/null | head -8" | tee "$OUT/threads.txt"
else
  echo "no pid"
fi

for i in $(seq 1 900); do
  [ -n "$(sh "ls $EXT/$WAV.json" 2>/dev/null | grep json)" ] && { echo "json ready after ${i}s"; break; }
  sh "logcat -d -s NoteBuddyProbe" 2>/dev/null | grep -q "FAILED" && { echo "probe FAILED after ${i}s"; break; }
  sleep 1
done

sleep 2
echo "=== pulling outputs ==="
for f in "$WAV.json" "$WAV.txt" "$WAV.rttm" "$WAV.log"; do
  sh "ls $EXT/$f" 2>/dev/null | grep -q "$f" \
    && { "$ADB" -s "$SERIAL" pull "$EXT/$f" "$OUT/$f" >/dev/null 2>&1 && echo "pulled $f"; } \
    || echo "missing $f"
done

echo "=== NoteBuddyProbe / NoteBuddyDiar logcat ==="
"$ADB" -s "$SERIAL" logcat -d -s NoteBuddyProbe NoteBuddyDiar 2>/dev/null | tee "$OUT/logcat.txt" | tail -20

echo "=== delegation / OpenCL line ==="
"$ADB" -s "$SERIAL" logcat -d 2>/dev/null \
  | grep -iE 'Replacing .* node\(s\) with delegate|LITERT_CL|OpenCL|Failed to load OpenCL|Using OpenGL' \
  | tail -10 | tee "$OUT/delegation.txt"
