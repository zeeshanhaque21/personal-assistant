#!/usr/bin/env bash
# Run the app's real transcription+diarization pipeline (debug probe service) over a rendered Kokoro
# conversation on the Note 10+, under the shared device lock.
#
#   bench/audio_synth/run_baseline.sh [file-id ...]        # default: the three ~5 min files
#   bench/audio_synth/run_baseline.sh --no-lock conv_005_a # already inside a held lock
#
# The probe reads `filesDir/probe/<name>.wav` and models from `filesDir/models`, then writes
# `<name>.txt`, `<name>.rttm` and `<name>.transcript.json` into `getExternalFilesDir("probe")`.
# Results land in bench/audio_synth/baseline/runs/<timestamp>/.
#
# Heat is recorded, not gated: WER/DER/cpWER are unaffected by throttling, and this runner measures
# accuracy only. Perf numbers (RTF, wall time) must not be taken while hot - run_window.sh prints the
# cpuset and thermal status for that. (An earlier revision refused to start above 42 C; that gate is
# gone, so do not quote this header as if a hot device is rejected.)
#
# Measured SoC temperature at exit over 11 runs of this app (status.tsv in each run dir):
#   ok      49.9, 52.3, 53.2 C
#   killed  45.9, 50.9, 55.9, 57.7 C
# Two successful runs finished above 44 C and every kill here was labelled `reinstalled` (a sibling's
# `adb install` wipes filesDir) or `force_stopped` (a sibling's `am force-stop`), never thermal. So on
# this device SDHMS targets the foreground app that is actually drawing power, not a global 44 C
# ceiling; a 42-44 C gate would block valid runs. Do not infer a cross-app kill threshold from this
# file - GalleryRunner2's Gallery numbers are Gallery-derived. Battery sat at 43.0-46.8 C throughout,
# so AC charging was the dominant heat source.
set -euo pipefail

S="${NOTE10:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
PKG=app.notebuddy
ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$ROOT/../.." && pwd)"
DATA="$ROOT/data"
LOCK="$REPO/.locks/note10"
STAMP="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/baseline/runs/$STAMP"
MAX_BATT_TENTHS=420
USE_LOCK=1
DEADLINE=0
# Opt-in: claim the foreground so the app process lands in the `top-app` cpuset (cores 0-7, incl. the
# 2.84 GHz prime). Measured 2026-09-27: without it the probe sits in /abnormal (cores 0-3, the four
# 1.78 GHz little cores) and a 5 min file takes ~13 min instead of ~5. Off by default because it
# changes what is on screen.
FOREGROUND=0
FILES=()
while [ $# -gt 0 ]; do
  case "$1" in
    --no-lock) USE_LOCK=0; shift ;;
    --foreground) FOREGROUND=1; shift ;;
    --out) OUT="$2"; shift 2 ;;
    # Hard stop between files, so a long run can stay inside the 20 min lock recipe.
    --deadline) DEADLINE="$2"; shift 2 ;;
    *) FILES+=("$1"); shift ;;
  esac
