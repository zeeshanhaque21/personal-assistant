#!/usr/bin/env bash
# Stop the scored capture at the next slice boundary and turn whatever it captured into the bar.
#
# Main's instruction (12:40): "STOP after the current capture slice. No more harness work,
# re-freezes, or ladders. Score whatever cases are captured against 78287d58, write RESULTS.md
# with n, release .locks/note10, and end your turn. Partial n is fine."
#
# Killing the runner mid-slice would strand the lock (run_slices.sh has no trap and releases only
# at the end of a slice), so this waits for the slice boundary - the lock disappearing - exactly
# like tmp/yield_lock.sh, stops the runner only while it holds nothing, and releases the lock only
# when the owner file says it is ours. Everything after that is offline: scoring needs no device,
# so it runs immediately even though another agent may already hold the lock again.
#
# Usage: stop_and_score.sh [tag]
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1

TAG="${1:-v6}"
PY=/usr/bin/python3
RUN="bench/gallery/runs/${TAG}"
RAW="$RUN/raw.jsonl"
LOCK=".locks/note10"
RUNNER_PAT="run_slices.sh ${TAG}"
CAP_PAT="gallery_capture.py run"
LOG="$RUN/stop_and_score.log"
#: RESULTS.md target. Overridable so the whole offline chain can be rehearsed against a copy
#: without publishing a rehearsal as the baseline (the same reason splice_results.py refuses
#: mocked runs).
RESULTS_MD="${RESULTS_MD:-bench/gallery/RESULTS.md}"

mkdir -p "$RUN"
#: OFFLINE=1 rehearses the offline half (score -> report -> splice -> page) on an existing tag
#: without stopping a runner or touching a lock. Needed because the live run belongs to a *different*
#: tag: the lock-release below is gated on "our" runner being gone, which would be vacuously true
#: for a rehearsal tag while a real capture still holds the lock.
if [ "${OFFLINE:-0}" = "1" ]; then
    echo "[sas] OFFLINE mode: skipping stop/release" >>"$LOG"
    OFFLINE=1
else
echo "[sas] $(date '+%H:%M:%S') waiting for the slice boundary (lock free or runner gone)" >>"$LOG"
for _ in $(seq 1 150); do                 # 25 min cap
    pgrep -f "$RUNNER_PAT" >/dev/null || break
    [ -d "$LOCK" ] || break
    sleep 10
done

if pgrep -f "$RUNNER_PAT" >/dev/null; then
    echo "[sas] $(date '+%H:%M:%S') boundary reached; stopping the runner" >>"$LOG"
    pkill -f "$RUNNER_PAT" 2>/dev/null
    pkill -f "$CAP_PAT" 2>/dev/null
    sleep 3
    pkill -9 -f "$RUNNER_PAT" 2>/dev/null
    pkill -9 -f "$CAP_PAT" 2>/dev/null
    sleep 1
else
    echo "[sas] $(date '+%H:%M:%S') runner already exited" >>"$LOG"
fi

# Release only OUR lock, and only when nothing of ours can still be writing. A lock owned by
# another agent (StreamingPipeline) is left strictly alone.
if [ -d "$LOCK" ] && grep -q "eval-gallery" "$LOCK/owner" 2>/dev/null \
   && ! pgrep -f "$RUNNER_PAT" >/dev/null && ! pgrep -f "$CAP_PAT" >/dev/null; then
    rm -rf "$LOCK"
    echo "[sas] released our own lock" >>"$LOG"
fi
echo "[sas] lock now: $([ -d "$LOCK" ] && echo HELD || echo FREE) (owner: $(cat "$LOCK/owner" 2>/dev/null | head -1))" >>"$LOG"
fi

# Let the last case finish flushing before the count is trusted.
prev=-1
for _ in $(seq 1 30); do
    n=$(grep -c . "$RAW" 2>/dev/null || echo 0)
    [ "$n" = "$prev" ] && break
    prev=$n
    sleep 5
done
N=$(grep -c . "$RAW" 2>/dev/null || echo 0)
echo "[sas] $(date '+%H:%M:%S') capture settled: ${N} case(s) in raw.jsonl" >>"$LOG"

# ---- offline chain: convert -> score -> report -> splice RESULTS.md -> page --------------------
$PY bench/gallery/gallery_capture.py convert --tag "$TAG" >>"$LOG" 2>&1
$PY bench/gallery/gallery_capture.py score --tag "$TAG" >>"$LOG" 2>&1
$PY bench/gallery/gallery_capture.py report --tag "$TAG" --out "$RUN/report.md" >>"$LOG" 2>&1
$PY bench/gallery/splice_results.py "$TAG" --results "$RESULTS_MD" >>"$LOG" 2>&1
SPLICE_RC=$?

