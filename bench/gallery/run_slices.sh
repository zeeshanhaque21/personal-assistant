#!/usr/bin/env bash
# Drive one Gallery baseline run in <=20-minute lock slices, releasing .locks/note10 between them.
#
# Why a wrapper: every case is a cold-start GPU run and the Note 10+ is shared, so the run has to
# interleave with other agents instead of holding the device for an hour. The lock is created
# immediately before a slice and removed immediately after; it is never deleted while another
# agent owns it (the owner file is checked, not just the directory).
#
# The lock is held for at most SLICE_DEADLINE seconds (17 min, inside the 20-min rule). A case is
# only *started* when the slice can still afford its full CASE_TIMEOUT, so a timeout in the record
# is always attributable to the model and never to the slice boundary (a case started with a
# clamped timeout is what produced smoke1's bogus 600 s row). The slice may therefore end with
# budget unused, which is the correct trade: the run is resumable, a wrong number is not.
#
# CASE_TIMEOUT is a cap, not a cost - wait_for_completion returns the moment Gallery re-enables
# Send - so the cap is set from the measured worst case instead of the 600 s used for the
# deliberately over-budget smoke probes. Derivation: the only real long-prompt datapoints are
# 611.4 s and 644.2 s, both *input_too_long* rejections (fail-fast), so they are upper bounds on
# rejection latency, not on a healthy case; a healthy 2675-token case must emit a tool call inside
# the window. 420 s leaves >= 2 cases per 1020 s slice even in that worst case, so 33 cases fit
# ~17 slices rather than 33, while still allowing 6x the ~70 s cold-start load.
#
# Battery/temperature are checked before every slice and logged to runs/<tag>/slices.log. The
# harness refuses (rc=4) below 20% battery, above --max-temp (default 48.0 C = this unit's measured
# 44.4 C idle floor + 3.6), or at thermal status >= 3.
#
# The prompts sent are the frozen bytes in selected_prompts.jsonl, not prompts re-built from the
# cases: Gallery's real input cap is maxTokens 4000 *shared with its own output*
# ("Input token ids are too long ... 4578 >= 4000"), so the selection cuts each case to the
# measured input budget and records the window offsets + sha. P3 must replay those exact bytes.
#
# Usage:
#   bench/gallery/run_slices.sh <tag> [max_slices]
#
# Finishes by converting the captures to score.py predictions and scoring them.

set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1

TAG="${1:?usage: run_slices.sh <tag> [max_slices]}"
MAX_SLICES="${2:-24}"
LOCK=".locks/note10"
IDS="bench/gallery/selected_cases.txt"
RUN_DIR="bench/gallery/runs/${TAG}"
RAW="$RUN_DIR/raw.jsonl"
LOG="$RUN_DIR/slices.log"
SLICE_CASES="${SLICE_CASES:-6}"
# 16 min, inside the 20-min lock rule. The case loop's budget is only part of the hold: device
# prep, the maxTokens probe and the two skill verifications (~180 s measured) run before it and
# are not charged to --deadline-s, so 1020 s would put the lock at ~20 min exactly. 960 leaves
# ~19 min total. Overridable for a re-measured device.
SLICE_DEADLINE="${SLICE_DEADLINE:-960}"
#: AP temperature the device must fall to before a slice takes the lock. Measured: the capture
#: pauses at 45 C and the SoC climbs ~5 C per case, so starting a slice at 45 C wastes the first
#: case. 43 C leaves a 2 C margin. Cooling happens with the lock NOT held; bounded to 10 min.
COOL_TARGET="${COOL_TARGET:-43}"
CASE_TIMEOUT="${CASE_TIMEOUT:-420}"   # per-case cap; see the derivation in the header
#: Gallery's effective maxTokens (total sequence budget: input + output). Override after measuring
#: the on-device slider with: MAX_TOKENS=... bench/gallery/run_slices.sh <tag>
MAX_TOKENS="${MAX_TOKENS:-4000}"
SYS_TOKENS=813               # Gallery's own system prompt + 9 skill descriptions, measured
OUTPUT_RESERVE=512
# The prompts are FROZEN at selection.json's input budget, not re-derived from the maxTokens
# slider: raising the slider changes Gallery's cap, not our frozen bytes. Deriving it here would
# also write a budget into meta.json that no prompt was actually cut to (4000-813-512 = 2675 while
# the frozen windows hold 1700). Read the real figure from the selection instead.
CONTEXT_TOKENS="${CONTEXT_TOKENS:-$(/usr/bin/python3 -c 'import json;print(json.load(open("bench/gallery/selection.json"))["input_budget_tokens"])')}"
#: Overridable so the re-frozen prompt set can be named without editing the script. The budget
#: MUST match the set the prompts were frozen against: selected_prompts.jsonl holds the exact
#: bytes P3 has to replay, and the harness sends them verbatim, so a stale set here would run a
#: different experiment from the one selection.json describes.
PROMPTS="${PROMPTS:-bench/gallery/selected_prompts.jsonl}"
MAX_TEMP="${MAX_TEMP:-48.0}"
SERIAL="adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp"
#: The Pixel 7 Pro is also on wireless adb and carries the user's own app.notebuddy,
#: so a bare `adb` is a live hazard: pin the serial for this whole process too.
export ANDROID_SERIAL="$SERIAL"
PY=/usr/bin/python3

