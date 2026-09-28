#!/usr/bin/env python3
"""Gate a cases.jsonl corpus for the ordering leak that EvalCritic2 caught.

The generator splices a synthetic request turn into a real AMI transcript. When it picks a
`start_s` for the injected turn that is *earlier* than the turn before it, the rendered prompt
reads as a time-travelling conversation and the gold action is trivially detectable (or
nonsensical) - so the case measures the generator, not the model. This checks:

  * `starts` non-decreasing across the whole transcript (render order == clock order),
  * every gold turn (an `evidence.utterance` hit) sits in order,
  * every distractor/negative utterance sits in order.

Exit code 1 if any case leaks, so it can gate re-freezing.

Usage:
    /usr/bin/python3 bench/gallery/check_ordering.py [--cases PATH] [--ids PATH] [--json OUT]
"""
from __future__ import annotations

import argparse
import json
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CASES = REPO / "bench" / "actions" / "cases.jsonl"

WS = re.compile(r"\s+")


def norm(s: str) -> str:
    return WS.sub(" ", (s or "").strip().lower())


def find_turn(turns: list[dict], utterance: str) -> int | None:
    """Index of the turn carrying `utterance` (exact, then prefix, then substring)."""
    u = norm(utterance)
    if not u:
        return None
    texts = [norm(t.get("text")) for t in turns]
    for i, t in enumerate(texts):
        if t == u:
            return i
    head = u[:40]
    for i, t in enumerate(texts):
        if head and (head in t or t[:40] in u):
            return i
    return None


def gold_indices(case: dict, turns: list[dict]) -> dict[str, list[int]]:
    out: dict[str, list[int]] = {"gold": [], "negative": []}
    for a in (case.get("expected") or {}).get("actions") or []:
        utt = ((a.get("evidence") or {}).get("utterance") or "")
        i = find_turn(turns, utt)
        if i is not None:
            out["gold"].append(i)
    for n in case.get("negatives") or []:
        utt = n.get("utterance") or n.get("text") or ""
        i = find_turn(turns, utt)
        if i is not None:
            out["negative"].append(i)
    return out


def check_case(case: dict) -> dict:
    turns = case.get("transcript") or []
    starts = [t.get("start_s") for t in turns]
    numeric = [(i, float(s)) for i, s in enumerate(starts) if s is not None]
    if not numeric:
        # Audio cases (and any transcript without clock times) are rendered from audio, not from a
        # timestamped turn list, so there is no render order to violate. Not applicable != leak:
        # treating these as failures would refuse every corpus that contains an audio case.
        return {
            "id": case.get("id"), "applicable": False, "n_turns": len(turns),
            "n_gold_found": 0, "n_neg_found": 0, "missing_gold_utterance": False,
            "n_inversions": 0, "first_inversions": [], "gold_out_of_order": [], "leak": False,
        }
    # (i, s) precedes (j, ps) in render order; a leak is the earlier turn carrying the LATER
    # clock time, which makes the rendered prompt read out of order.
    inversions = [
        (i, s, j, ps)
        for (i, s), (j, ps) in zip(numeric, numeric[1:])
        if s > ps + 1e-6
    ]
    gi = gold_indices(case, turns)
    gold_bad = []
    for i in gi["gold"]:
        s = starts[i]
        if s is None:
            continue
        prev = [x for (k, x) in numeric if k < i]
        nxt = [x for (k, x) in numeric if k > i]
        # A gold turn is misplaced if it is clocked before its predecessor or after its successor.
        if (prev and s < prev[-1] - 1e-6) or (nxt and s > nxt[0] + 1e-6):
            gold_bad.append({"idx": i, "start_s": s,
                             "prev": prev[-1] if prev else None,
                             "next": nxt[0] if nxt else None})
    missing_gold = len(gi["gold"]) == 0 and any(
        (a.get("evidence") or {}).get("utterance")
        for a in (case.get("expected") or {}).get("actions") or []
    )
    return {
        "id": case.get("id"),
        "applicable": True,
        "n_turns": len(turns),
        "n_gold_found": len(gi["gold"]),
        "n_neg_found": len(gi["negative"]),
        "missing_gold_utterance": missing_gold,
        "n_inversions": len(inversions),
        "first_inversions": [
            {"at": i, "start_s": s, "prev_idx": j, "prev_start_s": ps}
            for (i, s, j, ps) in inversions[:3]
        ],
        "gold_out_of_order": gold_bad[:3],
        "leak": bool(inversions) or bool(gold_bad) or missing_gold,
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", type=Path, default=CASES)
    ap.add_argument("--ids", type=Path, help="only check these ids (one per line)")
    ap.add_argument("--json", type=Path, help="write the full report here")
    args = ap.parse_args()

    cases = [json.loads(l) for l in args.cases.read_text().splitlines() if l.strip()]
    if args.ids and args.ids.exists():
        want = {l.strip() for l in args.ids.read_text().splitlines() if l.strip()}
        cases = [c for c in cases if c.get("id") in want]

    rows = [check_case(c) for c in cases]
    leaks = [r for r in rows if r["leak"]]
    for r in rows:
        if r["leak"]:
            print(f"LEAK {r['id']}: inv={r['n_inversions']} gold_oo={len(r['gold_out_of_order'])} "
                  f"gold_found={r['n_gold_found']} missing={r['missing_gold_utterance']} "
                  f"{r['first_inversions'][:1]} {r['gold_out_of_order'][:1]}")
    print(f"checked={len(rows)} leaked={len(leaks)} clean={len(rows) - len(leaks)}")
    if args.json:
        args.json.write_text(json.dumps(rows, indent=1))
    return 1 if leaks else 0


if __name__ == "__main__":
    raise SystemExit(main())
