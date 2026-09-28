#!/usr/bin/env bash
# Re-freeze the Gallery selection against a *confirmed* corpus and arm the scored run.
#
# Usage: refreeze_and_arm.sh <expected_corpus_sha16> [tag] [max_slices]
#
# Nothing is armed unless every gate passes, so a stale or leaky corpus cannot start a run:
#   1. corpus sha16 equals the sha the lead confirmed
#   2. check_ordering.py: no leaky case anywhere in the corpus
#   3. select_cases.py: emits >=30 cases and its own ordering gate passes (exit 2 = refuse)
#   4. verify_selection.py: every pin (corpus sha, prompt sha, excerpt sha, budget) matches
#   5. selection.json pins exactly the confirmed sha
# The run and its mid-run poster are then started detached, logging under bench/gallery/logs/.
set -euo pipefail

cd "$(dirname "$0")/../.."   # repo root
G=bench/gallery
PY=/usr/bin/python3

EXPECT="${1:?expected corpus sha16 required}"
TAG="${2:-h2h-v3}"
SLICES="${3:-24}"

sha="$(/usr/bin/python3 -c "import hashlib,pathlib;print(hashlib.sha256(pathlib.Path('bench/actions/cases.jsonl').read_bytes()).hexdigest()[:16])")"
echo "[arm] corpus sha16 = $sha (expected $EXPECT)"
if [ "$sha" != "$EXPECT" ]; then
  echo "[arm] REFUSED: corpus sha does not match the confirmed sha; not re-freezing, not arming"
  exit 1
fi

echo "[arm] gate: ordering census"
"$PY" "$G/check_ordering.py" | tail -1

echo "[arm] gate: re-freeze selection"
"$PY" "$G/select_cases.py" || { echo "[arm] REFUSED: select_cases.py rejected the corpus"; exit 2; }

echo "[arm] gate: verify pins"
"$PY" "$G/verify_selection.py" | tail -12

pin="$("$PY" -c "import json;print(json.load(open('$G/selection.json'))['cases_sha256_16'])")"
if [ "$pin" != "$EXPECT" ]; then
  echo "[arm] REFUSED: selection.json pins $pin, expected $EXPECT"
  exit 3
fi
n="$("$PY" -c "import json;print(json.load(open('$G/selection.json'))['n_cases'])")"
echo "[arm] frozen: $n cases, pin $pin"

# Snapshot the exact frozen inputs beside the captures. The captures are only re-scorable against
# a later ground-truth revision while the *prompt bytes* are unchanged, so the bytes and their
# shas must outlive any later re-freeze of the shared selected_prompts.jsonl (which is overwritten
# in place). This is what lets Main re-score without re-running the device.
mkdir -p "$G/runs/$TAG/frozen"
cp "$G/selection.json" "$G/selected_prompts.jsonl" "$G/selected_cases.txt" "$G/runs/$TAG/frozen/"
( cd "$G/runs/$TAG/frozen" && shasum -a 256 selection.json selected_prompts.jsonl selected_cases.txt > SHA256SUMS )
echo "[arm] frozen inputs snapshotted to $G/runs/$TAG/frozen (see SHA256SUMS)"

if [ -n "${DRY_RUN:-}" ]; then
  echo "[arm] DRY_RUN=1 - gates passed, would launch:"
  echo "[arm]   bash $G/await_unlock.sh $TAG $SLICES 240"
  echo "[arm]   $PY $G/midrun_post.py --tag $TAG --min-cases 3 --max-wait-s 21600"
  echo "[arm] DRY-RUN OK tag=$TAG cases=$n pin=$pin"
  exit 0
fi

# Replace any stale instance so two runners can never share the device.
pkill -f "await_unlock.sh $TAG" 2>/dev/null || true
pkill -f "run_slices.sh $TAG" 2>/dev/null || true
pkill -f "midrun_post.py --tag $TAG" 2>/dev/null || true
mkdir -p "$G/logs"

# await_unlock.sh is the real end-to-end driver: it waits for the keyguard, pins the screen on,
# runs the maxTokens highest-first ladder (item 3), then calls run_slices.sh with the measured
# value (which scores, splices RESULTS.md, and posts the page). Launching it detached makes the
# whole scored run survive without an agent watching it.
echo "[arm] starting await_unlock.sh $TAG $SLICES (detached)"
nohup bash "$G/await_unlock.sh" "$TAG" "$SLICES" 240 >> "$G/logs/arm_$TAG.log" 2>&1 &
disown

echo "[arm] starting mid-run poster (detached)"
nohup "$PY" "$G/midrun_post.py" --tag "$TAG" --min-cases 3 --max-wait-s 21600 \
  >> "$G/logs/arm_${TAG}_post.log" 2>&1 &
disown

sleep 2
echo "[arm] live:"
ps -eo pid,args | grep -E "await_unlock.sh $TAG|run_slices.sh $TAG|midrun_post.py --tag $TAG" | grep -v grep | cut -c1-100
echo "[arm] ARMED tag=$TAG cases=$n pin=$pin"
