#!/usr/bin/env bash
# Starts the probe and, while STT decodes, samples the app's per-thread CPU and the big-core frequencies so the
# slow-STT hypothesis (off-big-core placement / throttling) is evidence-based. Usage: run_probe_cpu_trace.sh <wav>
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_probe/cpu_trace"
mkdir -p "$OUT"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
sh() { "$ADB" -s "$SERIAL" shell "$@"; }

WAV="${1:-pyannote_sample}"
sh "am force-stop $PKG"
"$ADB" -s "$SERIAL" logcat -c 2>/dev/null || true
sh "rm -f /sdcard/Android/data/$PKG/files/probe/$WAV.json"
sh "am start-foreground-service -n $SVC --es wav $WAV"

PID=""
for i in $(seq 1 30); do PID=$(sh "pidof $PKG" 2>/dev/null | tr -d '\r'); [ -n "$PID" ] && break; sleep 1; done
echo "pid=$PID"
sh "cat /proc/$PID/status | grep -i cpus_allowed_list" | tee "$OUT/cpus_allowed.txt"

# Sample for ~14 s: per-thread CPU (top -H) and big-core frequencies.
: > "$OUT/threads_top.txt"; : > "$OUT/freqs.txt"; : > "$OUT/affinity.txt"
for i in $(seq 1 14); do
  {
    echo "--- t=$i ---"
    sh "top -H -n 1 -b -p $PID -o %CPU 2>/dev/null | head -20"
    sh "cat /sys/devices/system/cpu/cpu7/cpufreq/scaling_cur_freq /sys/devices/system/cpu/cpu6/cpufreq/scaling_cur_freq /sys/devices/system/cpu/cpu4/cpufreq/scaling_cur_freq /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq 2>/dev/null | tr '\n' ' '; echo"
    sh "for t in /proc/$PID/task/*; do echo \"\$(cat \$t/comm) \$(cat \$t/cpus_allowed_list 2>/dev/null)\"; done" | head -12
  } >> "$OUT/sample_$i.txt" 2>&1
  sleep 1
done
cat "$OUT"/sample_*.txt > "$OUT/trace.txt"
echo "=== trace written to $OUT/trace.txt ==="
sh "top -H -n 1 -b -p $PID -o %CPU 2>/dev/null | head -18"
