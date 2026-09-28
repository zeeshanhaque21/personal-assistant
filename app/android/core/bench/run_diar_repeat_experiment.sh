#!/usr/bin/env bash
# Root-cause experiment for the diarization "zero speakers" failures (orchestrator request).
#
# For each of gpu_fp16, gpu_fp32, cpu:
#   A) 10 fresh-process launches, 1 run each  -> isolates the first-run-after-compile hazard.
#   B) 10 back-to-back runs in one process    -> isolates per-pass drift within one compiled engine.
#
# Records per run: pass index, runs, speakers, maxProb, NaN, Inf. RTTMs are pulled so DER can be scored per pass.
# Usage: run_diar_repeat_experiment.sh
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL="${ANDROID_SERIAL:-RF8MA3AWAGZ}"
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_note10/repeat"
CONFIGS="${CONFIGS:-gpu_fp16 gpu_fp32 cpu}"
FRESH="${FRESH:-10}"
BACKTOBACK="${BACKTOBACK:-10}"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
sh() { "$ADB" -s "$SERIAL" shell "$@"; }

mkdir -p "$OUT"
WAKE() { sh "input keyevent KEYCODE_WAKEUP" >/dev/null 2>&1 || true; }

run_repeat() {
  # $1 = config, $2 = count, $3 = outfile, $4 = tag
  local cfg="$1" n="$2" out="$3" tag="$4"
  sh "am force-stop $PKG"
  sh "rm -f $EXT/repeat.log $EXT/repeat_${cfg}_pass*.rttm"
  WAKE
  sh "am start -W -n $PKG/.MainActivity" >/dev/null 2>&1
  sleep 2
  sh "am start-foreground-service -n $SVC --ei repeat $n --es diar_config $cfg" >/dev/null 2>&1
  for i in $(seq 1 300); do
    sh "ls $EXT/repeat.log" 2>/dev/null | grep -q log && break
    sleep 1
  done
  sleep 1
  sh "cat $EXT/repeat.log" > "$out" 2>/dev/null
  echo "--- $tag ($cfg, n=$n) ---"
  cat "$out"
  # Pull every pass RTTM for offline DER scoring.
  local d="$OUT/rttm_$tag"
  mkdir -p "$d"
  for p in $(seq 0 $((n-1))); do
    "$ADB" -s "$SERIAL" pull "$EXT/repeat_${cfg}_pass$p.rttm" "$d/pass$p.rttm" >/dev/null 2>&1
  done
}

for cfg in $CONFIGS; do
  echo
  echo "############ $cfg ############"
  echo "=== A) $FRESH fresh-process launches (1 run each) ==="
  : > "$OUT/fresh_$cfg.csv"
  for launch in $(seq 0 $((FRESH-1))); do
    run_repeat "$cfg" 1 "$OUT/_one.txt" "fresh_${cfg}_launch$launch"
    # The single data row is line 3 (after the two header lines); keep the data row.
    grep -E '^0,' "$OUT/_one.txt" | head -1 | sed "s/^0,/launch$launch,/" >> "$OUT/fresh_$cfg.csv"
  done
  echo "--- fresh_$cfg.csv ---"
  cat "$OUT/fresh_$cfg.csv"

  echo "=== B) $BACKTOBACK back-to-back runs in one process ==="
  run_repeat "$cfg" "$BACKTOBACK" "$OUT/backtoback_$cfg.csv" "backtoback_$cfg"
done

echo
echo "=== DONE @ $(date +%T) ==="
