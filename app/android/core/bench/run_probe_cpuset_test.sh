#!/usr/bin/env bash
# Diagnostic: run the probe, and mid-run move its tasks from the `foreground` cpuset (0-5) into `top-app` (0-7)
# to confirm the STT gap is the cpuset cap and not the code. Writes both the moved and unmoved decode times.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_probe/cpuset_test"
mkdir -p "$OUT"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
sh() { "$ADB" -s "$SERIAL" shell "$@"; }

run() {
  local label="$1" move="$2"
  sh "am force-stop $PKG"
  "$ADB" -s "$SERIAL" logcat -c 2>/dev/null || true
  sh "rm -f /sdcard/Android/data/$PKG/files/probe/pyannote_sample.json"
  sh "am start-foreground-service -n $SVC --es wav pyannote_sample"
  local pid=""
  for i in $(seq 1 30); do pid=$(sh "pidof $PKG" 2>/dev/null | tr -d '\r'); [ -n "$pid" ] && break; sleep 1; done
  echo "[$label] pid=$pid cgroup=$(sh "cat /proc/$pid/cgroup" | tr '\n' ' ')"
  if [ "$move" = "move" ]; then
    # Move every task of the process into top-app (0-7) right away, before STT starts decoding.
    sh "for t in /proc/$pid/task/*; do echo \$(basename \$t) > /dev/cpuset/top-app/tasks 2>/dev/null; done" 2>&1 | head -3
    sleep 1
    echo "[$label] allowed now: $(sh "cat /proc/$pid/status | grep Cpus_allowed_list")"
  fi
  for i in $(seq 1 120); do
    sh "ls /sdcard/Android/data/$PKG/files/probe/pyannote_sample.json" 2>/dev/null | grep -q json && break
    sleep 1
  done
  sh "cat /proc/$pid/status | grep Cpus_allowed_list"
  "$ADB" -s "$SERIAL" logcat -d -s NoteBuddyProbe 2>/dev/null | grep -E 'stt load|diar load|accel=' | tail -3
}

echo "########## baseline (foreground 0-5, no move) ##########"
run "baseline" "nomove" | tee "$OUT/baseline.txt"
echo
echo "########## moved to top-app (0-7) ##########"
run "moved" "move" | tee "$OUT/moved.txt"
