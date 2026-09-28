#!/usr/bin/env bash
# Run the graph-B self-check inside the normal app process (app.notebuddy), where OpenCL is loadable, for one
# config or all configs, and print the logged logits statistics. This is the authoritative GPU comparison.
# Usage: run_selfcheck.sh [gpu_fp16|gpu_fp32|gpu_accum|cpu]   (no arg = all configs)
set -uo pipefail
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
export ANDROID_HOME=$HOME/Library/Android/sdk
ADB="$ANDROID_HOME/platform-tools/adb"
N='RF8MA3AWAGZ'
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"
CFG="${1:-}"
OUT=app/android/core/bench/app-pipeline/latest_note10/selfcheck_${CFG:-all}
mkdir -p "$OUT"

"$ADB" -s "$N" shell "am force-stop $PKG"
sleep 1
"$ADB" -s "$N" shell "rm -f $EXT/selfcheck.log"
"$ADB" -s "$N" shell "am start -W -n $PKG/.MainActivity" >/dev/null 2>&1
sleep 2
ARGS="--ez selfcheck true"
[ -n "$CFG" ] && ARGS="$ARGS --es diar_config $CFG"
echo "=== selfcheck ${CFG:-all} @ $(date +%T) ==="
"$ADB" -s "$N" shell "am start-foreground-service -n $SVC $ARGS" >/dev/null 2>&1
for i in $(seq 1 240); do
  "$ADB" -s "$N" shell "ls $EXT/selfcheck.log" 2>/dev/null | grep -q log && { echo "  log ready at ${i}s"; break; }
  sleep 1
done
"$ADB" -s "$N" pull "$EXT/selfcheck.log" "$OUT/selfcheck.log" >/dev/null 2>&1
echo "=== selfcheck.log ==="
cat "$OUT/selfcheck.log" 2>/dev/null
echo "=== GPU delegation lines ==="
"$ADB" -s "$N" logcat -d 2>/dev/null | grep -iE 'Replacing .* node\(s\) with delegate|Created OpenCL device|Loaded OpenCL' | tail -4
