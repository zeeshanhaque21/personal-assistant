#!/usr/bin/env python3
"""Measure each Kokoro English voice's median F0 on a fixed probe sentence.

Writes `voices_measured.json`; `voices.py` holds the transcribed result. F0 is estimated by
autocorrelation over voiced 40 ms frames (peak-picking on the normalized autocorrelation, 60-400 Hz
search band), which is enough to order voices for casting - it is not a pitch tracker.

    bench/audio_synth/.venv/bin/python bench/audio_synth/probe_f0.py
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
from voices import VOICES  # noqa: E402

SENTENCE = "The quick brown fox jumps over the lazy dog while we review the agenda for Thursday."
SR = 24000


def f0_track(x: np.ndarray, sr: int, frame: int = 960, hop: int = 240) -> np.ndarray:
    """Median-of-frames autocorrelation F0 in Hz; NaN for unvoiced frames."""
    win = np.hanning(frame)
    out = []
    lo, hi = int(sr / 400), int(sr / 60)
    for i in range(0, len(x) - frame, hop):
        seg = x[i : i + frame] * win
        if np.sqrt((seg**2).mean()) < 0.01:
            continue
        seg = seg - seg.mean()
        ac = np.correlate(seg, seg, mode="full")[frame - 1 :]
        if ac[0] <= 0:
            continue
        ac = ac / ac[0]
        band = ac[lo:hi]
        if not len(band):
            continue
        peak = int(np.argmax(band)) + lo
        if ac[peak] < 0.35:  # unvoiced / noisy
            continue
        out.append(sr / peak)
    return np.array(out)


def main() -> int:
    from kokoro_onnx import Kokoro

    k = Kokoro(str(ROOT / "models" / "kokoro-v1.0.onnx"), str(ROOT / "models" / "voices-v1.0.bin"))
    measured = []
    for v in VOICES:
        s, sr = k.create(SENTENCE, voice=v.name, speed=1.0, lang="en-us")
        f0 = f0_track(np.asarray(s, dtype=np.float64), sr)
        med = float(np.median(f0)) if len(f0) else float("nan")
        measured.append({"name": v.name, "f0": round(med, 1), "frames": len(f0)})
        print(f"{v.name}\t{med:.1f}\t{len(f0)}", flush=True)
    (ROOT / "voices_measured.json").write_text(json.dumps(measured, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
