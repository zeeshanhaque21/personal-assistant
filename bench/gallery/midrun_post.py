#!/usr/bin/env python3
"""Post the mid-run Gallery snapshot to the progress page, then exit.

Item 5 of the brief wants the overall score and false-action rate on the page *mid-run*, with a
screenshot. Polling for that from the agent loop burns a whole turn per attempt, so this runs as
one background job: it blocks until the scored run has actually captured a case, copies that
case's own Gallery screenshot to the page, then exits and wakes the agent exactly once.

Read-only with respect to the run: it never touches `.locks/note10`, never calls `adb` while a
case is in flight except for the final fallback, and never writes into `runs/<tag>/`.
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
RUNS = HERE / "runs"
UPDATE = REPO / ".progress" / "update.py"
PY = "/usr/bin/python3"
ITEM = "eval-gallery"


def log(msg: str) -> None:
    print(f"[midrun] {msg}", flush=True)


def count_rows(path: Path) -> int:
    if not path.exists():
        return 0
    return sum(1 for l in path.read_text().splitlines() if l.strip())


def partial_numbers(run_dir: Path) -> str:
    """Summarise whatever has been captured so far, without scoring (scoring is the end job's)."""
    raw = run_dir / "raw.jsonl"
    rows = [json.loads(l) for l in raw.read_text().splitlines() if l.strip()] if raw.exists() else []
    n = len(rows)
    calls = sum(len(r.get("actions") or []) for r in rows)
    timed_out = sum(1 for r in rows if r.get("timed_out"))
    types: dict[str, int] = {}
    for r in rows:
        for a in r.get("actions") or []:
            types[a.get("type")] = types.get(a.get("type"), 0) + 1
    tstr = ", ".join(f"{k} {v}" for k, v in sorted(types.items())) or "none yet"
    # Read the frozen selection rather than restating it: a hardcoded sha/budget here silently
    # described a different experiment than the one running (it carried the pre-re-freeze corpus
    # sha and the 2541-token budget while the run used 2675).
    sel = {}
    try:
        sel = json.loads((HERE / "selection.json").read_text())
    except Exception:  # noqa: BLE001 - the post must not die on a missing manifest
        pass
    sha = (sel.get("cases_sha256_16") or "?")[:8]
    bud = sel.get("input_budget_tokens", "?")
    chars = sel.get("input_budget_chars", "?")
    want = sel.get("n_cases", 33)
    return (
        f"MID-RUN: {n}/{want} cases captured; {calls} tool calls ({tstr}); "
        f"{timed_out} timeout(s) so far. Frozen {want}-case set, corpus sha {sha}, "
        f"budget {bud} tok / {chars} chars @2.606 chars/tok, send-email ON."
    )


def newest_shot(run_dir: Path) -> Path | None:
    shots = sorted((run_dir / "shots").glob("*.png"), key=lambda p: p.stat().st_mtime, reverse=True)
    return shots[0] if shots else None


def live_screenshot(dest: Path) -> bool:
    """Fallback: grab the device screen directly (read-only, safe while a case runs)."""
    try:
        out = subprocess.run(
            ["adb", "-s", "adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp",
             "exec-out", "screencap", "-p"],
            capture_output=True, timeout=60,
        )
        if out.returncode == 0 and out.stdout.startswith(b"\x89PNG"):
            dest.write_bytes(out.stdout)
            return True
    except Exception as exc:  # noqa: BLE001 - the post must not die on a device hiccup
        log(f"live screenshot failed: {exc}")
    return False


def post(run_dir: Path, shot: Path | None, numbers: str, verdict: str) -> int:
    cmd = [PY, str(UPDATE), ITEM, "--state", "running", "--agent", "GalleryRunner2",
           "--numbers", numbers, "--verdict", verdict]
    if shot is not None:
        cmd += ["--screenshot", str(shot)]
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode != 0:
        log(f"update.py rc={p.returncode}: {p.stderr.strip()[:300]}")
    else:
        log("page updated")
    return p.returncode


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--tag", required=True)
    ap.add_argument("--min-cases", type=int, default=1)
    ap.add_argument("--max-wait-s", type=int, default=5400, help="give up waiting and post anyway")
    ap.add_argument("--poll-s", type=int, default=60)
    args = ap.parse_args()

    run_dir = RUNS / args.tag
    t0 = time.time()
    shot: Path | None = None
    while time.time() - t0 < args.max_wait_s:
        n = count_rows(run_dir / "raw.jsonl")
        if n >= args.min_cases:
            shot = newest_shot(run_dir)
            break
        time.sleep(args.poll_s)

    numbers = partial_numbers(run_dir)
    if shot is None:
        # The run may still be queued behind the lock; a live screen still proves the state.
        tmp = Path(f"/tmp/midrun_{args.tag}.png")
        shot = tmp if live_screenshot(tmp) else None
    log(numbers)
    post(run_dir, shot, numbers, "Scored run in progress (frozen 33-case set, corpus sha 456728df).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
