#!/usr/bin/env bash
# Wait for the Note 10+ to be unlocked, then measure Gallery's maxTokens ceiling and run the
# scored head-to-head. One command, so the whole scored run survives without an agent watching it.
#
# Why it exists: the device sits on a PIN keyguard (Window{...Bouncer}, deviceLocked=1) and agents
# must never handle a PIN, so the run cannot start until a human unlocks it. Everything that does
# not need the device was finished offline; this script covers the wait and the rest.
#
# Rules it obeys:
#   * deviceLocked is polled at most once every 60 s (POLL_S), never in a tight loop;
#   * .locks/note10 is NOT held while waiting - it is taken only once the phone is unlocked, and
#     then only for one slice at a time (run_slices.sh releases it between slices);
#   * a lock owned by another agent is never deleted;
#   * once unlocked, `svc power stayon true` + screen_off_timeout 1800000 are set first so the
#     keyguard cannot come back mid-run (display-only settings, recorded in RESULTS.md).
#
# Usage: bench/gallery/await_unlock.sh <tag> [max_slices] [max_wait_min]
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1

TAG="${1:-scored}"
MAX_SLICES="${2:-12}"
MAX_WAIT_MIN="${3:-240}"
SERIAL="adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp"
#: The Pixel 7 Pro is also on wireless adb and carries the user's own app.notebuddy,
#: so a bare `adb` is a live hazard: pin the serial for this whole process too.
export ANDROID_SERIAL="$SERIAL"
LOCK=".locks/note10"
PY=/usr/bin/python3
POLL_S=60
LOG="bench/gallery/runs/${TAG}/await.log"
mkdir -p "$(dirname "$LOG")"

say() { printf '[await %s] %s\n' "$(date '+%H:%M:%S')" "$*" | tee -a "$LOG"; }

# --- SDHMS thermal helpers (duplicated from run_slices.sh: these two scripts are independent
# --- entry points and neither sources the other, so both must be able to read the SoC and clear
# --- the dialog; keep the pair in sync if either changes.)
ap_temp() {  # SoC temperature, empty when unreadable
  adb -s "$SERIAL" shell "dumpsys thermalservice" 2>/dev/null | tr -d '\r' \
    | sed -n 's/.*mValue=\([0-9.]*\), mType=[0-9]*, mName=AP.*/\1/p' | head -1
}

clear_sdhms_dialog() {
  # The modal keeps focus while mFocusedApp still reads the app, so the app stops being top-app and
  # is killed again at ~60 s. Never press BACK (it leaves the modal up); tap its own OK node.
  local focus xml tap
  focus=$(adb -s "$SERIAL" shell "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r')
  case "$focus" in *com.sec.android.sdhms*) ;; *) return 0 ;; esac
  adb -s "$SERIAL" shell "uiautomator dump /sdcard/sdhms.xml" >/dev/null 2>&1
  xml=$(adb -s "$SERIAL" shell "cat /sdcard/sdhms.xml" 2>/dev/null | tr -d '\r')
  tap=$(printf '%s' "$xml" | tr '<' '\n' | grep -i 'text="OK"' | head -1 \
        | sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p')
  if [ -n "$tap" ]; then
    set -- $tap
    adb -s "$SERIAL" shell "input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 ))" >/dev/null 2>&1
    say "dismissed SDHMS thermal dialog via its OK node"
  else
    adb -s "$SERIAL" shell "input tap 359 859" >/dev/null 2>&1
    say "dismissed SDHMS thermal dialog via fallback tap (359,859)"
  fi
  return 0
}

locked() {  # 0 = still locked, 1 = unlocked, 2 = device unreachable
  local out
  out=$(adb -s "$SERIAL" shell "dumpsys trust | grep -m1 deviceLocked" 2>/dev/null | tr -d '\r')
  if [ -z "$out" ]; then
    # The wireless transport drops when the phone sleeps; try to re-find it by model.
    local found
    found=$(adb -s "$SERIAL" devices -l 2>/dev/null | awk '/SM_N975U1/{print $1; exit}')
    [ -n "$found" ] && SERIAL="$found" && out=$(adb -s "$SERIAL" shell \
        "dumpsys trust | grep -m1 deviceLocked" 2>/dev/null | tr -d '\r')
  fi
  [ -z "$out" ] && return 2
  case "$out" in *deviceLocked=0*) return 1 ;; *) return 0 ;; esac
}

# ---------------------------------------------------------------- 1. wait for the human
waited=0
while :; do
  locked; rc=$?
  if [ "$rc" -eq 1 ]; then
    say "device is UNLOCKED (waited ${waited}s) - serial $SERIAL"
    break
  fi
  if [ "$rc" -eq 2 ]; then
    say "device not reachable over adb; still waiting (${waited}s)"
  else
    say "still at the keyguard (${waited}s); need a human to unlock the Note 10+"
  fi
  if [ "$waited" -ge $(( MAX_WAIT_MIN * 60 )) ]; then
    say "gave up after ${MAX_WAIT_MIN} min at the keyguard"
    exit 3
  fi
  sleep "$POLL_S"
  waited=$(( waited + POLL_S ))
done

# ---------------------------------------------------------------- 2. take the lock, keep it awake
waited=0
while [ -d "$LOCK" ]; do
  owner=$(cat "$LOCK/owner" 2>/dev/null || echo unknown)
  say "waiting for lock (owner: $owner), ${waited}s"
  sleep 20
  waited=$(( waited + 20 ))
  [ "$waited" -ge 1800 ] && { say "gave up waiting for the lock"; exit 3; }