mkdir -p "$RUN_DIR"
want=$(grep -c . "$IDS")
echo "[slices] tag=$TAG want=$want cases (ids: $IDS)"
echo "[slices] maxTokens=$MAX_TOKENS - sys=$SYS_TOKENS - reserve=$OUTPUT_RESERVE -> input budget $CONTEXT_TOKENS tok"
echo "[slices] per-case timeout ${CASE_TIMEOUT}s, slice deadline ${SLICE_DEADLINE}s, max $SLICE_CASES cases/slice"
[ -f "$PROMPTS" ] || { echo "[slices] FATAL: $PROMPTS missing; run select_cases.py first" >&2; exit 2; }

health() {
  # Battery + thermal, plus two device hazards measured on 2026-09-27 (RESULTS.md section 14):
  # the system force-closed Calendar for overheating, and the unit was fast-charging. The 8
  # calendar_event cases are verified through Calendar's UI, so a killed Calendar would fail them
  # for a non-model reason; charging is a heat source that fights the 48 C guard. Both are logged
  # at every slice boundary so a stall is attributable rather than silently scored against the model.
  #
  # ap= is the SoC sensor Samsung Device Health actually watches: it force-stops apps at AP 48-58 C
  # and leaves a modal dialog that steals focus, after which every later case dies at ~60 s. The
  # battery sensor alone would miss it (this unit idles at 44.4 C battery), so AP is read separately.
  local batt cal chg ap
  batt=$(adb -s "$SERIAL" shell "dumpsys battery | grep -E 'level:|temperature:|AC powered:'" 2>/dev/null \
           | tr -d '\r' | paste -sd' ' -)
  # `pm list packages <filter>` honours only one filter, so count both calendar packages by
  # grepping the full list: this unit has Samsung Calendar + AOSP's calendar provider and no
  # com.google.android.calendar, so a single-filter check reports a false MISSING.
  cal=$(adb -s "$SERIAL" shell "pm list packages" 2>/dev/null | tr -d '\r' \
          | grep -c -E 'com\.samsung\.android\.calendar|com\.android\.providers\.calendar')
  chg=$(adb -s "$SERIAL" shell "dumpsys deviceidle | grep -m1 -i charging" 2>/dev/null | tr -d '\r')
  ap=$(adb -s "$SERIAL" shell "dumpsys thermalservice" 2>/dev/null | tr -d '\r' \
        | sed -n 's/.*mValue=\([0-9.]*\), mType=[0-9]*, mName=AP.*/\1/p' | head -1)
  printf '%s calendar_pkgs:%s ap:%sC %s' "$batt" "$cal" "${ap:-?}" "$chg"
}

