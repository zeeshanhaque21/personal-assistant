#!/usr/bin/env python3
"""Drop specific cases from a run tag so the next slice re-captures them.

Why this exists
---------------
`gallery_capture.py run --append` skips any id already present in `raw.jsonl`, so a case
captured by a *buggy* harness build is never retried. The bug that matters here:
`expand_panels()` (added 12:27) is what makes Gallery render the body of an
`Executed intent "<name>"` panel - the `Parameters: {...}` line that carries the model's
arguments. Before it, every capture had `parameters_raw = null` and every scored Gallery
action had *empty* arguments, which is not what the model produced but what the harness
failed to read. Scoring those rows as "wrong arguments" would understate the bar this
project is measured against, so they must be re-captured rather than scored.

Usage
-----
    /usr/bin/python3 bench/gallery/recapture.py --tag v6 --ids ami-004,ami-007
    /usr/bin/python3 bench/gallery/recapture.py --tag v6 --scan      # list candidates

`--scan` is a heuristic *aid* for choosing the ids, not the decision: it flags rows whose
dump shows an executed intent/JS call but no panel body. Always confirm the ids against the
harness change that invalidated them, then pass them explicitly. The rows are moved to
`raw.jsonl.dropped-<timestamp>` (never deleted) so the dropped evidence stays on record.
"""
from __future__ import annotations

import argparse
import json
import shutil
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNS = HERE / "runs"


def rows(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def is_stale(rec: dict) -> bool:
    """True when the dump shows an executed call whose argument body was never captured."""
    text = rec.get("ui_text") or ""
    executed = "Executed intent" in text or "Call JS script" in text
    body = "Parameters:" in text or "- Data:" in text
    return executed and not body


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--tag", required=True, help="run tag, e.g. v6")
    ap.add_argument("--ids", help="comma-separated case ids to drop for re-capture")
    ap.add_argument("--scan", action="store_true", help="list stale-looking rows and exit")
    args = ap.parse_args()

    raw = RUNS / args.tag / "raw.jsonl"
    if not raw.exists():
        raise SystemExit(f"no such run tag: {raw}")
    recs = rows(raw)

    if args.scan:
        stale = [r["id"] for r in recs if is_stale(r)]
        print(f"{len(stale)} stale row(s) in {raw}: {', '.join(stale) or 'none'}")
        return 0

    if not args.ids:
        raise SystemExit("pass --ids or --scan")

    drop = {i.strip() for i in args.ids.split(",") if i.strip()}
    present = {r["id"] for r in recs}
    missing = drop - present
    if missing:
        raise SystemExit(f"ids not in {raw}: {sorted(missing)}")

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    backup = raw.with_suffix(f".jsonl.dropped-{stamp}")
    shutil.copy2(raw, backup)
    kept = [r for r in recs if r["id"] not in drop]
    raw.write_text("".join(json.dumps(r) + "\n" for r in kept))
    print(f"dropped {sorted(drop)}: {len(recs)} -> {len(kept)} rows; backup {backup.name}")
    print("next slice re-captures them (they stay in selected_cases.txt)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
