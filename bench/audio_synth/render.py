#!/usr/bin/env python3
"""Render a multi-speaker conversation script to 16 kHz mono s16 WAV plus ground truth.

Pipeline: each turn's text is synthesized with its speaker's Kokoro voice at 24 kHz, trimmed of
leading/trailing silence, resampled to 16 kHz (the app's input format), and concatenated with a short
seeded pause between turns. Because the renderer knows exactly where each turn landed, the ground truth
(RTTM + JSON) is exact by construction rather than estimated.

Deliverables per file `X`:
  data/X.wav        16 kHz mono s16 PCM
  gt/X.rttm         `SPEAKER X 1 <start_s> <dur_s> <NA> <NA> <label> <NA> <NA>` per turn
  gt/X.json         script text, per-turn speaker label, start/end ms, per-speaker voice + F0

    bench/audio_synth/.venv/bin/python bench/audio_synth/render.py --plan data/plan.json
"""
from __future__ import annotations

import argparse
import json
import sys
import wave
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
from voices import Voice, cast  # noqa: E402

KOKORO_SR = 24000
SR = 16000  # app input format: 16 kHz mono s16
MODEL = ROOT / "models" / "kokoro-v1.0.onnx"
VOICES_BIN = ROOT / "models" / "voices-v1.0.bin"
DATA = ROOT / "data"
GT = ROOT / "gt"
CACHE = ROOT / "cache" / "turns"

#: Silence kept between turns. Randomised per turn from this range so the gaps are not metronomic.
GAP_RANGE_S = (0.30, 0.60)
#: Extra silence before the first turn.
LEAD_IN_S = 0.25
#: Amplitude (relative to the turn peak) below which samples count as silence for trimming.
TRIM_FLOOR = 0.01
#: Silence retained at each end of a trimmed turn.
TRIM_PAD_S = 0.03


@dataclass
class Rendered:
    speaker: int
    text: str
    start_s: float
    end_s: float
    src: str = ""


def trim(x: np.ndarray, floor: float = TRIM_FLOOR, pad: int = int(TRIM_PAD_S * KOKORO_SR)) -> np.ndarray:
    """Drop leading/trailing near-silence so RTTM segment bounds match the audible speech."""
    if not len(x):
        return x
    peak = float(np.abs(x).max())
    if peak <= 0:
        return x
    loud = np.flatnonzero(np.abs(x) > floor * peak)
    if not len(loud):
        return x
    lo = max(0, loud[0] - pad)
    hi = min(len(x), loud[-1] + pad)
    return x[lo:hi]


def to_16k(x: np.ndarray) -> np.ndarray:
    """24000 -> 16000 by polyphase resampling (ratio 2/3)."""
    return resample_poly(x, 2, 3)


def _synth_one(job: tuple[str, str, str, str]) -> str:
    """Worker: synthesize one (turn-id, text, voice, lang) and cache it as a .npy float32 array."""
    turn_id, text, voice, lang = job
    out = CACHE / f"{turn_id}.npy"
    if out.exists():
        return turn_id
    from kokoro_onnx import Kokoro

    k = Kokoro(str(MODEL), str(VOICES_BIN))
    s, _sr = k.create(text, voice=voice, speed=1.0, lang=lang)
    np.save(out, np.asarray(s, dtype=np.float32))
    return turn_id


def synth_all(jobs: list[tuple[str, str, str, str]], workers: int) -> None:
    CACHE.mkdir(parents=True, exist_ok=True)
    todo = [j for j in jobs if not (CACHE / f"{j[0]}.npy").exists()]
    if not todo:
        print(f"  all {len(jobs)} turns cached")
        return
    print(f"  synthesizing {len(todo)}/{len(jobs)} turns with {workers} workers")
    with ProcessPoolExecutor(max_workers=workers) as pool:
        for n, _ in enumerate(pool.map(_synth_one, todo, chunksize=8), 1):
            if n % 100 == 0 or n == len(todo):
                print(f"  synth {n}/{len(todo)}", flush=True)


