#!/usr/bin/env bash
# Case 1 (app open / top-app): launch MainActivity so the process is on screen, then start the probe service in
# the same process and record Cpus_allowed_list + timings. Usage: run_case_open.sh <wav> [tag]
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
sh() { "$ADB" -s "$SERIAL" shell "$@"; }

WAV="$1"; TAG="${2:-$WAV}"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_probe/case1_open/$TAG"
mkdir -p "$OUT"

sh "am force-stop $PKG"
sh "am force-stop app.notebuddy.demo"
"$ADB" -s "$SERIAL" logcat -c 2>/dev/null || true
sh "rm -f $EXT/$WAV.json $EXT/$WAV.log $EXT/$WAV.txt $EXT/$WAV.rttm"

echo "=== launch MainActivity (put app on screen) ==="
sh "am start -W -n $PKG/.MainActivity" | grep -E 'Status|TotalTime'
sleep 3

PID=$(sh "pidof $PKG" | tr -d '\r')
echo "pid=$PID cpuset=$(sh "cat /proc/$PID/cgroup" | grep cpuset | tr -d '\r')"
sh "cat /proc/$PID/status | grep Cpus_allowed_list" | tee "$OUT/cpus_allowed.txt"
sh "dumpsys activity activities | grep -m1 -i 'topResumedActivity\\|mResumedActivity'" | tee "$OUT/resumed.txt"

echo "=== start probe in same process @ $(date +%T) ==="
sh "am start-foreground-service -n $SVC --es wav $WAV"

for i in $(seq 1 300); do
  sh "ls $EXT/$WAV.json" 2>/dev/null | grep -q json && { echo "json ready after ${i}s"; break; }
  sleep 1
done
sleep 2

sh "cat /proc/$PID/cgroup | grep cpuset" | tee "$OUT/cgroup_after.txt"
for f in "$WAV.json" "$WAV.txt" "$WAV.rttm" "$WAV.log"; do
  sh "ls $EXT/$f" 2>/dev/null | grep -q "$f" && { "$ADB" -s "$SERIAL" pull "$EXT/$f" "$OUT/$f" >/dev/null 2>&1 && echo "pulled $f"; } || echo "missing $f"
done

echo "=== NoteBuddyProbe ==="
"$ADB" -s "$SERIAL" logcat -d -s NoteBuddyProbe NoteBuddyDiar 2>/dev/null | grep -E 'stt load|stt:|diar|accel=' | tee "$OUT/logcat.txt" | tail -8
echo "=== delegation ==="
"$ADB" -s "$SERIAL" logcat -d 2>/dev/null | grep -iE 'Replacing .* node\(s\) with delegate' | tail -3 | tee "$OUT/delegation.txt"