ap_temp() {  # SoC temperature, empty when unreadable
  adb -s "$SERIAL" shell "dumpsys thermalservice" 2>/dev/null | tr -d '\r' \
    | sed -n 's/.*mValue=\([0-9.]*\), mType=[0-9]*, mName=AP.*/\1/p' | head -1
}

ap_guard() {  # 0 = safe to start a case, 1 = too hot (SDHMS kill band), 2 = sensor unreadable
  local t; t=$(ap_temp)
  [ -z "$t" ] && return 2
  # integer compare: kills were only seen at AP 48-58 C, so 45 C is the start rule
  [ "${t%%.*}" -gt 45 ] && return 1
  return 0
}

clear_sdhms_dialog() {
  # After a thermal force-stop, SDHMS' "app was closed ... overheat" modal keeps focus while
  # mFocusedApp still reads the app, so the app is not top-app and gets killed again at ~60 s.
  # Never press BACK here (it leaves the modal up); tap the dialog's own OK node.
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
    echo "[slices] dismissed SDHMS thermal dialog via its OK node"
  else
    adb -s "$SERIAL" shell "input tap 359 859" >/dev/null 2>&1
    echo "[slices] dismissed SDHMS thermal dialog via fallback tap (359,859)"
  fi
  return 0
}

focus_ok() {  # 0 = our app holds focus; 1 = SDHMS or another app stole it
  local focus
  focus=$(adb -s "$SERIAL" shell "dumpsys window | grep -m1 mCurrentFocus" 2>/dev/null | tr -d '\r')
  case "$focus" in
    *com.sec.android.sdhms*) echo "[slices] FOCUS: SDHMS dialog on top - $focus"; return 1 ;;
    *com.google.ai.edge.gallery*) return 0 ;;
    "") return 0 ;;   # unreadable: do not block the run on a missing field
    *) echo "[slices] FOCUS: not Gallery - $focus"; return 1 ;;
  esac
}

device_present() {  # 0 = the Note 10+ is on the adb bus; 1 = dropped (wireless outage)
  adb devices 2>/dev/null | grep -q "$SERIAL"
}

