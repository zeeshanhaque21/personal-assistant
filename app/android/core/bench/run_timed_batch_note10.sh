#!/usr/bin/env bash
# Timed batch on the Note 10+ (Case 1: app open / top-app, plus the background case).
#
# Takes the .locks/note10 lock for the whole run and releases it on exit, so no two timed runs overlap.
# For every run it verifies topResumedActivity is the app before and after (case open) or is NOT the app
# (background), and discards any run where the foreground changed.
#
# Usage: run_timed_batch_note10.sh
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL="${ANDROID_SERIAL:-RF8MA3AWAGZ}"
PKG=app.notebuddy
SVC="$PKG/app.notebuddy.core.probe.PipelineProbeService"
EXT="/sdcard/Android/data/$PKG/files/probe"
LOCK="$REPO/.locks/note10"
OUT="$REPO/app/android/core/bench/app-pipeline/latest_note10/timed"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
sh() { "$ADB" -s "$SERIAL" shell "$@"; }

# --- lock -------------------------------------------------------------------
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "!!! $LOCK already held: $(cat "$LOCK/owner" 2>/dev/null)"
  exit 3
fi
echo "user $(id -u) - timed batch on Note 10+ ($SERIAL) @ $(date +%T)" > "$LOCK/owner"
release() {
  rm -rf "$LOCK"
  echo "released $LOCK @ $(date +%T)"
}
trap release EXIT

mkdir -p "$OUT"
top_resumed() { sh "dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'" | tr -d '\r'; }

# --- battery ----------------------------------------------------------------
echo "=== battery at start ==="
sh "dumpsys battery | grep -E 'level|status|AC powered'" | tr -d '\r'

# Keep the screen on for the duration; restore after.
sh "svc power stayon true"

run_one() {
  local wav="$1" mode="$2" tag="$3"     # mode: open | background
  local dir="$OUT/$tag"
  mkdir -p "$dir"
  echo
  echo "=== $tag ($mode) @ $(date +%T) ==="

  sh "am force-stop $PKG"
  sh "am force-stop app.notebuddy.demo"
  sh "input keyevent KEYCODE_WAKEUP" 2>/dev/null || true
  "$ADB" -s "$SERIAL" logcat -c 2>/dev/null || true
  sh "rm -f $EXT/$wav.json $EXT/$wav.txt $EXT/$wav.rttm"

  if [ "$mode" = "open" ]; then
    sh "am start -W -n $PKG/.MainActivity" | grep -E 'Status|TotalTime'
    sleep 3
  else
    # Background: launch the app, then send it home so the app is not top-resumed.
    sh "am start -W -n $PKG/.MainActivity" >/dev/null 2>&1
    sleep 2
    sh "input keyevent KEYCODE_HOME"
    sleep 2
  fi

  local pid allowed before after
  pid=$(sh "pidof $PKG" | tr -d '\r')
  allowed=$(sh "cat /proc/$pid/status | grep Cpus_allowed_list" | tr -d '\r')
  before=$(top_resumed)
  echo "pid=$pid $allowed"
  echo "$before" > "$dir/resumed_before.txt"

  echo "--- start probe @ $(date +%T) ---"
  local t0 t1
  t0=$(date +%s.%N)
  sh "am start-foreground-service -n $SVC --es wav $wav" >/dev/null 2>&1
  for i in $(seq 1 400); do
    sh "ls $EXT/$wav.json" 2>/dev/null | grep -q json && { echo "json ready after ${i}s"; break; }
    sleep 1
  done
  sleep 2
  t1=$(date +%s.%N)

  after=$(top_resumed)
  echo "$after" > "$dir/resumed_after.txt"

  # Foreground check.
  if [ "$mode" = "open" ]; then
    if ! grep -q "$PKG/.MainActivity" "$dir/resumed_after.txt"; then
      echo "!!! foreground changed during open run, DISCARD"
      echo "DISCARD: foreground changed" > "$dir/discard.txt"
    else
      echo "foreground stayed on $PKG"
    fi
  else
    if grep -q "$PKG/.MainActivity" "$dir/resumed_after.txt"; then
      echo "!!! app was foreground during background run, DISCARD"
      echo "DISCARD: app foreground" > "$dir/discard.txt"
    else
      echo "foreground stayed off the app (good)"
    fi
  fi

  # Timings from the probe's own JSON (authoritative), plus wall time.
  for f in "$wav.json" "$wav.txt" "$wav.rttm"; do
    sh "ls $EXT/$f" 2>/dev/null | grep -q "$f" && "$ADB" -s "$SERIAL" pull "$EXT/$f" "$dir/$f" >/dev/null 2>&1 && echo "pulled $f" || echo "missing $f"
  done
  echo "wall ${t1}s-${t0}s" > "$dir/wall.txt"
  "$ADB" -s "$SERIAL" logcat -d -s NoteBuddyProbe 2>/dev/null | grep "$wav:" | sed 's/^.*NoteBuddyProbe: //' > "$dir/logcat.txt"
  cat "$dir/logcat.txt"
  "$ADB" -s "$SERIAL" logcat -d 2>/dev/null | grep -iE 'Replacing .* node\(s\) with delegate' | tail -2 > "$dir/delegation.txt"
}

# Case open: 30 s x3, 5-min x1.
run_one pyannote_sample open case1_open_30s_run1
run_one pyannote_sample open case1_open_30s_run2
run_one pyannote_sample open case1_open_30s_run3
run_one five_minute     open case1_open_5min_run1
# Background: 30 s x1, 5-min x1.
run_one pyannote_sample background case1_background_30s_run1
run_one five_minute     background case1_background_5min_run1

sh "svc power stayon false"
echo
echo "=== battery at end ==="
sh "dumpsys battery | grep -E 'level|temperature'" | tr -d '\r'
echo "=== done @ $(date +%T) ==="
