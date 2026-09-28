#!/usr/bin/env python3
"""Human-readable review of ``bench/actions/overrides.json`` (adjudicator scratch).

    /usr/bin/python3 bench/actions/adjudicate_review.py [--verbose]
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import actions_spec as spec  # noqa: E402


def brief(actions: list[dict]) -> str:
    out = []
    for action in actions:
        atype = action.get("type")
        if atype == "summarize":
            out.append("summarize")
            continue
        args = action.get("arguments") or {}
        bits = []
        for key, value in args.items():
            text = str(value)
            bits.append(f"{key}={text[:70]}")
        opts = action.get("optional_args") or []
        tag = f" opt={opts}" if opts else ""
        out.append(f"{atype}({', '.join(bits)}){tag}")
    return " | ".join(out)


def main() -> int:
    verbose = "--verbose" in sys.argv
    overrides = json.loads((HERE / "overrides.json").read_text())
    cases = {
        json.loads(line)["id"]: json.loads(line)
        for line in (HERE / "cases.jsonl").read_text().splitlines()
        if line.strip()
    }
    for cid in sorted(overrides):
        entry = overrides[cid]
        verdict = entry["verdict"]
        print(f"== {cid} [{verdict}] {entry.get('why', '')}")
        if verdict != "fix":
            continue
        old = cases[cid]["expected"]["actions"]
        new = entry["expected_actions"]
        print(f"   old: {brief(old)}")
        print(f"   new: {brief(new)}")
        for action in new:
            for field in spec.ACTION_SPEC.get(action.get("type"), {}).get("datetime", []):
                if field not in (action.get("arguments") or {}):
                    continue
                value = spec.parse_iso(action["arguments"][field])
                if value:
                    print(f"      {action['type']}.{field} = {action['arguments'][field]} ({value.strftime('%a')})")
        if verbose:
            for action in new:
                print("      evidence:", json.dumps(action.get("evidence"))[:300])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
