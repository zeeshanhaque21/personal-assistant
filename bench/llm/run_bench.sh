#!/usr/bin/env bash
# Runs the on-device LLM-actions bench (P0 spike) on the Note 10+ and pulls the JSON back.
#
# Everything the bench needs is a file, so a run is: push inputs -> trigger the debug service -> pull JSON.
# The service is the debug-only `app.notebuddy.core.probe.LlmBenchService` in :core, which runs in the normal
# app process (instrumentation cannot load the OpenCL accelerators and is scheduled off the big cores).
#
#   ./bench/llm/run_bench.sh install
#   ./bench/llm/run_bench.sh push-inputs
#   ./bench/llm/run_bench.sh push-model MiniCPM5-2B_int4.litertlm /tmp/llmspike/models/MiniCPM5-2B_int4.litertlm
#   ./bench/llm/run_bench.sh run MiniCPM5-2B_int4.litertlm cpu minicpm-cpu
#   ./bench/llm/run_bench.sh pull minicpm-cpu
#
# Timed runs must hold .locks/note10 (see local://p0-context.md): acquire it around `run`, not around
# `install`/`push-model`.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home}"
ADB="$ANDROID_HOME/platform-tools/adb"
PKG=app.notebuddy
SERVICE=app.notebuddy.core.probe.LlmBenchService
RESULTS="$REPO/bench/llm/results"

# The Note 10+ is wireless; its mdns name changes after a reconnect, so it is resolved from `adb devices`.
device() {
  "$ADB" devices -l | awk '/model:SM_N975U1/ {print $1; exit}'
}

sh_() { "$ADB" -s "$(device)" shell "$@"; }

# The cpuset is chosen when the process is forked, so an app that is already alive in `/abnormal` stays on the
# four 1.78 GHz little cores even after an activity is resumed. That is a ~2x confound on every timing number,
# so a run claims the top-app cpuset *before* the bench process exists: force-stop, resume the activity, start
# the service, then verify by reading the process's own cgroup rather than assuming the claim worked.
cpuset() { # cpuset <pid>
  sh_ "grep Cpus_allowed_list /proc/$1/status" 2>/dev/null | tr -d '\r' | awk '{print $2}'
}

app_pid() { sh_ "pidof $PKG" 2>/dev/null | tr -d '\r' | awk '{print $1}'; }

# Samsung Device Health (com.sec.android.sdhms) thermally kills app.notebuddy and parks a modal dialog
# ("...was closed because it was causing your phone to overheat") on top of the activity. While that dialog
# holds focus the activity is no longer top-app, so the process drops to the little cores and the 60 s
# background-CPU rule kills it again - one thermal kill poisons every later run in the session. The three
# guards below (dismiss the dialog, verify focus, abort on the kill line) exist for exactly that.
SDHMS=com.sec.android.sdhms

# AP/SoC temperature in C from the thermal service. `dumpsys battery` cannot be used: `batt_temp` reads
# -200 on this device and `dumpsys battery set` would freeze the reported value.
ap_temp() {
  # Match the whole temperature line in one regex. A `grep -B1 mName=AP` picks up the *previous* line, and
  # that is SUBBAT on this device, which reads 0.0 - a 0.0 would pass every cool gate while the SoC is at 48 C.
  sh_ "dumpsys thermalservice | grep -oE 'mValue=[0-9.]+, mType=[0-9]+, mName=AP,' | head -1 | grep -oE 'mValue=[0-9.]+' | cut -d= -f2" \
    2>/dev/null | tr -d '\r'
}

focused_window() { sh_ "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r'; }

dismiss_sdhms() {
  local focus
  focus="$(focused_window)"
  case "$focus" in
    *"$SDHMS"*)
      # Tap the dialog's button1. The coordinates were read off the actual dialog on this device; the
      # uiautomator dump is the fallback when a differently-sized dialog appears.
      local xy
      xy="$(sh_ "uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; grep -o 'text=\"OK\"[^>]*bounds=\"\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]\"' /sdcard/ui.xml | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | head -1" 2>/dev/null | tr -d '\r')"
      if [ -n "$xy" ]; then
        local x1 y1 x2 y2
        x1="$(echo "$xy" | sed -E 's/^\[([0-9]+),.*/\1/')"
        y1="$(echo "$xy" | sed -E 's/^\[[0-9]+,([0-9]+)\].*/\1/')"
        x2="$(echo "$xy" | sed -E 's/.*\[([0-9]+),[0-9]+\]$/\1/')"
        y2="$(echo "$xy" | sed -E 's/.*,([0-9]+)\]$/\1/')"
        sh_ "input tap $(( (x1 + x2) / 2 )) $(( (y1 + y2) / 2 ))" >/dev/null 2>&1 || true
      else
        sh_ "input tap 359 859" >/dev/null 2>&1 || true
      fi
      sleep 1
      echo "dismissed $SDHMS overheat dialog (focus was: $focus)"
      ;;
  esac
}