def render_file(spec: dict, rng: np.random.Generator, workers: int) -> dict:
    name = spec["id"]
    speakers = spec["speakers"]  # [{"label": "Speaker 1", "voice": "am_onyx"}, ...]
    turns = spec["turns"]  # [{"speaker": 0, "text": "...", "src": "..."}]
    jobs = [
        (f"{name}_{i:05d}", t["text"], speakers[t["speaker"]]["voice"], speakers[t["speaker"]]["lang"])
        for i, t in enumerate(turns)
    ]
    synth_all(jobs, workers)

    chunks: list[np.ndarray] = []
    rendered: list[Rendered] = []
    cursor = LEAD_IN_S
    chunks.append(np.zeros(int(LEAD_IN_S * SR), dtype=np.float32))
    for i, t in enumerate(turns):
        audio = np.load(CACHE / f"{name}_{i:05d}.npy")
        audio = trim(audio.astype(np.float64))
        audio16 = to_16k(audio).astype(np.float32)
        start = cursor
        chunks.append(audio16)
        end = start + len(audio16) / SR
        rendered.append(Rendered(t["speaker"], t["text"], start, end, t.get("src", "")))
        gap = float(rng.uniform(*GAP_RANGE_S))
        chunks.append(np.zeros(int(gap * SR), dtype=np.float32))
        cursor = end + gap

    audio = np.concatenate(chunks)
    peak = float(np.abs(audio).max())
    if peak > 0.97:  # avoid clipping after float->int16
        audio = audio * (0.97 / peak)
    pcm = np.clip(np.rint(audio * 32767.0), -32768, 32767).astype("<i2")

    DATA.mkdir(parents=True, exist_ok=True)
    GT.mkdir(parents=True, exist_ok=True)
    wav_path = DATA / f"{name}.wav"
    with wave.open(str(wav_path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(pcm.tobytes())

    labels = [s["label"] for s in speakers]
    rttm = "".join(
        f"SPEAKER {name} 1 {r.start_s:.3f} {r.end_s - r.start_s:.3f} <NA> <NA> {labels[r.speaker]} <NA> <NA>\n"
        for r in rendered
    )
    (GT / f"{name}.rttm").write_text(rttm)

    duration = len(pcm) / SR
    payload = {
        "file": f"data/{name}.wav",
        "sample_rate": SR,
        "duration_s": round(duration, 3),
        "num_speakers": len(speakers),
        "source_mix": spec.get("source_mix", {}),
        "speakers": [
            {"id": i, "label": s["label"], "voice": s["voice"], "f0_hz": s["f0"], "gender": s["gender"], "accent": s["accent"]}
            for i, s in enumerate(speakers)
        ],
        "segments": [
            {
                "speakerId": r.speaker,
                "label": labels[r.speaker],
                "startMs": int(round(r.start_s * 1000)),
                "endMs": int(round(r.end_s * 1000)),
                "text": r.text,
                "src": r.src,
            }
            for r in rendered
        ],
        "text": " ".join(r.text for r in rendered),
        "words": sum(len(r.text.split()) for r in rendered),
        "turns": len(rendered),
        "speech_s": round(sum(r.end_s - r.start_s for r in rendered), 3),
    }
    (GT / f"{name}.json").write_text(json.dumps(payload, indent=1))
    size_mb = wav_path.stat().st_size / 1e6
    print(
        f"  {name}: {duration/60:.2f} min, {size_mb:.1f} MB, {payload['turns']} turns, "
        f"{payload['words']} words, {payload['speech_s']/duration:.0%} speech",
        flush=True,
    )
    return {"id": name, "duration_s": payload["duration_s"], "size_mb": round(size_mb, 1),
            "turns": payload["turns"], "words": payload["words"], "num_speakers": len(speakers)}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--plan", default=str(DATA / "plan.json"))
    ap.add_argument("--only", action="append")
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--seed", type=int, default=20260927)
    a = ap.parse_args()

    plan = json.loads(Path(a.plan).read_text())
    files = plan["files"]
    if a.only:
        files = [f for f in files if f["id"] in set(a.only)]
    results = []
    for i, spec in enumerate(files):
        print(f"[{i+1}/{len(files)}] {spec['id']} ({spec['num_speakers']} speakers)", flush=True)
        rng = np.random.default_rng(a.seed + i)
        results.append(render_file(spec, rng, a.workers))
    (ROOT / "data" / "rendered.json").write_text(json.dumps(results, indent=1))
    print(json.dumps(results, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