done
mkdir -p "$LOCK"
printf 'user 501 - eval-gallery await_unlock %s @ %s\n' "$TAG" "$(date '+%H:%M:%S')" > "$LOCK/owner"
release() { grep -q "eval-gallery" "$LOCK/owner" 2>/dev/null && rm -rf "$LOCK"; }

# Keep the screen awake for the whole run. Display-only: no lock type, no credential, no unlock.
$PY bench/gallery/gallery_capture.py prepare --out "bench/gallery/runs/${TAG}/device_prep.json" \
   2>&1 | tee -a "$LOG"

# ---------------------------------------------------------------- 2b. SDHMS thermal guard
# Samsung Device Health (`com.sec.android.sdhms`) force-stops apps at AP 48-58 C and leaves a modal
# dialog that steals focus; after that the app is not top-app and every later case dies at ~60 s.
# The ladder and the slices both push the GPU, so clear any leftover dialog and wait for the SoC to
# fall under 45 C before either starts. (Main's rule; kills were only observed at AP 48-58 C.)
say "thermal guard: AP $(ap_temp)C (limit 45C)"
clear_sdhms_dialog || true
cool=0
while :; do
  t=$(ap_temp)
  if [ -z "$t" ]; then say "AP sensor unreadable; proceeding on the battery guard only"; break; fi
  [ "${t%%.*}" -le 45 ] && { say "AP ${t}C is under the 45C guard"; break; }
  if [ "$cool" -ge 1800 ]; then
    say "AP still ${t}C after ${cool}s; proceeding anyway (logged, guard cannot hold)"
    break
  fi
  say "AP ${t}C above the 45C SDHMS kill-band guard; cooling (${cool}s)"
  sleep 60
  cool=$(( cool + 60 ))
  clear_sdhms_dialog || true
done

# ---------------------------------------------------------------- 3. measure the maxTokens ceiling
# Three candidates, highest first, ~4 min of watch each plus a cold start: worst case ~14 min,
# inside the 20-min lock rule. Each probe prompt is ~6000 input tokens, i.e. 50% over the shipped
# 4000 cap - if it is accepted the cap demonstrably moved, which is the point of the measurement.
# 4000 is not a candidate: it is the shipped default and the fallback.
# Bounded to 12 min: 3 rungs x 180 s of watching + cold starts, plus slack. If the ladder is
# slower than that, it is killed and maxTokens stays at the shipped 4000 - the scored slices are
# the deliverable and must not be starved by an optimisation. (A 20-min lock window with a
# 14-min ladder would leave ~6 min of slices, i.e. under 10 cases.)
say "probing the Max tokens slider (highest-first ladder, hard-bounded to 12 min)"
timeout 720 $PY bench/gallery/maxtokens_probe.py --ladder 32000,16000,8000 --probe-tokens 6000 \
    --long 180 2>&1 | tee -a "$LOG"
ladder_rc=$?
[ "$ladder_rc" -eq 124 ] && say "ladder hit the 12-min bound and was killed; falling back to 4000"


MEASURED=$($PY - <<'PY'
import json, pathlib
p = pathlib.Path("bench/gallery/logs/maxtokens_ladder.json")
try:
    rows = json.loads(p.read_text())
except Exception:
    print(""); raise SystemExit
ok = [r for r in rows if r["verdict"] in ("done", "agent_ran")]
print(ok[-1]["value"] if ok else "")
PY
)
if [ -z "$MEASURED" ]; then
  say "no ladder value was accepted; restoring the 4000 shipped default in the UI"
  $PY bench/gallery/maxtokens_probe.py --set 4000 \
      --shot "bench/gallery/logs/maxtokens_fallback_4000.png" 2>&1 | tee -a "$LOG"
  MEASURED=4000
else
  say "measured usable maxTokens = $MEASURED"
fi
release
say "lock released after the maxTokens probe"

# ---------------------------------------------------------------- 4. keep the frozen selection
# The scored run replays the bytes already frozen against the measured 4000-token budget, NOT a
# selection rebuilt for the raised cap. Reason: the raised cap only enlarges the *output* room
# (prefill cost depends on the prompt, not the cap), so a selection rebuilt at 30675 input tokens
# would just make every case 10x longer without changing what is measured - and would put the
# >=30-case deliverable out of reach. The cap that was measured is recorded in the run meta and in
# RESULTS.md; selection.json stays pinned to the corpus sha + per-case prompt sha.
$PY - "$MEASURED" <<'PY' | tee -a "$LOG"
import json, pathlib, sys
sel = json.loads(pathlib.Path("bench/gallery/selection.json").read_text())
print(f"selection: {sel['n_cases']} cases, {sel['excerpted_cases']} excerpted, "
      f"budget {sel['input_budget_tokens']} input tokens ({sel['input_budget_chars']} chars), "
      f"maxTokens {sel['max_tokens']}; measured slider value {sys.argv[1]}")
print(f"corpus sha256[:16] {sel['cases_sha256_16']}; prompts frozen in selected_prompts.jsonl")
PY

# ---------------------------------------------------------------- 5. the scored slices
say "starting the scored slices (maxTokens=$MEASURED)"
MAX_TOKENS="$MEASURED" bench/gallery/run_slices.sh "$TAG" "$MAX_SLICES" 2>&1 | tee -a "$LOG"
say "run_slices.sh finished for tag $TAG"
