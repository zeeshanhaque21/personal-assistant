#!/usr/bin/env bash
# Correctness (untimed) on the Note 10+: run the probe for the 30 s clip (GPU FP32, calibrated) and the 5-minute
# chunked note, pull outputs, and print the logits + timings. Scoring is done separately on the Mac.
set -uo pipefail
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
export ANDROID_HOME=$HOME/Library/Android/sdk
ADB="$ANDROID_HOME/platform-tools/adb"
N='RF8MA3AWAGZ'
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"
OUT=app/android/core/bench/app-pipeline/latest_note10/correctness
mkdir -p "$OUT"

run_one() {
  local wav="$1"
  echo "=== $wav @ $(date +%T) battery=$("$ADB" -s "$N" shell 'dumpsys battery | grep -m1 level' | tr -d '\r') ==="
  "$ADB" -s "$N" shell "am force-stop $PKG"
  sleep 1
  "$ADB" -s "$N" shell "rm -f $EXT/$wav.json $EXT/$wav.txt $EXT/$wav.rttm"
  "$ADB" -s "$N" logcat -c
  "$ADB" -s "$N" shell "am start -W -n $PKG/.MainActivity" >/dev/null 2>&1
  sleep 2
  "$ADB" -s "$N" shell "am start-foreground-service -n $SVC --es wav $wav" >/dev/null 2>&1
  for i in $(seq 1 400); do
    "$ADB" -s "$N" shell "ls $EXT/$wav.json" 2>/dev/null | grep -q json && { echo "  json ready at ${i}s"; break; }
    sleep 1
  done
  sleep 1
  "$ADB" -s "$N" logcat -d -s NoteBuddyProbe 2>/dev/null | grep "$wav:" | sed 's/^/  /'
  for f in json txt rttm; do
    "$ADB" -s "$N" pull "$EXT/$wav.$f" "$OUT/$wav.$f" >/dev/null 2>&1 && echo "  pulled $wav.$f"
  done
}

run_one pyannote_sample
run_one five_minute
echo "=== done @ $(date +%T) ==="