# Records the SoC temperature as metadata only. The user rule is explicit: no temperature gate, no cool-down
# wait, and no "invalid for perf" verdict for heat. A run started hot is still a valid measurement - the
# temperature is logged so a hot run is *explainable*, never so it can be rejected. (Kills were observed at
# AP 48-58 C, so a run that dies there is still recorded as a thermal kill by the wait loop below; that is a
# fact about the run, not a gate on starting it.)
log_ap_temp() {
  local t
  t="$(ap_temp)"
  if [ -z "$t" ]; then echo "AP temp unreadable"; else echo "AP temp ${t}C (metadata only, no gate)"; fi
}

claim_foreground() {
  # The overheat dialog from a *previous* run is still on top of the activity at this point, and it would
  # keep this run off the big cores from its first instruction, so it is cleared before anything else.
  dismiss_sdhms
  # A pulled-down notification shade owns focus too (`mCurrentFocus=Window{... NotificationShade}`), and a
  # run started while it is down is not top-app - this is the exact state a peer's run died in. Collapse it.
  sh_ "cmd statusbar collapse" >/dev/null 2>&1 || true
  sh_ "input keyevent KEYCODE_BACK" >/dev/null 2>&1 || true
  sh_ "input keyevent KEYCODE_WAKEUP" >/dev/null 2>&1 || true
  # The screen must not time out mid-run: a paused activity drops the process back to /abnormal.
  sh_ "svc power stayon true" >/dev/null 2>&1 || true
  sh_ "am start -n $PKG/.MainActivity" >/dev/null 2>&1 || true
  sleep 2
  # Resuming the activity while a modal dialog (or the shade) owns focus does not make the app top-app, so
  # the focus is read back rather than assumed; if something else is on top the app is in the wrong cpuset.
  local focus
  focus="$(focused_window)"
  case "$focus" in
    *"$PKG"*) echo "focus ok: $focus" ;;
    *) echo "WARNING: focus is not $PKG -> $focus" >&2 ;;
  esac
}

release_foreground() {
  sh_ "svc power stayon false" >/dev/null 2>&1 || true
}

cmd_install() {
  # Build first, then install with `adb -s <serial>`, never a Gradle install task.
  #
  # `ANDROID_SERIAL` is not enough to keep an AGP install single-target: `:app:installLiveDebug` installed on
  # BOTH attached devices even with it set, which put a build on the Pixel 7 Pro (off-limits for P0). `adb
  # install` takes one explicit serial and cannot multi-target, so this is the only install path here.
  (cd "$REPO/app/android" && ./gradlew :app:assembleLiveDebug --console=plain -q)
  "$ADB" -s "$(device)" install -r "$REPO/app/android/app/build/outputs/apk/live/debug/app-live-debug.apk" >/dev/null
  echo "installed $PKG"
}

# The app reads prompts from filesDir (not extras) so the eval set can change without a rebuild.
cmd_push_inputs() {
  for f in snippets.json prefill_seed.txt; do
    "$ADB" -s "$(device)" push "$REPO/bench/llm/$f" /data/local/tmp/llm-$f
    sh_ "run-as $PKG sh -c 'mkdir -p files/llm && cat /data/local/tmp/llm-$f > files/llm/$f'"
    echo "pushed files/llm/$f"
  done
}

# Model weights go to filesDir/models/llm. Push to /data/local/tmp first, then copy as the app user, because
# `adb push` cannot write into the app's private dir directly. The /data/local/tmp cleanup runs as the shell
# user: the directory is sticky, so the app user (run-as) cannot unlink the shell-owned file.
cmd_push_model() {
  local name="$1" src="$2"
  "$ADB" -s "$(device)" push "$src" "/data/local/tmp/$name"
  sh_ "run-as $PKG sh -c 'mkdir -p files/models/llm && cp /data/local/tmp/$name files/models/llm/$name && ls -l files/models/llm'"
  sh_ "rm -f /data/local/tmp/$name"
}

