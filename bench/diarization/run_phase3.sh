#!/usr/bin/env bash
# P0 phase 3: the two measurements left open by phases 1/2, after the tail-trim code fix.
#
#   ./run_phase3.sh
#
# 1. `both conv_030_a 900` - 15 min prefix parity, the case that crashed before the fix (DiarStreamSession.finish).
# 2. `stream conv_180_a`    - the 3 h endpoint of the memory table.
#
# One lock, ~40 min: the parity run is ~4 min and the 180 min stream is a single stream run with the agent idle,
# which the p0 rules exempt from the 20 min cap. The lock owner line records that exemption.
set -euo pipefail
cd "$(dirname "$0")"
ROOT=/Users/zeeshanhaque/Projects/ai-tools/personal-assistant
DEV="${DEV:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
LOCK="$ROOT/.locks/note10"
EXT=/sdcard/Android/data/app.notebuddy/files/probe
export PATH="$PATH:$HOME/Library/Android/sdk/platform-tools"

adb_() { adb -s "$DEV" "$@"; }
temp() { adb_ shell dumpsys battery | awk '/temperature/{printf "%.1f", $2/10}'; }
# AP (SoC) temperature: this is the sensor SDHMS kills on (48-58 C), not the battery temp.
ap_temp() { adb_ shell "dumpsys thermalservice | grep -m1 'mName=AP'" 2>/dev/null | sed -n 's/.*mValue=\([-0-9.]*\).*/\1/p'; }
# After any force-stop SDHMS may have parked a modal "Note Buddy closed" dialog. While it holds focus the app is not
# top-app, loses the big cores and the 60 s background-CPU rule kills every later run. Tap its OK button.
dismiss_sdhms() {
  local focus
  focus=$(adb_ shell "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r')
  case "$focus" in *sdhms*) echo "  sdhms dialog up -> dismissing"; adb_ shell input tap 359 859 >/dev/null 2>&1; sleep 2 ;; esac
}
# The app must own the focus; if sdhms does, the run is already poisoned.
assert_ready() {
  local focus cpus
  focus=$(adb_ shell "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r')
  echo "  focus=${focus##*u0 }"
  case "$focus" in *sdhms*) echo "  WARNING: sdhms focused - run would die at 60 s"; return 1 ;; esac
  return 0
}
# The device is PIN-locked, so the bouncer holds the resumed slot and the app lands in /abnormal (cores
# 0-3) instead of top-app (0-7). Wall times are then a little-core floor, not device throughput. Record
# which cpuset the process actually got, so no number is quoted as a throughput measurement by mistake.
assert_cpuset() {
  local pid cpus
  pid=$(adb_ shell pidof app.notebuddy 2>/dev/null | tr -d '\r' | awk '{print $1}')
  [ -n "$pid" ] || { echo "  cpuset: process not running yet"; return 0; }
  cpus=$(adb_ shell "grep Cpus_allowed_list /proc/$pid/status" 2>/dev/null | tr -d '\r' | awk '{print $2}')
  echo "  cpuset=$cpus (top-app is 0-7; 0-3 means little cores only = throughput floor, not RTF)"
}

acquired=0
for _ in $(seq 1 240); do
  if mkdir "$LOCK" 2>/dev/null; then acquired=1; break; fi
  sleep 10
done
if [ "$acquired" != 1 ]; then echo "LOCK STILL HELD by $(cat "$LOCK/owner" 2>/dev/null)"; exit 3; fi
echo "DiarStreamMeasure p0-diar-measure phase3 $(date +%s) $$ (parity + single 180min stream, exemption noted)" >"$LOCK/owner"
trap 'rm -rf "$LOCK"; echo "=== lock released $(date +%T) ==="' EXIT
echo "=== lock taken $(date +%T) phase=3 ==="

adb_ install -r "$ROOT/app/android/app/build/outputs/apk/live/debug/app-live-debug.apk" 2>&1 | tail -1
dismiss_sdhms

# Idempotent stage AFTER the install. The local repo is the source of truth: push only when the internal
# copy's size differs. (Requiring a pre-existing /sdcard copy is what broke the first phase-3 attempt -
# conv_030_a had only ever been staged internally.)
stage() {
  local n="$1" src want have
  src="$ROOT/bench/audio_synth/data/$n.wav"   # separate statement: $n is unset during the `local` line above
  want=$(stat -f %z "$src")
  have=$(adb_ shell "run-as app.notebuddy stat -c %s files/probe/$n.wav 2>/dev/null | tr -d '\r'" || echo "")
  if [ "$want" != "$have" ]; then
    echo "staging $n ($have -> $want)"
    adb_ push "$src" "$EXT/$n.wav" >/dev/null
    adb_ shell "run-as app.notebuddy cp $EXT/$n.wav files/probe/$n.wav"
    have=$(adb_ shell "run-as app.notebuddy stat -c %s files/probe/$n.wav | tr -d '\r'")
  fi
  echo "  $n internal=$have local=$want"
  [ "$want" = "$have" ] || { echo "STAGE FAILED $n"; return 1; }
}
stage conv_030_a
stage conv_180_a

for _ in $(seq 1 10); do
  t=$(temp); a=$(ap_temp); echo "cooldown battery=${t}C AP=${a}C"
  awk -v a="$a" -v t="$t" 'BEGIN{exit !(a < 45 && t < 39.5)}' && break || true
  sleep 30
done
echo "=== start battery=$(temp)C AP=$(ap_temp)C ==="

run() { echo "--- $(date +%T) mode=$1 file=$2 max=$3 ---"; dismiss_sdhms; assert_ready || true; ( sleep 25; assert_cpuset ) & ./measure.sh "$1" "$2" "${3:-0}" || echo "RUN FAILED: $1 $2"; }

# --- 1. the 15 min prefix parity on the 5-speaker clip --------------------------------------------
# conv_060_a, not conv_030_a: its 18.8% DER (7.2% confusion) is ambiguous between a streaming artefact
# and the model's own speaker limit. Bit-exact parity on this prefix proves the DER belongs to the model.
# max_sec=900 also reproduces the >=2-step tail, i.e. the exact crash the code fix addresses.
run both conv_060_a 900
echo "--- $(date +%T) parity result ---"
cat "$EXT/diarstream-conv_060_a-both.json" 2>/dev/null | tr -d '\r' | head -c 400 || true
echo
dismiss_sdhms
assert_ready || true

# --- 2. the 3 h endpoint --------------------------------------------------------------------------
run stream conv_180_a 0

echo "=== DER ==="
PY="$ROOT/bench/audio_synth/.venv/bin/python3"
for n in conv_060_a conv_180_a; do
  for m in both stream; do
    f="data/diarstream-$n-$m.json"
    [ -f "$f" ] || continue
    echo "-- $n ($m)"
    "$PY" score_stream.py "$n" "$f" 2>&1 | grep -vE "UserWarning|warnings.warn" | tail -6 || true
  done
done

adb_ shell dumpsys battery reset >/dev/null 2>&1 || true
echo "=== phase3 done $(date +%T) battery=$(temp)C AP=$(ap_temp)C ==="
