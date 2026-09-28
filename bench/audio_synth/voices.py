#!/usr/bin/env python3
"""Kokoro voice catalog and per-file speaker casting.

`VOICES` is the English-only subset of Kokoro v1.0's 54 voices; the AMI and generated scripts are
English, so non-English voices would mispronounce them. Every F0 is **measured on this machine** by
`probe_f0.py` (autocorrelation over voiced 40 ms frames, median across the sentence below) - not copied
from documentation. The raw measurements are in `voices_measured.json`.

Cast sizes 2..5 need maximally separable voices inside one file, because the speaker-attributed metrics
(cpWER, DER) are only meaningful when the ground-truth speakers are actually distinguishable by pitch.
`cast()` therefore runs a greedy max-min selection: seed from the pool at a per-file offset, then
repeatedly add the voice that maximizes the minimum F0 distance to the voices already chosen. This is
deterministic, gives a different (still well-separated) cast per file, and never needs a hand-tuned table.
"""
from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class Voice:
    name: str
    f0: float
    gender: str  # "m" | "f"
    accent: str  # "us" | "gb"

    @property
    def lang(self) -> str:
        """espeak/misaki language tag handed to Kokoro."""
        return "en-gb" if self.accent == "gb" else "en-us"


#: Median F0 (Hz), measured 2026-09-27 with `probe_f0.py`, ascending.
VOICES: tuple[Voice, ...] = (
    Voice("am_onyx", 87.3, "m", "us"),
    Voice("bm_lewis", 105.3, "m", "gb"),
    Voice("am_echo", 109.1, "m", "us"),
    Voice("am_puck", 111.1, "m", "us"),
    Voice("am_michael", 118.5, "m", "us"),
    Voice("am_adam", 120.6, "m", "us"),
    Voice("bm_daniel", 126.3, "m", "gb"),
    Voice("am_fenrir", 133.3, "m", "us"),
    Voice("bm_george", 142.0, "m", "gb"),
    Voice("af_nicole", 165.5, "f", "us"),
    Voice("bf_emma", 183.2, "f", "gb"),
    Voice("af_sarah", 195.1, "f", "us"),
    Voice("af_heart", 200.0, "f", "us"),
    Voice("bf_isabella", 203.4, "f", "gb"),
    Voice("af_jessica", 208.7, "f", "us"),
    Voice("bf_alice", 216.2, "f", "gb"),
)

#: Minimum pairwise F0 separation a cast must keep, in Hz.
MIN_SEPARATION = 12.0

BY_NAME = {v.name: v for v in VOICES}


def cast(k: int, ordinal: int = 0) -> list[Voice]:
    """`k` distinct voices, greedily maximizing the minimum pairwise F0 gap.

    `ordinal` rotates the seed so successive files of the same cast size get different voices.
    Raises when the resulting cast would be too close to separate by pitch.
    """
    if not 1 <= k <= len(VOICES):
        raise ValueError(f"cast size {k} out of range 1..{len(VOICES)}")
    picked = [VOICES[ordinal % len(VOICES)]]
    while len(picked) < k:
        # Alternate genders first (so a 4-speaker meeting is not four men), then maximize the F0 gap.
        counts = {g: sum(1 for p in picked if p.gender == g) for g in "mf"}
        need = "f" if counts["f"] < counts["m"] else ("m" if counts["m"] < counts["f"] else None)
        cands = [v for v in VOICES if v not in picked and (need is None or v.gender == need)]
        if not cands:
            cands = [v for v in VOICES if v not in picked]
        picked.append(max(cands, key=lambda v: (min(abs(v.f0 - p.f0) for p in picked), -v.f0)))
    picked.sort(key=lambda v: v.f0)
    gaps = [b.f0 - a.f0 for a, b in zip(picked, picked[1:])]
    if gaps and min(gaps) < MIN_SEPARATION:
        raise ValueError(f"cast k={k} ordinal={ordinal} too close: {gaps}")
    return picked


def describe(k: int, ordinal: int = 0) -> str:
    return ", ".join(f"{v.name}({v.f0:.0f}Hz,{v.gender},{v.accent})" for v in cast(k, ordinal))


if __name__ == "__main__":
    import argparse

    ap = argparse.ArgumentParser()
    ap.add_argument("--cast", type=int, action="append")
    ap.add_argument("--ordinals", type=int, default=3)
    a = ap.parse_args()
    for k in a.cast or [2, 3, 4, 5]:
        for o in range(a.ordinals):
            print(f"k={k} ordinal={o}: {describe(k, o)}")