done
[ ${#FILES[@]} -eq 0 ] && FILES=(conv_005_a conv_005_b conv_005_c)

battery_temp() { adb -s "$S" shell dumpsys battery | awk '/temperature/{print $2}' | tr -d '\r'; }
thermal_status() { adb -s "$S" shell dumpsys thermalservice | awk -F': ' '/Thermal Status/{print $2}' | tr -d '\r'; }
soc_temp() { adb -s "$S" shell dumpsys thermalservice | awk -F= '/mName=AP/{gsub(/,.*/,"",$2); print $2; exit}' | tr -d '\r'; }

# Accuracy runs (WER/DER/cpWER) are valid under throttling, so heat only gets recorded, not gated.
# Perf numbers (RTF, wall time) must not be taken while hot; this runner only measures accuracy.
gate() {
  local t ts
  t=$(battery_temp); ts=$(thermal_status)
  echo "device $S battery=${t} tenths-C thermal_status=${ts} (advisory only: accuracy run)"
  return 0
}

if [ "$USE_LOCK" = 1 ]; then
  # Never take a lock that is already held: `mkdir -p` plus `> owner` would overwrite a sibling's
  # owner line, and our EXIT trap would then delete *their* lock. Callers that already hold it pass
  # --no-lock; this branch is only for a standalone run.
  if [ -d "$LOCK" ]; then
    echo "REFUSING: $LOCK exists (owner: $(cat "$LOCK/owner" 2>/dev/null))"
    echo "another agent holds the device; use --no-lock only if you hold it yourself"
    exit 3
  fi
  mkdir -p "$LOCK"
  # PID last, same convention as run_window.sh: peers free an abandoned lock by testing the last
  # field with `ps -p`, so a trailing timestamp would be read as a dead pid and free a live lock.
  echo "user $(id -u) KokoroAudioSet audio_synth baseline (accuracy) $STAMP pid $$" > "$LOCK/owner"
  trap 'rm -f "$LOCK/owner"; rmdir "$LOCK" 2>/dev/null || true' EXIT
fi

mkdir -p "$OUT"
if ! gate; then echo "aborted before touching the pipeline" | tee "$OUT/BLOCKED"; exit 3; fi

adb -s "$S" shell "run-as $PKG mkdir -p files/probe files/models" >/dev/null

# Stage one file into the app's private storage. A byte-identical copy already on the device is left
# alone (a push costs 8-60 s of lock budget for 11 MB), but the size is re-verified on every call.
# Why the re-verify matters: a sibling's `adb install` wipes filesDir, and that is not a one-shot
# event - on 2026-09-27 conv_005_a attempt 1 died at 11 s to a reinstall, and attempt 2 then started
# with *no input at all* (`FAILED java.lang.IllegalStateException: missing input .../conv_005_a.wav`
# at 08:22:30) because the stage ran once, before the file loop, and was never re-checked. So every
# attempt re-stages. The probe itself never deletes its input.
stage() {
  local f="$1" WAV="$DATA/$1.wav" LOCAL REMOTE try
  [ -f "$WAV" ] || { echo "missing $WAV" >&2; return 2; }
  LOCAL=$(wc -c < "$WAV" | tr -d ' ')
  for try in 1 2 3; do
    REMOTE=$(adb -s "$S" shell "run-as $PKG stat -c %s files/probe/$f.wav 2>/dev/null" | tr -d '\r')
    if [ "$REMOTE" = "$LOCAL" ]; then
      echo "staged $f (present, $LOCAL bytes)"
      return 0
    fi
    adb -s "$S" push "$WAV" /data/local/tmp/probe_$f.wav >/dev/null 2>&1 || true
    adb -s "$S" shell "run-as $PKG cp /data/local/tmp/probe_$f.wav files/probe/$f.wav" >/dev/null 2>&1 || true
    adb -s "$S" shell rm -f /data/local/tmp/probe_$f.wav >/dev/null 2>&1 || true
    # Re-read after the copy: an install can land between the two adb calls and wipe filesDir.
    REMOTE=$(adb -s "$S" shell "run-as $PKG stat -c %s files/probe/$f.wav 2>/dev/null" | tr -d '\r')
    [ "$REMOTE" = "$LOCAL" ] && { echo "staged $f ($LOCAL bytes)"; return 0; }
    echo "stage attempt $try for $f incomplete (device has ${REMOTE:-nothing}, expected $LOCAL)" >&2
    sleep 5
  done
  echo "STAGE FAILED for $f" >&2
  return 1
}

for f in "${FILES[@]}"; do
  stage "$f" || exit 2
done

EXT="/sdcard/Android/data/$PKG/files/probe"
STATUS="$OUT/status.tsv"
printf 'file\tstatus\tattempt\twall_s\tbattery_tenths_c\tsoc_c\tthermal\tcpus\n' > "$STATUS"
FAILED=0

# A sibling reinstalling :app kills the probe process mid-run. Detect it by the package's
# `lastUpdateTime` and by the service record disappearing, instead of polling 30 min for output
# that will never be written (observed 2026-09-27: LlmBenchRunner reinstalled at 06:41:29).
apk_stamp() { adb -s "$S" shell "dumpsys package $PKG | awk -F= '/lastUpdateTime/{print \$2; exit}'" | tr -d '\r'; }
svc_up() {
  # `grep -c` prints "0" *and* exits 1 when there are no matches, so a bare `|| echo 0` appended a
  # second line and the result never compared equal to "0" - which is why a killed probe went
  # undetected on 2026-09-27 (12 min of lock wasted). Strip all whitespace and emit one token.
  local n
  n=$(adb -s "$S" shell "dumpsys activity services $PKG 2>/dev/null | grep -c PipelineProbeService" 2>/dev/null | tr -d '\r\n')
  echo "${n:-0}"
}
# A sibling agent's `am force-stop app.notebuddy` (LlmBenchRunner does this before every config)
# kills the probe without changing lastUpdateTime, so `apk_stamp` misses it. The app *is* the probe
# process, so an empty pid list is the direct signal.
app_pid() { adb -s "$S" shell pidof "$PKG" 2>/dev/null | tr -d '\r\n'; }
# The cpuset is the thing that actually decides wall time, so record it per run instead of assuming
# the foreground claim worked. `top-app` shows as 0-7/0-6; `/abnormal` shows as 0-3.
app_cpus() {
  local p; p=$(app_pid); [ -z "$p" ] && { echo "-"; return; }
  adb -s "$S" shell "grep Cpus_allowed_list /proc/${p%% *}/status 2>/dev/null | awk '{print \$2}'" | tr -d '\r\n'
}
# Android only grants the `top-app` cpuset while the process hosts the *resumed* activity, so a
# foreground service alone stays in /abnormal. Requires the keyguard to be off (otherwise the
# launcher/bouncer keeps the top slot and this is a no-op). Safe to call while a run is in flight:
# MainActivity.onCreate only sets Compose content - it does not enqueue any processing.
claim_foreground() {
  [ "$FOREGROUND" = 1 ] || return 0
  adb -s "$S" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  # A sibling's `svc power stayon`/wake can leave the notification shade focused. While the shade
  # holds the top slot the app never gets the top-app cpuset, so the whole run happens on little
  # cores and looks like a thermal failure. Observed 2026-09-27 (conv_005_a attempt 2, focus
  # NotificationShade at deadline). Collapse the shade only when it actually has focus, so a normal
  # foreground is untouched; KEYCODE_BACK is the fallback on builds where `cmd statusbar` is absent.
  focus=$(adb -s "$S" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | tr -d '\r')
  case "$focus" in
    *NotificationShade*)
      echo "shade focused, collapsing: $focus"
      adb -s "$S" shell "cmd statusbar collapse" >/dev/null 2>&1 || true
      adb -s "$S" shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
      ;;
  esac
  adb -s "$S" shell "am start -n $PKG/.MainActivity" >/dev/null 2>&1 || true
  sleep 2
  adb -s "$S" shell "svc power stayon true" >/dev/null 2>&1 || true
  focus=$(adb -s "$S" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | tr -d '\r')
  echo "focus after: $focus"
}

for f in "${FILES[@]}"; do
  if [ "$DEADLINE" != 0 ] && [ "$(date +%s)" -ge "$DEADLINE" ]; then
    echo "=== deadline reached, skipping $f ==="
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$f" skipped - - - - - - >> "$STATUS"
    continue
  fi
  echo "=== $f ==="
  ok=0
  for attempt in 1 2; do
    [ "$attempt" -gt 1 ] && { echo "retrying $f after a killed attempt"; sleep 10; }
    adb -s "$S" shell "rm -f $EXT/$f.*" >/dev/null 2>&1 || true
    # Re-stage before every attempt: the input lives in filesDir, which any sibling `adb install`
    # wipes. Staging here (before T0) keeps the copy out of the measured wall time.
    stage "$f" || { printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$f" stage_failed "$attempt" - - - - - >> "$STATUS"; FAILED=$(( FAILED + 1 )); continue; }
    APK0=$(apk_stamp)
    # No force-stop: a sibling agent may be running its own service in this same package
    # (LlmBenchService). Killing the process would destroy their in-flight run.
    adb -s "$S" logcat -c >/dev/null 2>&1 || true
    # Claim the top-app cpuset before T0 so the launch itself is also fast. Re-claimed per file: the
    # screen can time out or a sibling can steal the foreground between files.
    claim_foreground
    T0=$(date +%s)
    adb -s "$S" shell "am start-foreground-service -n $PKG/app.notebuddy.core.probe.PipelineProbeService --es wav $f" >/dev/null
    status=timeout
    dead_polls=0
    for i in $(seq 1 360); do
      sleep 5
      if adb -s "$S" shell "test -f $EXT/$f.transcript.json && echo yes" 2>/dev/null | grep -q yes; then status=ok; break; fi
      # Respect the caller's lock budget. The lock recipe caps a hold at 20 min, and a 5 min file has
      # taken ~13 min on this Note 10+ (little-core cpuset), so the 360-poll loop's own 30 min limit
      # could outlive the cap. Stop at the deadline instead of overrunning the lock.
      if [ "$DEADLINE" != 0 ] && [ "$(date +%s)" -ge "$DEADLINE" ]; then status=deadline; break; fi
      if [ "$(apk_stamp)" != "$APK0" ]; then status=reinstalled; break; fi
      # The probe reports its own fatal errors (e.g. `FAILED java.lang.IllegalStateException: missing
      # input ...`) to $EXT/$f.log and exits. Without this check a missing-input run is only caught by
      # the 60 s `svc_up` test below and mislabelled `died`, hiding the actual cause.
      if adb -s "$S" shell "grep -q FAILED $EXT/$f.log 2>/dev/null && echo yes" 2>/dev/null | grep -q yes; then
        status=probe_failed; break
      fi
      # A sibling's `am force-stop app.notebuddy` leaves lastUpdateTime untouched, so watch the
      # process itself. Require two consecutive empty polls: a pidof hiccup over wireless adb
      # must not be mistaken for a kill.
      if [ $(( i * 5 )) -ge 30 ]; then
        if [ -z "$(app_pid)" ]; then
          dead_polls=$(( dead_polls + 1 ))
          [ "$dead_polls" -ge 2 ] && { status=force_stopped; break; }
        else
          dead_polls=0
        fi
      fi
      if [ $(( i * 5 )) -ge 60 ] && [ "$(( i % 6 ))" -eq 0 ] && [ "$(svc_up)" = "0" ]; then status=died; break; fi
    done
    W=$(( $(date +%s) - T0 ))
    B=$(battery_temp); SO=$(soc_temp); TH=$(thermal_status); CPU=$(app_cpus)
    echo "attempt $attempt: $status wall ${W}s battery=${B} soc=${SO} thermal=${TH} cpus=${CPU}"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$f" "$status" "$attempt" "$W" "$B" "$SO" "$TH" "$CPU" >> "$STATUS"
    if [ "$status" = ok ]; then ok=1; break; fi
    # Do not retry once the lock budget is gone: attempt 2 would re-stage and re-launch the probe,
    # leaving it running past our deadline and competing with whoever holds the device next.
    if [ "$status" = deadline ]; then echo "lock budget exhausted - not retrying"; break; fi
  done
  for suffix in transcript.json json rttm txt log; do
    adb -s "$S" pull "$EXT/$f.$suffix" "$OUT/" >/dev/null 2>&1 || true
  done
  adb -s "$S" logcat -d 2>/dev/null | grep -iE "notebuddy|PipelineProbe" > "$OUT/$f.logcat" 2>/dev/null || true
  adb -s "$S" shell "run-as $PKG rm -f files/probe/$f.wav" >/dev/null 2>&1 || true
  [ "$ok" = 1 ] || { echo "$f FAILED (see $STATUS)"; FAILED=$(( FAILED + 1 )); }
done

echo "results in $OUT"
ls -la "$OUT"

# Score WER/DER/cpWER straight from the pulled transcripts, so a run dir is self-describing.
PY="$ROOT/.venv/bin/python"
[ -x "$PY" ] || PY=python3
if [ -x "$ROOT/.venv/bin/python" ]; then
  "$PY" "$ROOT/score.py" --all "$OUT" --out "$OUT/results.json" || echo "scoring failed (see above)"
else
  echo "no venv at $ROOT/.venv; score later with:"
  echo "  uv run --with jiwer --with pyannote.metrics --with numpy bench/audio_synth/score.py --all $OUT"
fi

# Provenance: what device/APK/files produced these numbers.
{
  echo "stamp $STAMP"
  echo "serial $S"
  echo "package $PKG"
  adb -s "$S" shell "dumpsys package $PKG | grep -E 'versionName|lastUpdateTime'" | tr -d '\r'
  echo "files ${FILES[*]}"
  adb -s "$S" shell "getprop ro.product.model" | tr -d '\r'
} > "$OUT/provenance.txt" 2>/dev/null || true
cat "$OUT/provenance.txt" 2>/dev/null || true

# Non-zero only after scoring, so a file that dies late still yields the finished files' numbers
# instead of discarding the whole run directory.
[ "$FAILED" -eq 0 ] || { echo "$FAILED file(s) failed (see $STATUS)"; exit 4; }
