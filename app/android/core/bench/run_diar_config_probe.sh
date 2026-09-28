#!/usr/bin/env bash
# Probe the 30 s sample once per diarization config and pull the JSON, so graph-B logits stats can be compared
# (GPU FP16 vs GPU FP32 vs GPU ACCUM vs CPU) on the same clip.
set -uo pipefail
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
export ANDROID_HOME=$HOME/Library/Android/sdk
ADB="$ANDROID_HOME/platform-tools/adb"
N='RF8MA3AWAGZ'
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"
OUTDIR=app/android/core/bench/app-pipeline/latest_note10/diar_configs
mkdir -p "$OUTDIR"

for CFG in gpu_fp16 gpu_fp32 gpu_accum cpu; do
  RNAME="cfg_${CFG}"
  echo "=== $CFG @ $(date +%T) ==="
  "$ADB" -s "$N" shell "am force-stop $PKG"
  sleep 1
  "$ADB" -s "$N" shell "rm -f $EXT/$RNAME.json $EXT/$RNAME.log"
  "$ADB" -s "$N" shell "am start -W -n $PKG/.MainActivity" >/dev/null 2>&1
  sleep 2
  # Copy the input under the run name so each config writes its own outputs.
  "$ADB" -s "$N" shell "run-as $PKG cp files/probe/pyannote_sample.wav files/probe/$RNAME.wav" 2>/dev/null
  "$ADB" -s "$N" shell "am start-foreground-service -n $SVC --es wav $RNAME --es config $CFG" >/dev/null 2>&1
  for i in $(seq 1 240); do
    "$ADB" -s "$N" shell "ls $EXT/$RNAME.json" 2>/dev/null | grep -q json && { echo "  json ready at ${i}s"; break; }
    sleep 1
  done
  "$ADB" -s "$N" pull "$EXT/$RNAME.json" "$OUTDIR/$RNAME.json" >/dev/null 2>&1 && echo "  pulled $RNAME.json"
  "$ADB" -s "$N" logcat -d -s NoteBuddyProbe 2>/dev/null | grep "$RNAME:" | tail -3 | sed 's/^/  /'
done
echo "=== done @ $(date +%T) ==="
