#!/usr/bin/env python3
"""Score the streaming diarizer's speaker runs against the Kokoro ground-truth RTTM.

Reads a `diarstream-<name>-<mode>.json` written by `DiarStreamProbeService` and the matching
`bench/audio_synth/gt/<name>.rttm`, and reports DER (collar 0.0 / 0.25) for the runs the streaming
session emitted. The offline path's runs are the parity reference, so the same script reports both.

    /usr/bin/python3 score_stream.py conv_005_a data/diarstream-conv_005_a-parity.json
"""
from __future__ import annotations

import json
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "audio_synth"))
from score import _rttm_rows, der  # noqa: E402  (bench-internal reuse, same repo)


def runs_to_hyp(name: str, runs: list[list[float]]) -> dict:
    """`[speaker, startMs, endMs]` triples as the hypothesis shape `score.der` expects."""
    return {
        "segments": [
            {"speakerId": f"hyp{int(s)}", "startMs": start, "endMs": end}
            for s, start, end in runs
            if end > start
        ]
    }


def report(gt_rttm: Path, label: str, runs: list[list[float]] | None) -> dict:
    if not runs:
        print(f"  {label:<9} no runs")
        return {}
    out = der(gt_rttm, runs_to_hyp(gt_rttm.stem, runs), gt_rttm.stem)
    if "error" in out:
        print(f"  {label:<9} {out['error']}")
        return out
    c0, c25 = out["collar_0.0"], out["collar_0.25"]
    print(
        f"  {label:<9} runs={len(runs):>4} DER@0={c0['der']:.4f} "
        f"(miss={c0['miss']:.3f} fa={c0['false_alarm']:.3f} conf={c0['confusion']:.3f})  "
        f"DER@25c={c25['der']:.4f}  speakers={out['hyp_speakers']}/{out['ref_speakers']}"
    )
    return out


def main() -> int:
    name = sys.argv[1]
    path = Path(sys.argv[2])
    gt = Path(__file__).resolve().parents[1] / "audio_synth" / "gt" / f"{name}.rttm"
    d = json.loads(path.read_text())
    print(f"{name} ({d['wavSec'] / 60:.1f} min, {d['config']}, ref rows={len(_rttm_rows(gt))})")
    res = {"stream": report(gt, "stream", d.get("streamRunsMs")), "offline": report(gt, "offline", d.get("offlineRunsMs"))}
    if d.get("parity"):
        print(f"  parity    {json.dumps(d['parity'])}")
    out = path.with_name(path.stem + ".der.json")
    out.write_text(json.dumps({"name": name, "config": d["config"], "wavSec": d["wavSec"], **res}, indent=1))
    print(f"  wrote {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