for slice in $(seq 1 "$MAX_SLICES"); do
  have=0
  [ -f "$RAW" ] && have=$(grep -c . "$RAW")
  echo "[slices] slice $slice: $have/$want captured"
  if [ "$have" -ge "$want" ]; then
    echo "[slices] DONE ($have/$want)"
    break
  fi

  # ---- wait for the device, then acquire the lock -----------------------------------------
  # The Note 10+ is on wireless adb and has dropped off the bus entirely (mDNS advertisement
  # gone) while this run was queued; every slice-start command fails with "device not found"
  # when that happens, and a dropped device also kills whoever held the lock. So wait for the
  # device first, then for the lock, with no deadline: dying would waste the whole queue slot
  # on a transient outage that only the user can clear (the phone must be reconnected).
  dev_waited=0
  while ! device_present; do
    echo "[slices] Note 10+ not on adb (${dev_waited}s); waiting for the device to reconnect"
    sleep 30
    dev_waited=$((dev_waited + 30))
  done
  [ "$dev_waited" -gt 0 ] && echo "[slices] device back after ${dev_waited}s"

  # ---- cool BEFORE taking the lock ---------------------------------------------------------
  # Measured slice 1: AP climbs ~5 C per case (34.9 -> 47.4 C over three cases) and the capture
  # pauses at 45 C, so a slice started hot burns its first minutes cooling and then pays the
  # ~180 s device prep on top - all of it charged to the 20-min lock. The device sits idle
  # between slices anyway (the previous slice just released the lock), so wait here, where the
  # lock is not held. Bounded so a hot room cannot stall the queue forever; the capture's own
  # guard still runs under the lock.
  cool=0
  while :; do
    t=$(ap_temp)
    [ -z "$t" ] && break
    [ "${t%%.*}" -le "${COOL_TARGET:-43}" ] && break
    [ "$cool" -ge 600 ] && { echo "[slices] AP still ${t}C after ${cool}s; starting anyway (logged)"; break; }
    echo "[slices] pre-lock cooling: AP ${t}C > ${COOL_TARGET:-43}C (${cool}s, lock not held)"
    sleep 30
    cool=$((cool + 30))
    clear_sdhms_dialog || true
  done

  waited=0
  while [ -d "$LOCK" ]; do
    owner=$(cat "$LOCK/owner" 2>/dev/null || echo "unknown")
    echo "[slices] waiting for lock (owner: $owner), ${waited}s"
    sleep 20
    waited=$((waited + 20))
    # A holder whose device dropped is left orphaned-looking on purpose (LlmRuntimeSpike,
    # 2026-09-27: the phone fell off adb at 10:05 and killed its slice while it still owned the
    # lock). Never delete it; keep waiting for it to release normally.
    if [ "$waited" -ge 3600 ]; then
      echo "[slices] still waiting for lock after 1h (owner: $owner); continuing, not exiting" | tee -a "$LOG"
      waited=0
    fi
  done
  # Atomic acquire: a bare `mkdir` fails if the directory exists, whereas `mkdir -p` always
  # succeeds - so two runners could both pass the `while [ -d "$LOCK" ]` gate above and hold the
  # device at once (the Note 10+ is shared with KokoroAudioSet, LlmBenchRunner and DiarStreamSpike2).
  # Retry until we win the race; the loop above already waited for the holder to release.
  acquired=0
  while [ "$acquired" -eq 0 ]; do
    if mkdir "$LOCK" 2>/dev/null; then
      acquired=1
    else
      owner=$(cat "$LOCK/owner" 2>/dev/null || echo "unknown")
      echo "[slices] lost the acquire race (owner: $owner); retrying in 20s"
      sleep 20
    fi
  done
  printf 'user 501 - eval-gallery scored Gallery run %s @ %s\n' "$TAG" "$(date '+%H:%M:%S')" > "$LOCK/owner"

  # ---- run one slice ---------------------------------------------------------------------
  echo "[slices] $(date '+%H:%M:%S') slice $slice starting; device: $(health)" | tee -a "$LOG"
  # Keep the (already unlocked) screen awake. Display-only, no lock type or credential touched,
  # and never attempted while the keyguard is up.
  if adb -s "$SERIAL" shell "dumpsys trust" 2>/dev/null | grep -q "deviceLocked=1"; then
    echo "[slices] device is at the keyguard; releasing lock and waiting for the user to unlock" | tee -a "$LOG"
    grep -q "eval-gallery" "$LOCK/owner" 2>/dev/null && rm -rf "$LOCK"
    sleep 120
    continue
  fi

  # ---- SDHMS thermal guard (Main's rule): never start a case in the kill band --------------
  # Samsung Device Health force-stops apps at AP 48-58 C and leaves a focus-stealing dialog, so a
  # slice started on a hot SoC is killed mid-case and recorded as a model timeout. Wait for the SoC
  # to fall under 45 C instead, and clear any leftover dialog before anything is timed.
  clear_sdhms_dialog || true
  cool_waited=0
  while :; do
    ap_guard; ag_rc=$?
    [ "$ag_rc" -eq 0 ] && break
    if [ "$ag_rc" -eq 2 ]; then
      echo "[slices] AP sensor unreadable; proceeding on the battery guard only" | tee -a "$LOG"
      break
    fi
    if [ "$cool_waited" -ge 900 ]; then
      echo "[slices] AP still above 45C after ${cool_waited}s; releasing lock and pausing" | tee -a "$LOG"
      grep -q "eval-gallery" "$LOCK/owner" 2>/dev/null && rm -rf "$LOCK"
      sleep 600
      continue 2
    fi
    echo "[slices] AP $(ap_temp)C above the 45C SDHMS kill-band guard; cooling (${cool_waited}s)" | tee -a "$LOG"
    sleep 60
    cool_waited=$((cool_waited + 60))
    clear_sdhms_dialog || true
  done
  echo "[slices] thermal guard OK: AP $(ap_temp)C" | tee -a "$LOG"

  $PY bench/gallery/gallery_capture.py prepare \
      --out "$RUN_DIR/device_prep.json" 2>&1 | tee -a "$LOG"
  # A thermal kill during an earlier slice can leave Gallery unfocused even after the dialog is
  # gone; bring it forward so the first case is not measured against a backgrounded app.
  focus_ok || { echo "[slices] re-foregrounding Gallery" | tee -a "$LOG"; \
      adb -s "$SERIAL" shell "monkey -p com.google.ai.edge.gallery -c android.intent.category.LAUNCHER 1" >/dev/null 2>&1; \
      sleep 3; focus_ok || true; }
  # Item 3 evidence: read Gallery's own Max tokens field under the lock and screenshot it. The
  # run's input budget is derived from MAX_TOKENS, so this both records the value the UI actually
  # holds and catches a mismatch (a slider below MAX_TOKENS would reject the frozen prompts, which
  # the fail-fast input_too_long detector would then report for every case in slice 1).
  if [ "$slice" -eq 1 ]; then
    read_out=$($PY bench/gallery/maxtokens_probe.py --read \
        --shot "$RUN_DIR/maxtokens_before.png" 2>&1 | tee -a "$LOG") || true
    # The frozen prompts need the device cap to cover their own input budget plus Gallery's
    # system prompt and output reserve, or cases would be rejected as input_too_long for a reason
    # that is not the model's. The requirement is read from selection.json rather than hardcoded,
    # so re-selecting at a smaller measured budget does not trip a stale 4000 gate. The harness
    # does not set the slider (cmd_run only records the value), so verify it here instead of
    # discovering it 33 failed cases later.
    need=$($PY - <<'PYEOF' 2>/dev/null || echo 4000
import json
s = json.load(open("bench/gallery/selection.json"))
print(int(s.get("input_budget_tokens", 2675)) + 813 + 512)
PYEOF
)
    dev_cap=$(printf '%s\n' "$read_out" | sed -n 's/^== MAXTOKENS_VALUE \([0-9]\{3,6\}\).*/\1/p' | tail -1)
    echo "[slices] device Max tokens = ${dev_cap:-unknown} (frozen prompts need >= $need)"
    if [ -n "$dev_cap" ] && [ "$dev_cap" -lt "$need" ]; then
      echo "[slices] FATAL: device Max tokens $dev_cap < $need would reject every frozen prompt; releasing lock" >&2
      grep -q "eval-gallery" "$LOCK/owner" 2>/dev/null && rm -rf "$LOCK"
      exit 9
    fi
  fi
  $PY bench/gallery/gallery_capture.py run \
      --cases bench/actions/cases.jsonl \
      --ids-file "$IDS" \
      --tag "$TAG" --append \
      --prompts "$PROMPTS" \
      --max-tokens "$MAX_TOKENS" \
      --context-tokens "$CONTEXT_TOKENS" \
      --max-temp "$MAX_TEMP" \
      --timeout "$CASE_TIMEOUT" \
      --slice-size "$SLICE_CASES" \
      --deadline-s "$SLICE_DEADLINE" \
      --enable-email \
      --enable-reminder \
      --shots --shots-first 1 2>&1 | tee -a "$LOG"
  rc=${PIPESTATUS[0]}
  echo "[slices] $(date '+%H:%M:%S') slice $slice ended rc=$rc; device: $(health)" | tee -a "$LOG"
  # Surface device thermal kills separately from model failures: they are retried, never scored.
  tk=$($PY - "$RUN_DIR/meta.json" <<'PYEOF' 2>/dev/null
import json, sys
try:
    m = json.load(open(sys.argv[1]))
except Exception:
    print(""); raise SystemExit
ids = m.get("thermal_killed_ids") or []
print(f"{len(ids)} thermal kill(s) left unscored: {', '.join(ids)}" if ids else "")
PYEOF
)
  [ -n "$tk" ] && echo "[slices] $tk" | tee -a "$LOG"
  # Clear any dialog the kill left behind before the lock is released, so the next agent (and the
  # next slice) does not inherit a focus-stealing modal.
  clear_sdhms_dialog || true

  # ---- mid-run post to the progress page (once, after the first slice) --------------------
  if [ "$slice" -eq 1 ] && [ -f "$RAW" ]; then
    shot=$(ls "$RUN_DIR"/shots/*.png 2>/dev/null | head -1)
    numbers=$($PY - "$RAW" "$MAX_TOKENS" <<'PYEOF'
import json, sys, collections
rows = [json.loads(l) for l in open(sys.argv[1]) if l.strip()]
reasons = collections.Counter(r.get("stop_reason") for r in rows)
calls = sum(len(r.get("actions") or []) for r in rows)
print(f"mid-run: {len(rows)} cases captured at maxTokens {sys.argv[2]}, {calls} action calls, "
      f"stop reasons {dict(reasons)}; scoring runs after the last slice")
PYEOF
)
    echo "[slices] page: $numbers" | tee -a "$LOG"
    # A failed progress-page post must not abort the run: the score is the deliverable and the
    # lock has already been paid for. Report and carry on.
    $PY .progress/update.py eval-gallery --state running --agent GalleryRunner2 \
        --numbers "$numbers" ${shot:+--screenshot "$shot"} 2>&1 | tee -a "$LOG" \
        || echo "[slices] WARNING: progress-page post failed (rc=$?); continuing" | tee -a "$LOG"
  fi

  # ---- release ---------------------------------------------------------------------------
  if grep -q "eval-gallery" "$LOCK/owner" 2>/dev/null; then
    rm -rf "$LOCK"
    echo "[slices] released lock (rc=$rc)"
  else
    echo "[slices] NOT releasing: lock owner changed to $(cat "$LOCK/owner" 2>/dev/null)" >&2
  fi

  if [ "$rc" -eq 4 ]; then
    echo "[slices] paused by health guard; sleeping 10 min before retrying"
    sleep 600
  fi
done

have=0
[ -f "$RAW" ] && have=$(grep -c . "$RAW")
echo "[slices] captured $have/$want; converting + scoring"
$PY bench/gallery/gallery_capture.py convert --tag "$TAG" 2>&1 | tee -a "$LOG"
$PY bench/gallery/gallery_capture.py score --tag "$TAG" 2>&1 | tee -a "$LOG"
$PY bench/gallery/gallery_capture.py report --tag "$TAG" \
    --out "bench/gallery/runs/${TAG}/report.md" 2>&1 | tee -a "$LOG"
# Item 5's deliverable: the generated tables go into RESULTS.md. The splice refuses a mocked or
# unscored run, and a failure here must not discard the score that was just produced.
$PY bench/gallery/splice_results.py "$TAG" 2>&1 | tee -a "$LOG" || true

# ---- final post to the progress page: the score itself ------------------------------------
# Item 5 wants the overall score and the false-action rate on the page, not just mid-run counts.
# `--state running` and no `--done`: only Main closes the item.
if [ -f "$RUN_DIR/score_report_h2h.json" ]; then
  numbers=$($PY - "$RUN_DIR" "$MAX_TOKENS" "$have" "$want" <<'PYEOF'
import json, pathlib, sys
run = pathlib.Path(sys.argv[1])
s = json.loads((run / "score_report_h2h.json").read_text())["summary"]
print(f"Gallery head-to-head ({sys.argv[3]}/{sys.argv[4]} cases, maxTokens {sys.argv[2]}): "
      f"type F1 {s['type_f1']:.3f}, argument accuracy {s['arg_accuracy']:.3f}, "
      f"false-action rate {s['false_action_rate']:.3f}, "
      f"date accuracy {s['date_accuracy']:.3f} ({s['date_pairs']} datetime args), "
      f"tool-call validity {s['validity']:.3f}")
PYEOF
)
  echo "[slices] page(final): $numbers" | tee -a "$LOG"
  shot=$(ls "$RUN_DIR"/shots/*.png 2>/dev/null | tail -1)
  $PY .progress/update.py eval-gallery --state running --agent GalleryRunner2 \
      --numbers "$numbers" ${shot:+--screenshot "$shot"} 2>&1 | tee -a "$LOG"
fi
