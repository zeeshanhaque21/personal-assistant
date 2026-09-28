#!/usr/bin/env python3
"""Pulls the failure examples for RESULTS.md out of a desktop run file.

For the snippets set it prints one line per snippet with the scored flags and the raw text, plus
the `want`/`got` pair when the date check failed. For the gallery set it prints the per-case
expected vs predicted action types and the missing-argument violations.

Usage: /usr/bin/python3 bench/llm/desktop/failures.py <out-file> [--limit N]
"""
from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent.parent
sys.path.insert(0, str(REPO / "bench" / "llm"))

import score as snippet_score  # noqa: E402


def snippets(path: Path) -> None:
    spec = {s["id"]: s for s in json.loads(
        (REPO / "bench/llm/snippets.json").read_text())["snippets"]}
    data = json.loads(path.read_text())
    now = datetime.fromtimestamp(data["nowMillis"] / 1000, tz=ZoneInfo(data["timezone"]))
    for row in data["snippets"]:
        s = spec[row["id"]]
        r = snippet_score.score_row(row, s, now)
        want = s.get("expect", {})
        calls = row.get("toolCalls") or []
        got = calls[0]["arguments"] if calls else None
        print(f"{row['id']:8} json={r['json']} intent={r['intent']} time={r['time']} keys={r.get('keys')}")
        print(f"   want intent={want.get('intent')} keys={ {k: v for k, v in want.items() if k not in ('intent','category')} }")
        print(f"   got  {json.dumps(got, sort_keys=True) if got else (row.get('text') or '')[:200]!r}")
        if r.get("time") is False:
            print(f"   time want {r.get('want')} got {r.get('got')}")


def gallery(path: Path) -> None:
    cases = {json.loads(l)["id"]: json.loads(l)
             for l in (REPO / "bench/gallery/selected_cases.jsonl").read_text().splitlines() if l.strip()}
    for line in path.read_text().splitlines():
        if not line.strip():
            continue
        r = json.loads(line)
        case = cases.get(r["id"])
        if not case:
            continue
        exp = [a["type"] for a in case.get("actions") or []]
        got = [a["type"] for a in r.get("actions") or []]
        mark = "ok " if exp == got else "MISS"
        print(f"{mark} {r['id']:8} want={exp} got={got}")
        if exp != got or not r.get("actions"):
            print(f"   text: {(r.get('text') or '')[:220]!r}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("path", type=Path)
    args = ap.parse_args()
    (gallery if args.path.suffix == ".jsonl" else snippets)(args.path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
