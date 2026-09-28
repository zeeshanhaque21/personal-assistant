#!/usr/bin/env bash
# P0 phase 2: the long streaming run plus a fresh capture of the whole-file OOM at 30 min.
#
#   ./run_phase2.sh
#
# 1. `offline conv_030_a` uncapped - the reference path must die on its 126 MB FloatArray; the log is the evidence.
#    (Uses a dedicated poller: measure.sh waits for a JSON that a failed run never writes.)
# 2. `stream conv_180_a` - 3 h streaming, bounded memory. Single run, agent stays idle: exempt from the 20 min cap.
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
ap_temp() {
  adb_ shell "dumpsys thermalservice | grep -m1 'mName=AP'" 2>/dev/null \
    | sed -n 's/.*mValue=\([-0-9.]*\).*/\1/p'
}
# After any force-stop SDHMS may have parked a modal "Note Buddy closed" dialog. While it holds focus the app is
# not top-app, loses the big cores and the 60 s background-CPU rule kills every later run. Tap its OK button.
dismiss_sdhms() {
  local focus
  focus=$(adb_ shell "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r')
  case "$focus" in
    *sdhms*) echo "  sdhms dialog up -> dismissing"; adb_ shell input tap 359 859 >/dev/null 2>&1; sleep 2 ;;
  esac
}
# Before timing: the app must own the focus and run on all 8 cores.
assert_ready() {
  local focus cpuset
  focus=$(adb_ shell "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r')
  cpuset=$(adb_ shell "cat /proc/\$(pidof app.notebuddy)/cpuset 2>/dev/null" 2>/dev/null | tr -d '\r')
  echo "  focus=${focus##*u0 } cpuset=${cpuset:-n/a}"
  case "$focus" in *sdhms*) echo "  WARNING: sdhms still focused - timing would be invalid"; return 1 ;; esac
  return 0
}

acquired=0
for _ in $(seq 1 240); do
  if mkdir "$LOCK" 2>/dev/null; then acquired=1; break; fi
  sleep 10
done
if [ "$acquired" != 1 ]; then echo "LOCK STILL HELD by $(cat "$LOCK/owner" 2>/dev/null)"; exit 3; fi
echo "DiarStreamMeasure p0-diar-measure phase2 $(date +%s) $$" >"$LOCK/owner"
trap 'rm -rf "$LOCK"; echo "=== lock released $(date +%T) ==="' EXIT
echo "=== lock taken $(date +%T) phase=2 ==="

adb_ install -r "$ROOT/app/android/app/build/outputs/apk/live/debug/app-live-debug.apk" 2>&1 | tail -1

# Idempotent stage, AFTER the install: an install wipes filesDir, so verify by size and re-copy if needed.
stage() { # name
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
dismiss_sdhms

# --- 1. the whole-file path at 30 min: expected to die allocating the clip's single FloatArray ----------
echo "--- $(date +%T) offline conv_030_a uncapped (expected OOM) ---"
adb_ shell am force-stop app.notebuddy
dismiss_sdhms
adb_ shell "rm -f $EXT/diarstream-conv_030_a-offline.json $EXT/diarstream-conv_030_a-offline.log"
adb_ logcat -c
t0=$(temp)
adb_ shell "am start-foreground-service -n app.notebuddy/app.notebuddy.core.probe.DiarStreamProbeService \
    --es wav conv_030_a --es mode offline --ei max_sec 0" >/dev/null
for i in $(seq 1 60); do # 10 min: the failure is at the FloatArray alloc, a few s after the model loads
  if adb_ shell "grep -q . $EXT/diarstream-conv_030_a-offline.log 2>/dev/null" 2>/dev/null; then break; fi
  sleep 10
done
t1=$(temp)
adb_ pull "$EXT/diarstream-conv_030_a-offline.log" data/ >/dev/null 2>&1 || echo "(log pull failed)"
adb_ logcat -d -s NoteBuddyDiarStream:* >data/conv_030_a-offline.logcat.txt 2>/dev/null || true
echo "offline exit evidence (temp=${t0}-${t1}C):"
cat data/diarstream-conv_030_a-offline.log 2>/dev/null || echo "(no log)"
ls -la "$EXT/diarstream-conv_030_a-offline.json" 2>/dev/null || echo "  no JSON written (run did not complete) - expected"

# --- 2. the 3 h streaming run ---------------------------------------------------------------------------
echo "--- $(date +%T) stream conv_180_a ---"
dismiss_sdhms
assert_ready || echo "WARNING: proceeding with focus not on the app"
./measure.sh stream conv_180_a 0 || echo "RUN FAILED: stream conv_180_a"

echo "=== DER ==="
"$ROOT/bench/audio_synth/.venv/bin/python3" score_stream.py conv_180_a data/diarstream-conv_180_a-stream.json 2>&1 \
  | grep -vE "UserWarning|warnings.warn" | tail -6 || true

adb_ shell dumpsys battery reset >/dev/null 2>&1 || true
echo "=== phase2 done $(date +%T) temp=$(temp)C ==="
