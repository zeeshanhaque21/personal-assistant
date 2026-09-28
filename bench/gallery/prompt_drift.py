#!/usr/bin/env python3
"""Report which frozen Gallery prompts changed under a corpus (ground-truth) revision.

The captures stay re-scorable against a later ground-truth revision only while the *prompt bytes*
are unchanged. This rebuilds every selected prompt from the current corpus and compares it to the
``full_prompt_sha256_16`` recorded in a frozen ``selection.json``, so a later GT fix can be
classified without touching the device:

  * 0 changed -> re-score the existing raw captures; no re-capture needed;
  * N changed -> those exact case ids need re-capture (their prompt bytes moved).

It is deliberately run against the frozen snapshot under ``runs/<tag>/frozen/`` rather than the
live ``selection.json``, because the live file is overwritten in place by the next re-freeze.

Usage: prompt_drift.py [--frozen runs/<tag>/frozen/selection.json] [--cases ...] [--report out.json]
Exit status is 0 only when nothing changed and nothing is missing.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]


def sha16_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()[:16]


def sha16_text(text: str) -> str:
    return hashlib.sha256(text.encode()).hexdigest()[:16]


def load_jsonl(path: Path) -> list[dict]:
    return [json.loads(l) for l in path.read_text().splitlines() if l.strip()]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--frozen", default=str(HERE / "selection.json"),
                    help="selection.json to check against (use runs/<tag>/frozen/selection.json)")
    ap.add_argument("--cases", default=str(REPO / "bench" / "actions" / "cases.jsonl"))
    ap.add_argument("--report", default="")
    a = ap.parse_args()

    sel = json.loads(Path(a.frozen).read_text())
    corpus_sha = sha16_bytes(Path(a.cases).read_bytes())
    cases = {c["id"]: c for c in load_jsonl(Path(a.cases))}

    sys.path.insert(0, str(HERE))
    import gallery_capture as gc  # noqa: PLC0415

    changed: list[str] = []
    missing: list[str] = []
    for c in sel["cases"]:
        case = cases.get(c["id"])
        if case is None:
            missing.append(c["id"])
            continue
        try:
            rebuilt = gc.build_prompt(case)
        except Exception as exc:  # noqa: BLE001
            missing.append(f"{c['id']}({type(exc).__name__})")
            continue
        if sha16_text(rebuilt) != c["full_prompt_sha256_16"]:
            changed.append(c["id"])

    out = {
        "frozen": a.frozen,
        "frozen_corpus_sha16": sel["cases_sha256_16"],
        "current_corpus_sha16": corpus_sha,
        "corpus_matches_frozen": corpus_sha == sel["cases_sha256_16"],
        "n_cases": len(sel["cases"]),
        "changed": changed,
        "missing": missing,
        "verdict": ("re-score only" if not changed and not missing
                    else f"{len(changed)} need re-capture"),
    }
    print(json.dumps(out, indent=2))
    if a.report:
        Path(a.report).write_text(json.dumps(out, indent=2) + "\n")
    return 0 if not changed and not missing else 1


if __name__ == "__main__":
    raise SystemExit(main())
