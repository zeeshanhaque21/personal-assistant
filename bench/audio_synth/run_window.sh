#!/usr/bin/env bash
# One-shot device window for the Kokoro baseline: take the lock FIRST, then do everything that
# touches the device inside it. Kept separate from run_baseline.sh because that script's --no-lock
# mode assumes the caller already holds the lock, and the earlier 07:46 kill happened precisely
# because prep (staging, app start) ran outside a lock.
#
#   bench/audio_synth/run_window.sh [minutes] [file-id ...]
#
# Why the app is started at all: with the screen off the Note 10+ puts app.notebuddy in the
# `/abnormal` cpuset, `Cpus_allowed_list: 0-3` - the four 1.78 GHz little cores only - while
# `top-app` gets 0-7 including the 2.84 GHz cores. RTF climbs to ~2.57 (5 min of audio in 13 min),
# against RTF 0.12 for the same Parakeet graph on the Pixel, so the gap is scheduling, not compute.
#
# Measured limit: starting the activity does NOT currently escape that set. The device has a secure
# keyguard up (mCurrentFocus=Window{...Bouncer}, mDreamingLockscreen=true) and there is no root, so
# the app is never the visible top app; a foreground *service* stays in `/abnormal` too (checked with
# the sibling's LlmBenchService: isForeground=true, cpuset:/abnormal, 0-3). The script prints the
# real cpuset rather than assuming. Consequence: WER/DER/cpWER from this window are valid, but the
# wall-clock/RTF figures are a little-core floor, not the SoC's capability.
set -uo pipefail

S="${NOTE10:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
PKG=app.notebuddy
ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$ROOT/../.." && pwd)"
LOCK="$REPO/.locks/note10"
MINUTES="${1:-25}"; shift || true
FILES=("$@")
[ ${#FILES[@]} -eq 0 ] && FILES=(conv_005_a conv_005_b conv_005_c)

if [ -d "$LOCK" ]; then
  echo "REFUSING: $LOCK exists (owner: $(cat "$LOCK/owner" 2>/dev/null))"
  echo "another agent holds the device; wait for their release message"
  exit 3
fi

START=$(date +%s)
DEADLINE=$(( START + (MINUTES - 1) * 60 ))   # stop starting new files 1 min before the cap
mkdir -p "$LOCK"
# The PID must be the LAST field: every agent frees an abandoned lock by reading the owner file's
# last field and checking `ps -p`. An earlier revision ended the line with the timestamp, so a waiter
# parsed "08:20:04" as a pid, found it dead, and deleted a *live* lock (my own, 2026-09-27 08:20:24).
echo "user $(id -u) KokoroAudioSet audio_synth baseline window at $(date '+%F %T') pid $$" > "$LOCK/owner"
# Release on any exit path, but only the owner file this shell wrote.
trap 'rm -f "$LOCK/owner"; rmdir "$LOCK" 2>/dev/null || true; echo "released lock at $(date '+%T')"' EXIT

echo "lock held from $(date '+%T') for ${MINUTES} min (deadline $(date -r $DEADLINE '+%T'))"

# --- prep (all inside the lock) ------------------------------------------------------------
adb -s "$S" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
sleep 1
# Menu key dismisses a swipe keyguard; a PIN/pattern lock will still be showing afterwards, which
# the check below catches rather than silently proceeding in the background cpuset.
adb -s "$S" shell input keyevent 82 >/dev/null 2>&1 || true
sleep 2
KG=$(adb -s "$S" shell "dumpsys window | grep -m1 isKeyguardShowing" | tr -d '\r')
echo "keyguard: ${KG:-unknown}"
case "$KG" in
  *isKeyguardShowing=true*) echo "WARNING: keyguard still up - app will be background-throttled" ;;
esac

adb -s "$S" shell "am start -n $PKG/app.notebuddy.MainActivity" >/dev/null 2>&1 || \
  adb -s "$S" shell "monkey -p $PKG -c android.intent.category.LAUNCHER 1" >/dev/null 2>&1 || true
sleep 4
PID=$(adb -s "$S" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n')
echo "app pid: ${PID:-none}"
if [ -n "$PID" ]; then
  # Measured on this SM-N975U1: cpuset `/abnormal` (where a service-only app lands with the screen
  # off) is `Cpus_allowed_list: 0-3` = the four 1.78 GHz little cores only, while `top-app` is 0-7
  # including the 2.84 GHz cores. That is the RTF 2.57 vs 0.12 gap against the Pixel, so confirm the
  # app really left the background set before trusting any timing from this window.
  ALLOW=$(adb -s "$S" shell "grep Cpus_allowed_list /proc/$PID/status 2>/dev/null" | tr -d '\r')
  CG=$(adb -s "$S" shell "cat /proc/$PID/cgroup 2>/dev/null | tr '\n' ' '" | tr -d '\r')
  echo "cgroup: $CG"
  echo "cpus:   ${ALLOW:-unknown}"
  case "$ALLOW" in
    *0-7*|*0-6*|*4-7*) echo "NOTE: foregrounded - big cores available, timings comparable to the Pixel bench" ;;
    *)
      echo "NOTE: little cores only (background cpuset) - accuracy is valid, wall time is throttled"
      # Measured 2026-09-27: the blocker was the secure keyguard, not the launch. With the keyguard
      # up the app is never the resumed activity, so it stays in /abnormal (cpuset 0-3, the four
      # 1.78 GHz little cores). With the keyguard off (dumpsys window isKeyguardShowing=false) the
      # same `am start` does win the foreground. So check who actually owns the resumed activity and
      # retry once - this is the difference between ~13 min and ~5 min for a 5 min file, i.e. between
      # 1 and 3 files per 19 min window.
      RES=$(adb -s "$S" shell "dumpsys activity activities 2>/dev/null | grep -m1 ResumedActivity" | tr -d '\r')
      echo "resumed: ${RES:-unknown}"
      case "$RES" in
        *$PKG*) : ;;   # ours - a re-check below decides
        *) echo "NOTE: another package owns the foreground; cannot use the big cores" ;;
      esac
      adb -s "$S" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
      adb -s "$S" shell "am start -n $PKG/app.notebuddy.MainActivity" >/dev/null 2>&1 || true
      sleep 3
      ALLOW2=$(adb -s "$S" shell "grep Cpus_allowed_list /proc/$PID/status 2>/dev/null" | tr -d '\r')
      echo "cpus after retry: ${ALLOW2:-unknown}"
      case "$ALLOW2" in
        *0-7*|*0-6*|*4-7*) echo "NOTE: escape succeeded - big cores now available" ;;
        *) echo "NOTE: still throttled - budget ~13 min per 5 min file and expect 1-2 files/window" ;;
      esac
      ;;
  esac
fi
echo "battery=$(adb -s "$S" shell dumpsys battery | awk '/temperature/{print $2}' | tr -d '\r') tenths-C thermal=$(adb -s "$S" shell dumpsys thermalservice | awk -F': ' '/Thermal Status/{print $2}' | tr -d '\r')"

# --- the actual run (lock already held, so --no-lock) --------------------------------------
bash "$ROOT/run_baseline.sh" --no-lock --deadline "$DEADLINE" "${FILES[@]}"
RC=$?
echo "run_baseline rc=$RC"
exit $RC
