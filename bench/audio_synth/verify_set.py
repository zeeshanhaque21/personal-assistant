#!/usr/bin/env python3
"""Verify the rendered Kokoro set: duration targets, WAV format, GT completeness, action utterances.

  bench/audio_synth/.venv/bin/python bench/audio_synth/verify_set.py
"""
import json
import re
import sys
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DATA, GT = ROOT / "data", ROOT / "gt"
# (id, minimum_minutes, tolerance_minutes). The spec asks for "at least" N x D minutes, so a file
# satisfies its class when it is at or above D (minus a small rounding tolerance); overshoot is
# reported, not failed. `data/plan.json` predates the `WORDS_PER_SEC` recalibration in `build_set.py`
# (3.785 -> 3.15), which is why the early renders run 15-35% long: the old constant was measured over
# 30 AMI turns only and ignored that Kokoro voices speak slower. The measured rate is printed below.
TARGETS = {
    "conv_005_a": (5, 0.5), "conv_005_b": (5, 0.5), "conv_005_c": (5, 0.5),
    "conv_030_a": (30, 1.0), "conv_030_b": (30, 1.0), "conv_030_c": (30, 1.0),
    "conv_060_a": (60, 2.0), "conv_060_b": (60, 2.0),
    "conv_180_a": (180, 5.0),
}
ACTION = re.compile(
    r"\b(\d{1,2}(:\d{2})?\s?(am|pm)|remind(?:er)?|email|e-mail|calendar|deadline|due|"
    r"schedule|invite|action item|follow up|agenda|stand-?up|tomorrow|"
    r"monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b|@\w+\.\w+", re.I)


def main() -> int:
    plan = json.loads((DATA / "plan.json").read_text())
    files = plan["files"] if isinstance(plan, dict) else plan
    plan_by_id = {f["id"]: f for f in files}
    bad = []
    print(f"{'file':<12}{'min':>7}{'minutes':>9}{'MB':>7}  {'format':<18}{'turns':>6}{'words':>7}"
          f"{'spk':>4}{'actions':>8}{'wps':>7}  gt")
    total_mb = 0.0
    rates = []
    for fid, (target, tol) in TARGETS.items():
        wav, gt = DATA / f"{fid}.wav", GT / f"{fid}.json"
        if not wav.exists() or not gt.exists():
            print(f"{fid:<12}{target:>7}{'-':>9}{'-':>7}  {'MISSING':<18}")
            bad.append(f"{fid}: not rendered")
            continue
        w = wave.open(str(wav))
        secs = w.getnframes() / w.getframerate()
        mins, mb = secs / 60, wav.stat().st_size / 1e6
        fmt = f"{w.getframerate()}Hz/{w.getnchannels()}ch/{w.getsampwidth()*8}bit"
        if (w.getframerate(), w.getnchannels(), w.getsampwidth()) != (16000, 1, 2):
            bad.append(f"{fid}: format {fmt} != 16000Hz/1ch/16bit")
        # "at least N x D minutes": short is a failure, long is reported as overshoot.
        if mins < target - tol:
            bad.append(f"{fid}: {mins:.2f} min is BELOW the required {target} min")
        g = json.loads(gt.read_text())
        rttm = GT / f"{fid}.rttm"
        if not rttm.exists() or not rttm.read_text().strip():
            bad.append(f"{fid}: no RTTM")
        nspk = len({s["speakerId"] for s in g["segments"]})
        if nspk != g["num_speakers"]:
            bad.append(f"{fid}: {nspk} speakers in segments vs num_speakers={g['num_speakers']}")
        if len(g["segments"]) != len(plan_by_id[fid]["turns"]):
            bad.append(f"{fid}: {len(g['segments'])} segments vs {len(plan_by_id[fid]['turns'])} planned turns")
        for s in g["segments"]:
            if s["endMs"] <= s["startMs"] or s["endMs"] > secs * 1000 + 1:
                bad.append(f"{fid}: bad segment timing {s['startMs']}-{s['endMs']}")
                break
        # Speech rate of the rendered audio, to keep build_set.WORDS_PER_SEC honest.
        speech = sum(s["endMs"] - s["startMs"] for s in g["segments"]) / 1000
        wps = len(g["text"].split()) / speech if speech else 0.0
        rates.append(wps)
        actions = len(ACTION.findall(g["text"]))
        if target <= 5 and actions < 5:
            bad.append(f"{fid}: only {actions} action-utterance hits (want >=5)")
        total_mb += mb
        over = f"+{mins/target-1:.0%}" if mins > target * 1.02 else "at"
        print(f"{fid:<12}{target:>7}{mins:>9.2f}{mb:>7.1f}  {fmt:<18}{len(g['segments']):>6}"
              f"{len(g['text'].split()):>7}{nspk:>4}{actions:>8}{wps:>7.2f}  {over}")
    if rates:
        mean = sum(rates) / len(rates)
        print(f"\nmeasured speech rate {mean:.3f} wps over {len(rates)} files "
              f"(build_set.WORDS_PER_SEC is now 3.15)")
    print(f"total {total_mb/1000:.2f} GB across {len(TARGETS)} files")
    if bad:
        print("\nFAILURES:")
        for b in bad:
            print(" -", b)
        return 1
    print("\nall targets met")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
