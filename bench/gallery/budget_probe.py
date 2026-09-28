#!/usr/bin/env python3
"""Settle Gallery's real prompt-token model with device probes, not arithmetic.

The disagreement
----------------
`selection.json` freezes prompts against

    input_budget = maxTokens - system_prompt_tokens - output_reserve
                 = 4000 - 813 - 512 = 2675 tokens  ->  6971 chars @ 2.606

and the frozen prompts land on 6970 chars - a **one character** margin. That is only safe if
`system_prompt_tokens = 813` is real. 813 is *not* device-measured: `select_cases.py` derives it
from the bundled system prompt's source length (2061 chars) divided by the same 2.606 ratio.

One device measurement exists (tag `smoke`, id `ami-011`):

    11932 prompt chars -> Gallery reported "Exceeding the maximum number of tokens allowed:
                          4578 >= 4000"

Two models both "explain" that number, and they imply very different budgets:

    H1 additive:  tokens_in = 813 + chars/2.606   ->  813 + 4578 = 5391   (off by exactly 813)
    H2 blended:   tokens_in =       chars/2.606   ->       4578           (matches to the token)

They disagree about *acceptance* in the window 8307-10424 chars:

    H1 rejects above 813 + chars/2.606 > 4000  ->  chars >  8307
    H2 rejects above       chars/2.606 > 4000  ->  chars > 10424

so one probe at 8500 chars decides which model is right, and a second probe in the
both-reject region (11000) plus the known 11932 point gives the exact slope and intercept:

    tokens = intercept + chars / slope

If H2 holds, `intercept` should come out ~0 and the frozen selection is needlessly conservative
by ~2100 chars; if H1 holds, `intercept` ~813 and the current 1-char margin is real.

Usage
-----
    /usr/bin/python3 bench/gallery/budget_probe.py                 # 8500, 11000, 11932
    /usr/bin/python3 bench/gallery/budget_probe.py --sizes 8500,9000
    /usr/bin/python3 bench/gallery/budget_probe.py --dry-run       # print prompts, no device

Holds `.locks/note10` for the duration and releases it on exit. Probe tags land in
`runs/probe-<chars>/`, so every reported number is re-derivable from the artifacts.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(HERE))

import gallery_capture as gc  # noqa: E402

OUT = HERE / "runs"

#: Gallery's rejection, verbatim, with the two numbers that matter.
RE_REPORTED = re.compile(r"maximum number of tokens allowed:\s*(\d+)\s*>=\s*(\d+)")

#: The one measured device point, used as a fixed third sample in the fit.
KNOWN = (11932, 4578)

#: Sentence bank for the filler transcript. Real prose (not repeated tokens) so the chars/token
#: ratio stays representative of a real transcript rather than of a degenerate repetition.
FILLER = (
    "Okay so I was thinking we could move the standup to a bit later in the morning because "
    "the school run is taking longer than it used to and I keep joining late. "
    "Can you also check whether the pharmacy on the corner is still open on Saturdays, "
    "I think they changed their hours over the summer. "
    "By the way the car is making that noise again when I brake, so I should book it in. "
    "And remind me to call the landlord about the boiler before the end of the month. "
)


def build_probe_prompt(n_chars: int, anchor: str = "2026-06-12T09:00:00") -> str:
    """A prompt of exactly ``n_chars`` characters in the real prompt shape.

    Same header and speaker-attributed line format as `gallery_capture.build_prompt`, so the
    chars/token ratio is measured on the same distribution the frozen selection uses.
    """
    head = (
        f"Recording start: {anchor} (Friday).\n"
        "Transcript of the recording:\n"
    )
    out = head
    i = 0
    while len(out) < n_chars:
        mm, ss = divmod(i * 7, 60)
        out += f"[{mm:02d}:{ss:02d}] SPEAKER_{i % 2 + 1}: {FILLER}"
        i += 1
    return out[:n_chars]


def probe_one(dev: gc.Dev, n_chars: int, timeout_s: int, keep: bool = True) -> dict:
    """Send one controlled-length prompt and record what Gallery says about it."""
    prompt = build_probe_prompt(n_chars)
    tag = f"probe-{n_chars}"
    run_dir = OUT / tag
    run_dir.mkdir(parents=True, exist_ok=True)
    (run_dir / "prompt.txt").write_text(prompt)

    gc.log(f"[probe] {n_chars} chars -> launching")
    rec: dict = {"chars": len(prompt), "tag": tag, "sha256_16": gc.hashlib.sha256(
        prompt.encode()).hexdigest()[:16]}

    dev.sh(f"am force-stop {gc.PKG}", check=False)
    time.sleep(1.5)
    dev.dismiss_thermal_dialog()
    rec["ap_c_before"] = dev.ap_temp_c()
    rec["health_before"] = dev.health()

    t0 = time.time()
    rec["launch_out"] = gc.launch_case(dev, prompt).strip()[:200]
    xml, reason, elapsed = gc.wait_for_completion(dev, timeout_s)
    rec["wall_s"] = round(time.time() - t0, 1)
    rec["stop_reason"] = reason

    expanded = gc.expand_panels(dev)
    calls = gc.extract_calls(expanded)
    rec["ui_text"] = calls["text"][:4000]
    if keep:
        dev.screenshot(run_dir / "shot.png")

    m = RE_REPORTED.search(calls["text"])
    if m:
        rec["reported_input_tokens"] = int(m.group(1))
        rec["reported_limit"] = int(m.group(2))
        rec["accepted"] = False
    else:
        rec["reported_input_tokens"] = None
        # No rejection text: either it ran (accepted) or something else went wrong.
        rec["accepted"] = reason in ("done", "timeout") and not gc.classify_failure(calls["text"])
        rec["intents"] = len(calls["intents"])
    rec["health_after"] = dev.health()

    (run_dir / "probe.json").write_text(json.dumps(rec, indent=2) + "\n")
    gc.log(f"[probe] {n_chars} chars -> {rec['stop_reason']}, "
           f"reported={rec['reported_input_tokens']}, accepted={rec['accepted']}, "
           f"{rec['wall_s']}s")
    return rec


def fit(points: list[tuple[int, int]]) -> dict:
    """Least-squares fit tokens = a + chars/b over the rejecting probes.

    With two or more points this returns both the intercept `a` (which is the whole question:
    ~0 means the ratio already absorbs the system prompt, ~813 means it does not) and the slope
    `b` in chars/token.
    """
    pts = [(c, t) for c, t in points if c and t]
    if len(pts) < 2:
        return {"n": len(pts), "intercept": None, "chars_per_token": None}
    n = len(pts)
    sc = sum(c for c, _ in pts)
    st = sum(t for _, t in pts)
    scc = sum(c * c for c, _ in pts)
    sct = sum(c * t for c, t in pts)
    denom = n * scc - sc * sc
    slope_tokens_per_char = (n * sct - sc * st) / denom
    intercept = (st - slope_tokens_per_char * sc) / n
    return {
        "n": n,
        "intercept": round(intercept, 1),
        "chars_per_token": round(1 / slope_tokens_per_char, 3) if slope_tokens_per_char else None,
        "points": pts,
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--sizes", default="8500,11000,11932",
                    help="comma-separated prompt sizes in characters (ascending)")
    ap.add_argument("--timeout", type=int, default=240,
                    help="per-probe wall timeout; a rejection is fast, an acceptance is not")
    ap.add_argument("--dry-run", action="store_true", help="print the prompts, touch no device")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    sizes = [int(s) for s in args.sizes.split(",") if s.strip()]

    if args.dry_run:
        for n in sizes:
            p = build_probe_prompt(n)
            print(f"{n} chars -> {len(p)} (sha {gc.hashlib.sha256(p.encode()).hexdigest()[:16]})")
        return 0

    if not gc.LOCK.exists():
        gc.LOCK.mkdir(parents=True)
        mine = True
    else:
        gc.log(f"REFUSING: {gc.LOCK} held by {gc.LOCK.joinpath('owner').read_text().strip()!r}")
        return 3
    try:
        if mine:
            gc.LOCK.joinpath("owner").write_text(
                f"user 501 - eval-gallery budget probe @ {time.strftime('%H:%M:%S')}\n")
        serial = gc.find_serial()
        gc._assert_note10(serial)
        dev = gc.Dev(serial)
        ok, why = dev.healthy()
        gc.log(f"[probe] health {why}")
        if not ok:
            gc.log("REFUSING: device outside guard rails")
            return 4

        results = [probe_one(dev, n, args.timeout) for n in sizes]
    finally:
        owner = gc.LOCK / "owner"
        if owner.exists() and "eval-gallery" in owner.read_text():
            for f in gc.LOCK.iterdir():
                f.unlink()
            gc.LOCK.rmdir()
            gc.log("[probe] lock released")

    rejecting = [(r["chars"], r["reported_input_tokens"]) for r in results
                 if r.get("reported_input_tokens")]
    # the known device point is a third sample: same prompt shape, same engine
    rejecting.append(KNOWN)
    f = fit(rejecting)
    summary = {"probes": results, "fit": f, "known_point": KNOWN}
    if f["intercept"] is not None:
        if abs(f["intercept"]) < 120:
            summary["verdict"] = ("H2 blended: the 2.606 ratio already absorbs Gallery's system "
                                  "prompt; the 813 term double-counts it. Usable ceiling is "
                                  f"{int((4000 - 512) * f['chars_per_token'])} chars.")
        elif abs(f["intercept"] - 813) < 200:
            summary["verdict"] = ("H1 additive: the 813-token system prompt is real and on top of "
                                  f"the ratio. Usable ceiling is "
                                  f"{int((4000 - 813 - 512) * f['chars_per_token'])} chars.")
        else:
            summary["verdict"] = (f"neither model: intercept {f['intercept']} tokens, "
                                  f"{f['chars_per_token']} chars/token")
    print(json.dumps(summary, indent=2) if args.json else json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