cmd_run() {
  local model="${1:?model}" backend="${2:?cpu|gpu}" tag="${3:?tag}"
  shift 3
  mkdir -p "$RESULTS"
  local logcat="$RESULTS/$tag.logcat"
  # Metadata only - the user rule forbids gating a run on temperature.
  log_ap_temp
  sh_ "am force-stop $PKG"
  # force-stop leaves the previous run's overheat dialog behind; it must go before the activity is resumed,
  # otherwise this run starts with the app in the little-core cpuset and gets killed at ~60 s.
  dismiss_sdhms
  # Remove any previous output for this tag *before* starting: the wait loop below only tests for the
  # completion marker's existence, so a leftover marker from an earlier run makes the wait return
  # immediately and the caller silently pulls the stale result instead of the run it just started.
  # The `.json` is flushed after every snippet (a snippet can take minutes), so it is NOT the completion
  # signal - `$tag.done` is, and it is only written when the bench reached the end.
  sh_ "rm -f /sdcard/Android/data/$PKG/files/llm/$tag.json /sdcard/Android/data/$PKG/files/llm/$tag.log /sdcard/Android/data/$PKG/files/llm/$tag.done"
  "$ADB" -s "$(device)" logcat -c
  # Logcat runs for the whole bench: it carries the native accelerator-selection lines, which are the only
  # on-device evidence of which backend the engine actually picked.
  "$ADB" -s "$(device)" logcat -v time >"$logcat" 2>&1 &
  local logcat_pid=$!
  # Order matters: the process is created by the activity, so it is born into the top-app cpuset.
  claim_foreground
  sh_ "am start-foreground-service -n $PKG/$SERVICE --es model $model --es backend $backend --es tag $tag $*"
  sleep 4
  local pid cpus
  pid="$(app_pid)"
  cpus="$(cpuset "$pid")"
  echo "cpuset: pid=$pid Cpus_allowed_list=${cpus:-unknown} (top-app is $(sh_ 'cat /dev/cpuset/top-app/cpus' | tr -d '\r'))"
  if [ -n "$cpus" ] && [ "$cpus" = "0-3" ]; then
    # A little-core run is not a measurement; record it and let the caller decide whether to keep it.
    echo "WARNING: bench process is in /abnormal (little cores only) - timings are throttled" >&2
  fi
  echo "started tag=$tag model=$model backend=$backend; waiting for $tag.done"
  local waited=0
  local deadline=$(( $(date +%s) + ${BENCH_TIMEOUT:-3600} ))
  local timed_out=0
  local died=0
  local last_pid="$pid"
  until sh_ "test -f /sdcard/Android/data/$PKG/files/llm/$tag.done" 2>/dev/null; do
    sleep 10
    waited=$((waited + 10))
    # A run whose process disappeared without writing .done was killed (SDHMS thermal kill, or the user).
    # Reporting that as a timeout would be wrong: it is a different failure with a different remedy.
    local now_pid
    now_pid="$(app_pid)"
    if [ -n "$last_pid" ] && [ -z "$now_pid" ]; then
      echo "process died mid-run after ${waited}s (was pid $last_pid): no .done written" >&2
      died=1
      break
    fi
    [ -n "$now_pid" ] && last_pid="$now_pid"
    if [ "$(date +%s)" -ge "$deadline" ]; then
      echo "TIMEOUT after ${waited}s waiting for $tag.done (partial results were flushed and are pulled below)" >&2
      timed_out=1
      break
    fi
  done
  if [ "$died" = 1 ]; then
    # Only the cause is reported here; the caller decides whether the partial rows count as a model failure.
    if grep -aq "Force stopping $PKG" "$logcat" 2>/dev/null; then
      local killer
      killer="$(grep -a "Force stopping $PKG" "$logcat" | tail -1 | grep -oE 'from pid [0-9]+' | awk '{print $3}')"
      echo "CAUSE: 'Force stopping $PKG from pid $killer' - pid $killer is $(sh_ "cat /proc/$killer/cmdline 2>/dev/null | tr -d '\0'" 2>/dev/null); rows before the kill are NOT model failures" >&2
    else
      echo "CAUSE: not found in logcat (no 'Force stopping' line)" >&2
    fi
    dismiss_sdhms
  fi
  if [ "$timed_out" = 1 ]; then
    # The service is a foreground service, so releasing the activity does not stop it: it would keep the
    # engine decoding (and the device hot) after this window closed, stealing the cores from whoever holds
    # the lock next. Results are already flushed per snippet, so killing it now loses only the current turn.
    sh_ "am force-stop $PKG"
  fi
  # The service writes the log, then the JSON; give the log a moment to flush before killing logcat.
  sleep 3
  kill "$logcat_pid" 2>/dev/null || true
  wait "$logcat_pid" 2>/dev/null || true
  release_foreground
  echo "finished tag=$tag in ${waited}s; logcat -> $logcat"
}

cmd_pull() {
  local tag="${1:?tag}"
  mkdir -p "$RESULTS"
  # The service writes to getExternalFilesDir("llm"), which `adb pull` can read without run-as.
  # A run killed before its first snippet completed never wrote a JSON at all, so a missing file is a
  # normal outcome of a timed-out window and must not abort the caller (it still wants the logcat).
  local got=0
  for ext in json log; do
    if "$ADB" -s "$(device)" pull "/sdcard/Android/data/$PKG/files/llm/$tag.$ext" "$RESULTS/$tag.$ext" 2>/dev/null; then
      got=$((got + 1))
    else
      echo "no $tag.$ext on device (run did not reach its first flush)" >&2
    fi
  done
  echo "pulled $got/2 files -> $RESULTS/$tag.{json,log}"
}

case "${1:-}" in
  install) cmd_install ;;
  push-inputs) cmd_push_inputs ;;
  push-model) cmd_push_model "${2:?name}" "${3:?path}" ;;
  run) shift; cmd_run "$@" ;;
  pull) cmd_pull "${2:?tag}" ;;
  *) sed -n '2,20p' "$0"; exit 1 ;;
esac
