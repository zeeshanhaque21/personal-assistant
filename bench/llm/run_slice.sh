#!/usr/bin/env bash
# Runs ONE bench config under a bounded device window and releases the lock afterwards.
#
#   ./bench/llm/run_slice.sh <model> <cpu|gpu> <tag> [extra am start args...]
#
# Why a wrapper instead of run_bench.sh directly:
#   * the Note 10+ is shared, so a run must hold `.locks/note10` for at most 20 min and must always release it,
#     including when the run times out or the script is interrupted;
#   * every turn must be output-bounded (`--ei maxOutputToken`) - MiniCPM5-2B never emits EOS after a tool
#     call, and an unbounded turn was measured still decoding 22 min in, with all 10 snippets pending.
#
# Defaults, override via env: SLICE_SECS=900 (device window), MAX_OUTPUT=512, MAX_SNIPPETS=10.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="$ANDROID_HOME/platform-tools/adb"
LOCK="$REPO/.locks/note10"
OWNER="LlmRuntimeSpike bench/llm/run_slice.sh $*"

SLICE_SECS="${SLICE_SECS:-900}"
MAX_OUTPUT="${MAX_OUTPUT:-512}"
MAX_SNIPPETS="${MAX_SNIPPETS:-10}"

device() { "$ADB" devices -l | awk '/model:SM_N975U1/ {print $1; exit}'; }

release() {
  if [ -f "$LOCK/owner" ] && grep -q "LlmRuntimeSpike" "$LOCK/owner" 2>/dev/null; then
    rm -rf "$LOCK"
    echo "released $LOCK"
  fi
}
trap release EXIT INT TERM

if [ -d "$LOCK" ]; then
  echo "BUSY: $LOCK held by: $(cat "$LOCK/owner" 2>/dev/null)" >&2
  exit 3
fi
mkdir -p "$LOCK"
printf '%s %s %s\n' "$OWNER" "$(date +%s)" "$$" >"$LOCK/owner"
echo "acquired $LOCK ($$)"

D="$(device)"
if [ -z "$D" ]; then
  echo "no Note 10+ attached" >&2
  exit 4
fi

# Keyguard forces every app process into the little-core cpuset; record it so a throttled run is explainable.
#
# This must come from `dumpsys trust`: `dumpsys window | grep -c mDreamingLockscreen=true` reports 0 while the
# device is PIN-locked, so it is a false negative. And `grep -c` exits 1 on a zero count, which under `set -e`
# aborted this script before it reached the bench - hence the explicit `|| true` on both reads.
locked_state() { # 1 when the device is locked (bouncer up), 0 otherwise
  local out
  out="$("$ADB" -s "$D" shell "dumpsys trust | grep -oE 'deviceLocked=[0-9]' | head -1" 2>/dev/null | tr -d '\r')" || true
  printf '%s' "${out#deviceLocked=}"
}
LOCKED="$(locked_state)"
[ -n "$LOCKED" ] || LOCKED="unknown"
# `batt_temp` reads -200 on this device (invalid) and `/sys/class/power_supply/battery/temp` disagrees with the
# thermal service, so every temperature here comes from `dumpsys thermalservice`, which reports each zone in C.
temps() {
  "$ADB" -s "$D" shell "dumpsys thermalservice | grep -oE 'mName=(AP|BAT|SKIN), mStatus=[0-9]+|mValue=[0-9.]+' " 2>/dev/null | tr -d '\r'
}
zone() { # zone <NAME>
  # Whole-line match: `grep -B1 mName=$1` returns the *previous* zone's line, and the line before AP is
  # SUBBAT, which reads 0.0 on this device - a 0.0 would pass every gate while the SoC is at 48 C.
  "$ADB" -s "$D" shell "dumpsys thermalservice | grep -oE 'mValue=[0-9.]+, mType=[0-9]+, mName=$1,' | head -1 | grep -oE 'mValue=[0-9.]+' | cut -d= -f2" 2>/dev/null | tr -d '\r'
}
TEMP="$(zone AP)"
echo "conditions: keyguard=$LOCKED apTempC=$TEMP"

# conditions.tsv and thermal.tsv are the run's provenance: summary.py renders both, and without them a row
# cannot be told apart from one measured on a cold, unlocked device. One conditions row per lock acquisition.
RESULTS="$REPO/bench/llm/results"
mkdir -p "$RESULTS"
if [ ! -f "$RESULTS/conditions.tsv" ]; then
  printf 'tag\tmodel\tbackend\tstartTempC\tendTempC\tstartUtc\n' >"$RESULTS/conditions.tsv"
fi
START_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
printf '%s\t%s\t%s\t%s\t\t%s\n' "$3" "$1" "$2" "$TEMP" "$START_UTC" >>"$RESULTS/conditions.tsv"

# Sampled every 30 s for as long as the slice runs: battery, AP and the two hottest CPU zones, because a
# single start/end pair hides the throttling that happens *inside* the window. Values are milli-C, matching
# the rows already in thermal.tsv.
if [ ! -f "$RESULTS/thermal.tsv" ]; then
  printf 'utc\tbatteryC\tgpuss0C\tcpu00C\tcpu17C\n' >"$RESULTS/thermal.tsv"
fi
sample() {
  local bat ap cpu0 cpu7
  bat="$(zone BAT)"; ap="$(zone AP)"
  cpu0="$("$ADB" -s "$D" shell "cat /sys/class/thermal/thermal_zone*/temp" 2>/dev/null | tr -d '\r' | head -1)"
  cpu7="$("$ADB" -s "$D" shell "cat /sys/class/thermal/thermal_zone*/temp" 2>/dev/null | tr -d '\r' | sed -n '4p')"
  # milli-C for the sysfs zones, and the same scale for the thermalservice zones so one column means one thing.
  printf '%s\t%s\t%s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
    "${bat:+$(printf '%.0f' "$(echo "$bat * 1000" | bc -l)")}" \
    "${ap:+$(printf '%.0f' "$(echo "$ap * 1000" | bc -l)")}" "${cpu0:-}" "${cpu7:-}"
}
(
  while :; do
    sample >>"$RESULTS/thermal.tsv" 2>/dev/null || true
    sleep 30
  done
) &
THERMAL_PID=$!
# The sampler must die with the slice whatever happens; `release` is the one path that always runs.
trap 'kill "$THERMAL_PID" 2>/dev/null || true; release' EXIT INT TERM

BENCH_TIMEOUT="$SLICE_SECS" "$REPO/bench/llm/run_bench.sh" run "$1" "$2" "$3" \
  --ei maxOutputToken "$MAX_OUTPUT" --ei maxSnippets "$MAX_SNIPPETS" "${@:4}"
"$REPO/bench/llm/run_bench.sh" pull "$3"
# The end temperature closes the conditions row: a run that started cool and ended hot is a different
# measurement from one that held its temperature, and only the pair shows which happened.
END_TEMP="$(zone AP)"
/usr/bin/python3 - "$RESULTS/conditions.tsv" "$3" "$END_TEMP" <<'PY'
import sys
path, tag, end = sys.argv[1], sys.argv[2], sys.argv[3]
lines = open(path).read().splitlines()
out = []
for line in lines:
    f = line.split("\t")
    if len(f) == 6 and f[0] == tag and f[4] == "":
        f[4] = end
        line = "\t".join(f)
    out.append(line)
open(path, "w").write("\n".join(out) + "\n")
PY
echo "slice done: $3 (keyguard=$LOCKED apTempC=$TEMP->$END_TEMP)"
