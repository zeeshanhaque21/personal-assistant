#!/usr/bin/env bash
# P0 streaming-diarization measurement suite. Takes .locks/note10, installs the fresh APK, runs one phase,
# scores DER for each run, and releases the lock.
#
#   ./run_phase.sh 1     # load baseline + stream 5/30/60 min + 900 s parity on conv_030_a   (~12 min)
#   ./run_phase.sh 2     # stream conv_180_a only (exempt: single stream run, agent stays idle)  (~15 min)
set -euo pipefail
cd "$(dirname "$0")"
ROOT=/Users/zeeshanhaque/Projects/ai-tools/personal-assistant
DEV="${DEV:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
LOCK="$ROOT/.locks/note10"
PHASE="${1:?phase}"
export PATH="$PATH:$HOME/Library/Android/sdk/platform-tools"

adb_() { adb -s "$DEV" "$@"; }
temp() { adb_ shell dumpsys battery | awk '/temperature/{printf "%.1f", $2/10}'; }

# --- take the lock atomically (mkdir), waiting for whoever holds it now -------------------------
acquired=0
for _ in $(seq 1 240); do
  if mkdir "$LOCK" 2>/dev/null; then acquired=1; break; fi
  sleep 10
done
if [ "$acquired" != 1 ]; then echo "LOCK STILL HELD by $(cat "$LOCK/owner" 2>/dev/null)"; exit 3; fi
echo "DiarStreamMeasure p0-diar-measure phase$PHASE $(date +%s) $$" >"$LOCK/owner"
trap 'rm -rf "$LOCK"; echo "=== lock released $(date +%T) ==="' EXIT
echo "=== lock taken $(date +%T) phase=$PHASE ==="

# --- install the fresh APK (adb install -r preserves filesDir) -----------------------------------
adb_ install -r "$ROOT/app/android/app/build/outputs/apk/live/debug/app-live-debug.apk" 2>&1 | tail -1

# --- best-effort cooldown: memory/parity may run hot, only RTF needs < 40 C ------------------------
for _ in $(seq 1 6); do
  t=$(temp); echo "cooldown temp=${t}C"
  awk -v t="$t" 'BEGIN{exit !(t < 39.5)}' && break || true
  sleep 30
done
echo "=== start temp=$(temp)C ==="

run() { echo "--- $(date +%T) mode=$1 file=$2 max=$3 ---"; ./measure.sh "$1" "$2" "${3:-0}" || echo "RUN FAILED: $1 $2"; }

if [ "$PHASE" = "1" ]; then
  run load   conv_005_a 0
  run stream conv_005_a 0
  run stream conv_030_a 0
  run stream conv_060_a 0
  run both   conv_030_a 900
else
  run stream conv_180_a 0
fi

echo "=== DER ==="
PY="$ROOT/bench/audio_synth/.venv/bin/python3"
for f in data/diarstream-conv_005_a-stream.json data/diarstream-conv_030_a-stream.json \
         data/diarstream-conv_060_a-stream.json data/diarstream-conv_180_a-stream.json \
         data/diarstream-conv_030_a-both.json; do
  [ -f "$f" ] || continue
  n=$(basename "$f"); n=${n#diarstream-}; n=${n%.json}; n=${n%-stream}; n=${n%-both}
  echo "-- $n"
  "$PY" score_stream.py "$n" "$f" 2>&1 | grep -vE "UserWarning|warnings.warn" | tail -6 || true
done

adb_ shell dumpsys battery reset >/dev/null 2>&1 || true
echo "=== phase$PHASE done $(date +%T) temp=$(temp)C ==="
