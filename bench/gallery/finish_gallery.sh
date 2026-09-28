#!/usr/bin/env bash
# Final phase for the Gallery baseline run: record the on-device maxTokens (brief item 3), score,
# render the markdown tables, and post the numbers to the progress page.
#
# Separate from run_slices.sh because it needs the device UI (the settings dialog) and the capture
# does not: doing both in one process would have the probe fighting the run for the foreground.
#
# Usage: bench/gallery/finish_gallery.sh <tag>
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1

TAG="${1:?usage: finish_gallery.sh <tag>}"
LOCK=".locks/note10"
SERIAL="adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp"
export ANDROID_SERIAL="$SERIAL"
PY=/usr/bin/python3
RUN_DIR="bench/gallery/runs/${TAG}"
LOG="$RUN_DIR/finish.log"
mkdir -p "$RUN_DIR"
: > "$LOG"

echo "[finish] $(date '+%H:%M:%S') tag=$TAG" | tee -a "$LOG"

# ---- 1. on-device maxTokens (item 3 evidence) ------------------------------------------------
# The capture is done, so the lock is normally free; reclaim it only if this agent owns it. The
# value is READ from the live settings dialog (the run's meta.json only records the CLI arg, which
# is not the same claim). --set is attempted but never fatal: the earlier attempt printed "no
# settings entry found", so a failure is recorded as a measurement rather than retried forever.
acquired=0
for _ in $(seq 1 10); do
  if mkdir "$LOCK" 2>/dev/null; then
    printf 'user %s - GalleryRunner2 maxtokens-read %s\n' "$(id -u)" "$(date '+%H:%M:%S')" > "$LOCK/owner"
    acquired=1; break
  fi
  if grep -q "GalleryRunner2" "$LOCK/owner" 2>/dev/null; then
    echo "[finish] reclaiming my own stale lock" | tee -a "$LOG"
    rm -rf "$LOCK"; continue
  fi
  echo "[finish] lock held by $(cat "$LOCK/owner" 2>/dev/null); waiting 60s" | tee -a "$LOG"
  sleep 60
done

if [ "$acquired" -eq 1 ]; then
  adb -s "$SERIAL" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
  read_out=$($PY bench/gallery/maxtokens_probe.py --read \
      --shot "$RUN_DIR/max_tokens_read.png" 2>&1 | tee -a "$LOG") || true
  echo "$read_out" | grep -E "^== (device|BEFORE|MAXTOKENS)" | tee -a "$LOG"
  dev_cap=$(printf '%s\n' "$read_out" | sed -n 's/^== MAXTOKENS_VALUE \([0-9]\{3,6\}\).*/\1/p' | tail -1)
  # Highest rung measured to work: 32000 timed out on a 2674-token prompt (306 s), 8000 accepted
  # a 1697-token prompt in 16 s. Try 8000, then fall back to whatever the field already holds.
  set_out=$($PY bench/gallery/maxtokens_probe.py --set 8000 \
      --shot "$RUN_DIR/max_tokens_set8000.png" 2>&1 | tee -a "$LOG") || true
  set_ok=$(printf '%s\n' "$set_out" | sed -n 's/^== AFTER  .*= .\([0-9]\{3,6\}\).$/\1/p' | tail -1)
  printf '{"read_before": "%s", "set_8000_after": "%s", "shot": "max_tokens_set8000.png"}\n' \
      "${dev_cap:-unknown}" "${set_ok:-unchanged}" > "$RUN_DIR/max_tokens.json"
  echo "[finish] device maxTokens: read=${dev_cap:-unknown} after_set8000=${set_ok:-unchanged}" | tee -a "$LOG"
  rm -rf "$LOCK"
  echo "[finish] released lock" | tee -a "$LOG"
else
  echo "[finish] WARNING: never acquired the lock; maxTokens read skipped" | tee -a "$LOG"
fi

# ---- 2. score + markdown tables --------------------------------------------------------------
# Per-case anchors: `convert` writes each row's own `anchor_date` (the device calendar date that
# case ran on) into predictions.jsonl, and score.py gives a row's own anchor precedence over the
# run-level --anchor-date flag, so the date fields are scored rather than left pending.
$PY bench/gallery/gallery_capture.py convert --tag "$TAG" 2>&1 | tee -a "$LOG"
$PY bench/gallery/gallery_capture.py score --tag "$TAG" 2>&1 | tee -a "$LOG"
$PY bench/gallery/gallery_capture.py report --tag "$TAG" --out "$RUN_DIR/report.md" 2>&1 | tee -a "$LOG"

# The generated tables have to land in RESULTS.md, not just in the run dir: that splice is item 5's
# deliverable. It refuses on a mocked or unscored run, so a rehearsal can never be published here.
$PY bench/gallery/splice_results.py "$TAG" 2>&1 | tee -a "$LOG" \
  || echo "[finish] WARNING: RESULTS.md splice failed (rc=$?); tables are in $RUN_DIR/report.md" | tee -a "$LOG"

# ---- 3. progress page ------------------------------------------------------------------------
shot=$(ls "$RUN_DIR"/shots/*.png 2>/dev/null | head -1)
numbers=$($PY - "$RUN_DIR" <<'PYEOF'
import json, sys
from pathlib import Path
run = Path(sys.argv[1])
rep = run / "score_report_h2h.json"
if not rep.exists():
    print("scored run produced no report"); raise SystemExit
s = json.loads(rep.read_text())["summary"]
rows = [json.loads(l) for l in (run / "raw.jsonl").read_text().splitlines() if l.strip()]
print(
    f"Gallery h2h: type P/R/F1 {s['type_precision']:.3f}/{s['type_recall']:.3f}/{s['type_f1']:.3f}, "
    f"args {s['arg_accuracy']:.3f}, dates {s['date_accuracy']:.3f} ({s['date_pairs']} pairs), "
    f"false-action {s['false_action_rate']:.3f}, missed {s['missed_calls']}. "
    f"{len(rows)} cases captured; expected/predicted {s['expected_calls']}/{s['predicted_calls']}."
)
PYEOF
)
echo "[finish] page: $numbers" | tee -a "$LOG"
# The verdict must state the run's real size, not the selection's: an incomplete capture still
# posts (the numbers above carry the truth), but it must not claim 32 scored cases.
ncap=$($PY -c "print(sum(1 for l in open('$RUN_DIR/raw.jsonl') if l.strip()))" 2>/dev/null || echo '?')
$PY .progress/update.py eval-gallery --state running --agent GalleryRunner2 \
    --numbers "$numbers" \
    --verdict "Gallery bar scored on ${ncap}/32 frozen cases (corpus 78287d58, budget 1700 tok)." \
    ${shot:+--screenshot "$shot"} 2>&1 | tee -a "$LOG" \
    || echo "[finish] WARNING: page post failed (rc=$?); numbers are in runs/$TAG/report.md" | tee -a "$LOG"
echo "[finish] done $(date '+%H:%M:%S')" | tee -a "$LOG"
