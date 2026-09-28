#!/usr/bin/env bash
# P0 streaming-diarization measurement suite, phase 1 (fits the 20 min note10 lock).
# Takes .locks/note10 itself, installs the fresh APK, then runs: load baseline, stream at 5/30/60 min,
# and a 900 s parity on conv_030_a. Scores each run's DER. Prints one summary block.
set -euo pipefail
cd "$(dirname "$0")"
ROOT=/Users/zeeshanhaque/Projects/ai-tools/personal-assistant
DEV="${DEV:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
LOCK="$ROOT/.locks/note10"
export PATH="$PATH:$HOME/Library/Android/sdk/platform-tools"

adb_() { adb -s "$DEV" "$@"; }
temp() { adb_ shell dumpsys battery | awk '/temperature/{printf "%.1f", $2/10}'; }

# --- wait for the lock, then take it ------------------------------------------------------------
for _ in $(seq 1 180); do [ -d "$LOCK" ] || break; sleep 10; done
if [ -d "$LOCK" ]; then echo "LOCK STILL HELD by $(cat "$LOCK/owner" 2>/dev/null)"; exit 3; fi
mkdir "$LOCK"
echo "DiarStreamMeasure p0-diar-measure $(date +%s) $$" >"$LOCK/owner"
trap 'rm -rf "$LOCK"' EXIT
echo "=== lock taken $(date +%T) ==="

# --- install the fresh APK ----------------------------------------------------------------------
adb_ install -r "$ROOT/app/android/app/build/outputs/apk/live/debug/app-live-debug.apk" 2>&1 | tail -1

# --- cool down: RTF is only meaningful below 40 C ------------------------------------------------
adb_ shell dumpsys battery unplug >/dev/null 2>&1 || true
for _ in $(seq 1 60); do
  t=$(temp)
  echo "cooldown temp=${t}C"
  awk -v t="$t" 'BEGIN{exit !(t < 39.5)}' && break
  sleep 30
done
echo "=== start temp=$(temp)C ==="

# --- runs ---------------------------------------------------------------------------------------
run() { # mode name maxsec
  echo "--- $(date +%T) $1 $2 max=$3 ---"
  ./measure.sh "$1" "$2" "${3:-0}" || echo "RUN FAILED: $1 $2"
}
run load   conv_005_a 0
run stream conv_005_a 0
run stream conv_030_a 0
run stream conv_060_a 0
run both   conv_030_a 900

echo "=== DER ==="
PY="$ROOT/bench/audio_synth/.venv/bin/python3"
for f in data/diarstream-conv_005_a-stream.json data/diarstream-conv_030_a-stream.json \
         data/diarstream-conv_060_a-stream.json data/diarstream-conv_030_a-both.json; do
  [ -f "$f" ] || continue
  n=$(basename "$f"); n=${n#diarstream-}; n=${n%.json}; n=${n%-stream}; n=${n%-both}
  echo "-- $n ($f)"
  "$PY" score_stream.py "$n" "$f" 2>&1 | grep -v UserWarning | grep -v "warnings.warn" | tail -6 || true
done

adb_ shell dumpsys battery reset >/dev/null 2>&1 || true
echo "=== phase1 done $(date +%T) temp=$(temp)C ==="
