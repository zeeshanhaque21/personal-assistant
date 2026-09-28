#!/usr/bin/env python3
"""Draw a rendered conversation as a PNG: waveform envelope over per-speaker turn lanes.

Used for the progress page (the item's screenshot) and as a quick visual check that a file really is a
multi-voice conversation of the claimed duration. No image library is used - the PNG is encoded here
with zlib + struct, so this runs in the same venv as the renderer.

    bench/audio_synth/.venv/bin/python bench/audio_synth/waveform_png.py conv_060_a [out.png]
"""
from __future__ import annotations

import json
import struct
import sys
import wave
import zlib
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent
DATA = ROOT / "data"
GT = ROOT / "gt"

W, H = 1600, 520
WAVE_H = 300
LANE_TOP = WAVE_H + 30
LANE_H = H - LANE_TOP - 10
BG = (18, 20, 26)
GRID = (44, 48, 58)
WAVE = (150, 205, 255)
#: Distinct, high-contrast lane colours (one per speaker).
LANE = [
    (255, 122, 89), (108, 214, 160), (255, 205, 92), (168, 146, 255), (98, 200, 255),
    (255, 145, 200),
]


def _chunk(tag: bytes, data: bytes) -> bytes:
    return (struct.pack(">I", len(data)) + tag + data
            + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))


def write_png(path: Path, rows: list[bytearray]) -> None:
    """`rows` is a list of RGB byte rows, top to bottom."""
    raw = b"".join(b"\x00" + bytes(r) for r in rows)
    path.write_bytes(
        b"\x89PNG\r\n\x1a\n"
        + _chunk(b"IHDR", struct.pack(">IIBBBBB", W, H, 8, 2, 0, 0, 0))
        + _chunk(b"IDAT", zlib.compress(raw, 6))
        + _chunk(b"IEND", b"")
    )


def px(rows: list[bytearray], x: int, y: int, c: tuple[int, int, int]) -> None:
    if 0 <= x < W and 0 <= y < H:
        i = x * 3
        rows[y][i : i + 3] = bytes(c)


def vline(rows: list[bytearray], x: int, y0: int, y1: int, c: tuple[int, int, int]) -> None:
    for y in range(max(0, y0), min(H, y1 + 1)):
        px(rows, x, y, c)


def hline(rows: list[bytearray], y: int, x0: int, x1: int, c: tuple[int, int, int]) -> None:
    for x in range(max(0, x0), min(W, x1 + 1)):
        px(rows, x, y, c)


def main() -> int:
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    name = sys.argv[1]
    out = Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / "baseline" / f"{name}.png"
    out.parent.mkdir(parents=True, exist_ok=True)

    with wave.open(str(DATA / f"{name}.wav")) as w:
        sr, n = w.getframerate(), w.getnframes()
        pcm = np.frombuffer(w.readframes(n), dtype="<i2").astype(np.float64)
    gt = json.loads((GT / f"{name}.json").read_text())
    speakers = gt["speakers"]
    dur = n / sr

    rows = [bytearray(bytes(BG) * W) for _ in range(H)]

    # Waveform: per-column min/max envelope, so transients survive downsampling.
    peak = float(np.abs(pcm).max()) or 1.0
    mid = WAVE_H // 2
    step = max(1, n // W)
    for x in range(W):
        a, b = x * step, min(n, (x + 1) * step)
        if a >= b:
            break
        lo, hi = pcm[a:b].min() / peak, pcm[a:b].max() / peak
        vline(rows, x, mid - int(hi * (mid - 4)), mid - int(lo * (mid - 4)), WAVE)
    hline(rows, mid, 0, W - 1, GRID)

    # Time gridlines every 5 minutes.
    for t in range(300, int(dur) + 1, 300):
        x = int(W * t / dur)
        vline(rows, x, 0, WAVE_H - 1, GRID)
        vline(rows, x, LANE_TOP, H - 1, GRID)

    # One lane per speaker, each turn drawn as a bar at that speaker's lane.
    lane_h = max(1, LANE_H // max(1, len(speakers)))
    for i, s in enumerate(speakers):
        y0 = LANE_TOP + i * lane_h
        hline(rows, y0 + lane_h - 1, 0, W - 1, GRID)
        c = LANE[i % len(LANE)]
        for seg in gt["segments"]:
            if seg["speakerId"] != s["id"]:
                continue
            x0 = int(W * (seg["startMs"] / 1000) / dur)
            x1 = int(W * (seg["endMs"] / 1000) / dur)
            for x in range(x0, max(x0 + 1, x1)):
                vline(rows, x, y0 + 2, y0 + lane_h - 3, c)

    write_png(out, rows)
    print(f"{out}  {W}x{H}  {dur/60:.1f} min  {len(speakers)} speakers  {len(gt['segments'])} turns")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
