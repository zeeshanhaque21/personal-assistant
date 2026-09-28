#!/usr/bin/env python3
"""Assemble the P0 streaming-spike tables from the probe JSONs in bench/diarization/data.

/usr/bin/python3 stream_tables.py            # markdown to stdout
Reads diarstream-<name>-<mode>.json plus the .der.json files score_stream.py wrote.
"""
from __future__ import annotations

import json
import math
from pathlib import Path

DATA = Path(__file__).resolve().parent / "data"
ORDER = ["conv_005_a", "conv_030_a", "conv_060_a", "conv_180_a"]
# Rows deliberately not measured, with the reason. Kept here so a regeneration cannot silently drop it.
SKIPPED = {"conv_180_a": "skipped by user"}


def slope_mb_per_min(trace: list, load_ms: int = 0) -> float:
    """Least-squares slope of PSS over the steady-state region -> MB/min.

    Trace rows are [elapsedSec, pssKb, javaHeapKb]. The first points are the model-load ramp (PSS jumps from
    ~100 MB to ~1.2 GB as the GPU driver mappings appear), which would dominate the fit; the fit therefore starts
    after `load_ms` plus a small settling margin.
    """
    pts = [r for r in trace if r[0] >= load_ms / 1000.0 + 8.0]
    if len(pts) < 5:
        return float("nan")
    xs = [r[0] / 60.0 for r in pts]
    ys = [r[1] / 1024.0 for r in pts]
    n = len(xs)
    mx, my = sum(xs) / n, sum(ys) / n
    den = sum((x - mx) ** 2 for x in xs)
    if not den:
        return float("nan")
    return sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / den


def load_json(name: str, mode: str) -> dict | None:
    p = DATA / f"diarstream-{name}-{mode}.json"
    return json.loads(p.read_text()) if p.exists() else None


def load_der(name: str, mode: str) -> dict | None:
    p = DATA / f"diarstream-{name}-{mode}.der.json"
    return json.loads(p.read_text()) if p.exists() else None


def mb(kb) -> str:
    return f"{kb / 1024:.0f}" if isinstance(kb, (int, float)) else "?"


def main() -> int:
    base = load_json("conv_005_a", "load")
    print("## PSS vs duration (streaming)\n")
    print("| file | dur | config | peakPSS | baseline | PSS-base | delta% | finalPSS | peakHeap | peakWin | slope MB/min | RTF | temp |")
    print("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    baseline = base["peakPssKb"] if base else None
    for n in ORDER:
        d = load_json(n, "stream")
        if not d:
            print(f"| {n} | - | - | {SKIPPED.get(n, 'MISSING')} | | | | | | | | | |")
            continue
        pss = d["peakPssKb"]
        delta = (pss - baseline) if baseline else None
        pct = f"{100 * delta / baseline:.1f}%" if delta is not None and baseline else "-"
        print(
            f"| {n} | {d['wavSec'] / 60:.1f}min | {d['config']} | {mb(pss)}MB | "
            f"{mb(baseline)}MB | {mb(delta)}MB | {pct} | {mb(d['finalPssKb'])}MB | "
            f"{mb(d['peakHeapKb'])}MB | {d['peakWindowSamples'] / 16000:.2f}s | "
            f"{slope_mb_per_min(d.get('trace') or []):+.3f} | {d['rtfStream']:.3f} | - |"
        )
    print()
    print("## Parity (streaming vs whole-file)\n")
    print("| file | dur | frames | maxAbsDiff | maxProbDiff | runsEqual | derDelta | runDelta | extractorAgrees |")
    print("|---|---|---|---|---|---|---|---|---|")
    for n in ORDER:
        for mode in ("both", "parity"):
            d = load_json(n, mode)
            if not d or not d.get("parity"):
                continue
            p = d["parity"]
            print(
                f"| {n} ({mode}) | {d['wavSec'] / 60:.1f}min | {p['frames']} | {p['maxAbsDiff']} | "
                f"{p['maxProbDiff']} | {p['runsEqual']} | {p.get('derDelta')} | {p.get('runDelta')} | "
                f"{d.get('extractorAgrees')} |"
            )
    print()
    print("## DER vs Kokoro ground truth\n")
    print("| file | path | runs | DER@0 | miss | FA | conf | DER@25c | hyp/ref speakers |")
    print("|---|---|---|---|---|---|---|---|---|")
    for n in ORDER:
        for mode in ("stream", "both"):
            der = load_der(n, mode)
            if not der:
                continue
            probe = load_json(n, mode) or {}
            runs = {"stream": probe.get("streamRuns"), "offline": probe.get("offlineRuns")}
            for path in ("stream", "offline"):
                r = der.get(path) or {}
                c0, c25 = r.get("collar_0.0"), r.get("collar_0.25")
                if not c0:
                    continue
                print(
                    f"| {n} | {path} | {runs.get(path) or '?'} | {c0['der']:.4f} | {c0['miss']:.3f} | "
                    f"{c0['false_alarm']:.3f} | {c0['confusion']:.3f} | {c25['der']:.4f} | "
                    f"{r.get('hyp_speakers')}/{r.get('ref_speakers')} |"
                )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
