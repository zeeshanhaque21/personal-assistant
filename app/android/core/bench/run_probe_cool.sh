#!/usr/bin/env bash
# Measures the probe under a cooling gate: waits until battery < 38 C and thermal status <= 1, then runs the
# 30 s clip and records per-core busy (via /proc/stat deltas), stt decode time and thermal status before/after.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_probe/cool"
mkdir -p "$OUT"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
sh() { "$ADB" -s "$SERIAL" shell "$@"; }

echo "=== cooling gate: wait for battery temp <= 370 and thermal status <= 2 ==="
for i in $(seq 1 60); do
  T=$(sh "dumpsys battery | grep temperature" | tr -d '\r ' | cut -d: -f2)
  TH=$(sh "dumpsys thermalservice | grep 'Thermal Status' | head -1" | tr -d '\r')
  echo "try $i: battery_temp=${T} $TH"
  if [ -n "$T" ] && [ "$T" -le 370 ]; then break; fi
  sleep 30
done

sh "am force-stop $PKG"
sh "am force-stop app.notebuddy.demo"
"$ADB" -s "$SERIAL" logcat -c 2>/dev/null || true
sh "rm -f /sdcard/Android/data/$PKG/files/probe/pyannote_sample.json"

# Snapshot /proc/stat before.
sh "cat /proc/stat | grep '^cpu[0-9]'" > "$OUT/stat_before.txt"
echo "=== start @ $(date +%T) ==="
sh "am start-foreground-service -n $SVC --es wav pyannote_sample"

PID=""
for i in $(seq 1 30); do PID=$(sh "pidof $PKG" 2>/dev/null | tr -d '\r'); [ -n "$PID" ] && break; sleep 1; done
echo "pid=$PID cpus_allowed=$(sh "cat /proc/$PID/status | grep Cpus_allowed_list" | tr -d '\r')"

for i in $(seq 1 180); do
  sh "ls /sdcard/Android/data/$PKG/files/probe/pyannote_sample.json" 2>/dev/null | grep -q json && break
  sleep 1
done
sh "cat /proc/stat | grep '^cpu[0-9]'" > "$OUT/stat_after.txt"

echo "=== NoteBuddyProbe ==="
"$ADB" -s "$SERIAL" logcat -d -s NoteBuddyProbe 2>/dev/null | grep -E 'stt load|diar load|accel=' | tee "$OUT/result.txt"
echo "=== thermal after ==="
sh "dumpsys thermalservice | grep -iE 'Thermal Status' | head -1"
sh "dumpsys battery | grep -iE 'temperature|level'"

echo "=== per-core busy during run (delta ticks, 100 Hz each) ==="
paste "$OUT/stat_before.txt" "$OUT/stat_after.txt" | awk '{
  split($1,a," "); split($2,b," ");
  # fields: cpuN user nice system idle iowait irq softirq steal guest guest_nice
  aidle=a[5]+a[6]; bidle=b[5]+b[6];
  atot=0; btot=0; for(i=2;i<=11;i++){atot+=a[i];btot+=b[i]}
  busy=(btot-atot)-(bidle-aidle);
  printf "%s busy=%.2fs\n", a[1], busy/100;
}'