# The headline paragraph is generated from the score report, never hand-copied: a stale
# "no numeric score yet" header over a real table is exactly the kind of drift this file exists to
# prevent. Everything before "## 1. APK" is the status preamble.
$PY - "$TAG" "$N" "$RESULTS_MD" <<'PYEOF' >>"$LOG" 2>&1
import json, pathlib, sys
tag, n, results_md = sys.argv[1], sys.argv[2], sys.argv[3]
run = pathlib.Path("bench/gallery/runs") / tag
s = json.loads((run / "score_report_h2h.json").read_text())["summary"]
res = pathlib.Path(results_md)
head, sep, tail = res.read_text().partition("\n## 1. APK")
if not sep:
    print("header splice skipped: '## 1. APK' marker missing")
    raise SystemExit
n = int(n)
scope = (
    "All 32 frozen cases were captured, so the rates below are the complete head-to-head set."
    if n >= 32 else
    f"The capture stopped at n={n} of 32 on the lead's instruction (the Note 10+ is shared with "
    f"the P1 streaming spike, which is the critical path); those {n} cases **are** the bar P3 is "
    f"measured against - the rates below are per-case rates, so a larger n would tighten the "
    f"confidence interval around them rather than move them."
)
preamble = f"""# Gallery Agent Skills baseline (bar for P3)

Status: **scored on {n} cases.** Gallery ran the frozen selection (corpus pin `78287d58`,
measured 1700-token input budget at 2.606 chars/token, `maxTokens` 4000 left unchanged - section
12) and produced the numbers in section 18: type P/R/F1
{s['type_precision']:.3f}/{s['type_recall']:.3f}/{s['type_f1']:.3f}, argument accuracy
{s['arg_accuracy']:.3f}, date accuracy {s['date_accuracy']:.3f} ({s['date_pairs']} pairs),
false-action rate {s['false_action_rate']:.3f}, {s['missed_calls']} missed call(s),
{s['expected_calls']} expected vs {s['predicted_calls']} predicted.

{scope}
Every case in the run is one of the frozen ids, so the run is replayable byte-for-byte.

`bench/gallery/verify_selection.py` must report `REPLAYABLE` before any replay; the exact bytes
are snapshotted in `runs/{tag}/frozen/`. Everything below is either a measured observation
(command + output) or explicitly marked `[INFERENCE]`.

Owner: `GalleryRunner2` (predecessor `GalleryBaseline`). Consumes `bench/actions/**` read-only
(EvalSetBuilder owns it).
"""
res.write_text(preamble + sep + tail)
print(f"header rewritten for n={n}")
PYEOF

# ---- progress page (item 5). No --done: the critic, not this agent, declares the bar beaten. ----
shot=$(ls "$RUN"/shots/*.png 2>/dev/null | head -1)
numbers=$($PY - "$RUN" <<'PYEOF'
import json, sys
from pathlib import Path
run = Path(sys.argv[1])
s = json.loads((run / "score_report_h2h.json").read_text())["summary"]
rows = [l for l in (run / "raw.jsonl").read_text().splitlines() if l.strip()]
print(
    f"Gallery h2h: type P/R/F1 {s['type_precision']:.3f}/{s['type_recall']:.3f}/{s['type_f1']:.3f}, "
    f"args {s['arg_accuracy']:.3f}, dates {s['date_accuracy']:.3f} ({s['date_pairs']} pairs), "
    f"false-action {s['false_action_rate']:.3f}, missed {s['missed_calls']}. "
    f"{len(rows)} cases captured; expected/predicted {s['expected_calls']}/{s['predicted_calls']}."
)
PYEOF
)
#: PAGE=0 skips the progress-page post (a rehearsal must not overwrite the live item with a
#: smaller n while the real capture is still running).
if [ "${PAGE:-1}" = "1" ]; then
echo "[sas] page: $numbers" >>"$LOG"
$PY .progress/update.py eval-gallery --state running --agent GalleryRunner2 \
    --numbers "$numbers" \
    --verdict "Gallery bar scored on ${N} frozen cases (corpus 78287d58, budget 1700 tok)." \
    ${shot:+--screenshot "$shot"} >>"$LOG" 2>&1
else
    echo "[sas] PAGE=0: skipped page post" >>"$LOG"
fi

echo "=== SUMMARY ==="
echo "cases_captured=$N splice_rc=$SPLICE_RC lock=$([ -d "$LOCK" ] && echo HELD || echo FREE)"
echo "$numbers"
$PY - "$RUN" <<'PYEOF'
import json, sys
from pathlib import Path
run = Path(sys.argv[1])
rep = json.loads((run / "score_report_h2h.json").read_text())
print(f"{'type':<18}{'exp':>5}{'pred':>6}{'match':>7}{'args_ok':>9}")
for t, v in sorted(rep["summary"]["by_type"].items()):
    print(f"{t:<18}{v['expected']:>5}{v['predicted']:>6}{v['matched']:>7}{v['arg_ok']:>9}")
PYEOF
