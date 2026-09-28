#!/usr/bin/env bash
# Streaming-diarization spike driver (P0). Runs the DiarStreamProbeService in the Note 10+'s :diarstream process,
# pulls the parity/memory JSON back and prints one row per run.
#
#   ./run_stream_spike.sh parity  conv_005_a           # both paths, compares per-frame logits and speaker runs
#   ./run_stream_spike.sh stream  conv_060_a           # streaming only, bounded memory (any duration)
#   ./run_stream_spike.sh offline conv_005_a           # whole-file only, for the memory contrast
#   ./run_stream_spike.sh all     conv_005_a conv_030_a conv_060_a conv_180_a
#
# The WAV is read from the app's files/probe/<name>.wav; use stage.sh to push one there first.
# Every run is a fresh process (force-stop before start) so VmHWM is the peak of that run alone.
set -euo pipefail
cd "$(dirname "$0")"
DEV="${DEV:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
EXT=/sdcard/Android/data/app.notebuddy/files/probe
OUT=data
mkdir -p "$OUT"

adb_() { adb -s "$DEV" "$@"; }

run_one() { # mode name [diar_config]
  local mode="$1" name="$2" cfg="${3:-}"
  local svcMode="$mode"
  [ "$mode" = "parity" ] && svcMode="both"
  adb_ shell am force-stop app.notebuddy
  adb_ shell "rm -f $EXT/diarstream-$name-$svcMode.json $EXT/diarstream-$name-$svcMode.log"
  adb_ logcat -c
  adb_ shell "am start-foreground-service -n app.notebuddy/app.notebuddy.core.probe.DiarStreamProbeService \
      --es wav $name --es mode $svcMode ${cfg:+--es diar_config $cfg}" >/dev/null
  # Wait for the service to stop itself (it calls stopSelf when the JSON is written).
  local i=0
  while [ "$i" -lt 3600 ]; do
    if adb_ shell "test -f $EXT/diarstream-$name-$svcMode.json" 2>/dev/null; then break; fi
    sleep 5
    i=$((i + 5))
  done
  adb_ pull "$EXT/diarstream-$name-$svcMode.json" "$OUT/diarstream-$name-$mode.json" >/dev/null
  adb_ pull "$EXT/diarstream-$name-$mode.log" "$OUT/" >/dev/null 2>&1 || true
  adb_ logcat -d -s NoteBuddyDiarStream:* >"$OUT/$name-$mode.logcat.txt" || true
  /usr/bin/python3 - "$OUT/diarstream-$name-$mode.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
p = d.get("parity") or {}
print(
    f"{d['name']:<12} {d['mode']:<8} {d['config']:<9} {d['wavSec']/60:6.1f}min "
    f"off={d['offlineMs']/1000:7.1f}s stream={d['streamMs']/1000:7.1f}s rtf={d['rtfStream']:5.3f} "
    f"steps={d['streamSteps']:>4} vmhwm={d['peakVmHwmKb']/1024:7.1f}MB pss={d['peakPssKb']/1024:6.1f}MB "
    f"heap={d['peakHeapKb']/1024:6.1f}MB win={d['peakWindowSamples']/16000:5.2f}s emb={d['peakEmbeds']} "
    + (f"parity frames={p.get('frames')} maxAbs={p.get('maxAbsDiff')} maxProb={p.get('maxProbDiff')} "
       f"runsEqual={p.get('runsEqual')}" if p else "parity=n/a")
)
PY
}

case "${1:-}" in
  parity|stream|offline) run_one "$1" "${2:?name}" "${3:-}" ;;
  all) shift; for n in "$@"; do run_one stream "$n"; done ;;
  *) echo "usage: $0 parity|stream|offline|all <name> [diar_config]" >&2; exit 2 ;;
esac
