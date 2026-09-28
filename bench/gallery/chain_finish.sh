#!/usr/bin/env bash
# Chain the second half of the Gallery capture behind the invocation that is already running.
#
# run_slices.sh is resumable (it counts the lines already in raw.jsonl and stops when the count
# reaches the target), but two invocations must NOT overlap: each acquires .locks/note10 per slice
# and releases it while cooling or waiting for the user, so a second invocation started early would
# ping-pong the lock and interleave two captures into one raw.jsonl. So this waits for the current
# process to exit before starting the next one, then runs the device/score/report/page phase.
#
# Usage: chain_finish.sh <tag> <pid-of-running-run> <remaining-slices>
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1

TAG="${1:?usage: chain_finish.sh <tag> <pid> <slices>}"
PID="${2:?}"
SLICES="${3:-8}"
LOG="bench/gallery/runs/${TAG}/chain.log"

echo "[chain] $(date '+%H:%M:%S') waiting for pid $PID (the first invocation) to exit" >> "$LOG"
while kill -0 "$PID" 2>/dev/null; do sleep 30; done
echo "[chain] $(date '+%H:%M:%S') pid $PID exited; raw=$(grep -c . "bench/gallery/runs/${TAG}/raw.jsonl" 2>/dev/null || echo 0)" >> "$LOG"

# Re-capture rows invalidated by a harness bug, BEFORE topping up: `--append` skips ids already
# present in raw.jsonl, so a case captured by an older build is never retried. `expand_panels()`
# (added 12:27) is what makes Gallery render the `Parameters: {...}` body of an executed-intent
# panel; rows taken before it have parameters_raw=null and would score as *empty arguments* -
# a harness artifact that understates the bar this project is measured against. recapture.py
# backs raw.jsonl up to raw.jsonl.dropped-<stamp> before dropping, so no evidence is lost.
STALE=$(/usr/bin/python3 bench/gallery/recapture.py --tag "$TAG" --scan 2>/dev/null | sed -n 's/^[0-9]* stale row(s) in .*: //p')
if [ -n "$STALE" ] && [ "$STALE" != "none" ]; then
  echo "[chain] $(date '+%H:%M:%S') dropping stale rows for re-capture: $STALE" >> "$LOG"
  /usr/bin/python3 bench/gallery/recapture.py --tag "$TAG" --ids "$STALE" >> "$LOG" 2>&1
fi

# `;` not `&&`: the capture must still be scored and written up if the run itself exits non-zero
# (e.g. it stopped because the device cap dropped below the frozen prompts).
bench/gallery/run_slices.sh "$TAG" "$SLICES" >> "$LOG" 2>&1
echo "[chain] $(date '+%H:%M:%S') capture phase done; raw=$(grep -c . "bench/gallery/runs/${TAG}/raw.jsonl" 2>/dev/null || echo 0)" >> "$LOG"

bench/gallery/finish_gallery.sh "$TAG" >> "$LOG" 2>&1
echo "[chain] $(date '+%H:%M:%S') finish phase done" >> "$LOG"
tail -30 "$LOG"
