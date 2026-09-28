#!/usr/bin/env python3
"""Build the render plan: multi-speaker conversation scripts sized to target durations.

Two text sources are spliced into one continuous, overlap-free turn stream per file:

* **AMI** (`ami_turns.py`) supplies natural meeting turn-taking. Its transcriptions spell every number
  out and contain no action items, so on their own they would not exercise the LLM-action benchmark.
* **OmniRoute-generated segments** (`llm_segments.py`) supply meetings whose participants state dates,
  times, email addresses, budgets and reminders. One is spliced in roughly every `ACTION_EVERY_S` of
  audio, so a long recording keeps producing actionable utterances throughout.

Each file gets a distinct set of AMI meetings (no meeting is reused across files) and a distinct Kokoro
cast from `voices.py`.

Sizing is exact rather than guessed: the duration model is the same one the renderer realises
(`words / WORDS_PER_SEC` of speech plus one inter-turn gap per turn), so the builder walks the turn
stream accumulating that estimate and stops at the target. `WORDS_PER_SEC` was measured on this machine
over 30 AMI turns (462 words -> 122.1 s of trimmed 16 kHz speech).

    bench/audio_synth/.venv/bin/python bench/audio_synth/build_set.py
"""
from __future__ import annotations

import argparse
import json
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
from ami_turns import ZIP, meeting_turns  # noqa: E402
from voices import cast  # noqa: E402

DATA = ROOT / "data"
CACHE = ROOT / "cache"

#: Words per second of *speech* (excluding inter-turn gaps). The first estimate (3.785) was measured
#: over 30 AMI turns only; measured over the seven rendered files (Kokoro voices differ in rate) the
#: mean is 3.15, so the old value overshot every target by 20-35%. `verify_set.py` re-measures this.
WORDS_PER_SEC = 3.15
#: Mean of `render.GAP_RANGE_S`; confirmed at 0.452 s/turn over the rendered set.
MEAN_GAP_S = 0.45
#: Matches `render.LEAD_IN_S`.
LEAD_IN_S = 0.25
#: Splice one generated action segment per this much audio.
ACTION_EVERY_S = 480.0
#: Overshoot factor, so every rendered file lands at or above its required duration.
MARGIN = 1.03
#: Minimum share of the least-talkative selected speaker; meetings below it are used only if needed.
BALANCE_MIN = 0.15

#: id, target seconds, speaker count.
SET: tuple[tuple[str, float, int], ...] = (
    ("conv_005_a", 300, 2),
    ("conv_005_b", 300, 3),
    ("conv_005_c", 300, 4),
    ("conv_030_a", 1800, 2),
    ("conv_030_b", 1800, 3),
    ("conv_030_c", 1800, 4),
    ("conv_060_a", 3600, 5),
    ("conv_060_b", 3600, 4),
    ("conv_180_a", 10800, 4),
)


def turn_s(text: str) -> float:
    """Rendered wall duration of one turn: its speech plus the gap that follows it."""
    return len(text.split()) / WORDS_PER_SEC + MEAN_GAP_S


def load_meetings() -> list[dict]:
    """Meeting metadata from the cached listing: turn/word counts and per-speaker word shares."""
    rows = []
    for line in (CACHE / "ami_meetings.tsv").read_text().splitlines():
        if not line.strip():
            continue
        name, turns, words, speakers, shares = line.split("\t")
        rows.append({"name": name, "turns": int(turns.split("=")[1]),
                     "words": int(words.split("=")[1]), "speakers": int(speakers.split("=")[1]),
                     "shares": [float(x) for x in shares.split("=")[1].split(",")]})
    rows.sort(key=lambda r: (-r["words"], r["name"]))
    return rows


def best_subset(shares: list[float], k: int) -> tuple[float, list[int]]:
    """The `k` letters whose renormalized word shares are most even.

    Returns the worst share inside that subset (its balance, higher is better) and the letter indices,
    ordered by first appearance later. Ties break toward the subset with more speech.
    """
    import itertools

    best: tuple[float, list[int]] | None = None
    for combo in itertools.combinations(range(len(shares)), min(k, len(shares))):
        total = sum(shares[i] for i in combo) or 1.0
        bal = min(shares[i] for i in combo) / total
        cand = (bal, -total, list(combo))
        if best is None or cand > best:
            best = cand
    assert best is not None
    return best[0], sorted(best[2])


def map_speakers(turns: list[dict], k: int, meeting: str, keep: set[str]) -> list[dict]:
    """Renumber the kept AMI speakers 0..k-1 in order of first appearance."""
    mapping: dict[str, int] = {}
    for t in turns:
        if t.speaker in keep and t.speaker not in mapping:
            mapping[t.speaker] = len(mapping)
    return [
        {"speaker": mapping[t.speaker], "text": t.text, "src": f"ami:{meeting}:{t.speaker}"}
        for t in turns
        if t.speaker in keep
    ]


def build_file(zf, spec: tuple[str, float, int], rows: list[dict], used: set[str],
               llm: dict[int, list[dict]], ordinal: int) -> dict:
    name, target_s, k = spec
    target = target_s * MARGIN
    # AMI supplies at most four speakers; for k == 5 the generated segments own the fifth voice.
    ami_k = min(k, 4)

    # Dialogue budget: the generated segments take a known slice, AMI fills the rest.
    pool = llm[k]
    remap = {i: i - 1 for i in range(1, k + 1)} if k < 5 else {1: 0, 2: 1, 3: 2, 4: 3, 5: 4}
    # Place splices at even fractions of the target, always at least one so short files carry actions too.
    n_splices = max(1, round(target / ACTION_EVERY_S))
    splice_at = [target * (i + 0.5) / n_splices for i in range(n_splices)]
    seg_s = sum(turn_s(t["text"]) for seg in pool for t in seg["turns"]) / len(pool)
    splice_s = seg_s * n_splices
    ami_budget_s = target - splice_s

    # Walk unused meetings, preferring well-balanced ones, taking turns until the AMI budget is covered.
    def tier(r: dict) -> tuple:
        bal, _ = best_subset(r["shares"], ami_k)
        return (0 if bal >= BALANCE_MIN else 1, -r["words"], r["name"])

    ami_turns: list[dict] = []
    covered = 0.0
    for r in sorted(rows, key=tier):
        if covered >= ami_budget_s:
            break
        if r["name"] in used:
            continue
        used.add(r["name"])
        _, letters = best_subset(r["shares"], ami_k)
        keep = {chr(ord("A") + i) for i in letters}
        for t in map_speakers(meeting_turns(zf, r["name"]), ami_k, r["name"], keep):
            ami_turns.append(t)
            covered += turn_s(t["text"])
            if covered >= ami_budget_s:
                break
    if covered < ami_budget_s:
        raise SystemExit(f"AMI corpus exhausted for {name}: covered {covered:.0f}s of {ami_budget_s:.0f}s")

    # Splice generated action segments at even marks through the AMI stream.
    out: list[dict] = []
    total_s = LEAD_IN_S
    action_idx = 0
    for t in ami_turns:
        if action_idx < n_splices and total_s >= splice_at[action_idx]:
            seg = pool[action_idx % len(pool)]
            action_idx += 1
            for gt in seg["turns"]:
                out.append({"speaker": remap[gt["speaker"]], "text": gt["text"], "src": f"llm:{seg['id']}"})
                total_s += turn_s(gt["text"])
        out.append(t)
        total_s += turn_s(t["text"])

    voices = cast(k, ordinal=ordinal)
    speakers = [
        {"label": f"Speaker {i+1}", "voice": v.name, "lang": v.lang, "f0": v.f0,
         "gender": v.gender, "accent": v.accent}
        for i, v in enumerate(voices)
    ]
    sources: dict[str, int] = {}
    for t in out:
        key = t["src"].split(":")[0]
        sources[key] = sources.get(key, 0) + 1
    est = LEAD_IN_S + sum(turn_s(t["text"]) for t in out)
    return {
        "id": name,
        "target_s": target_s,
        "est_s": round(est, 1),
        "num_speakers": k,
        "meetings": sorted({t["src"].split(":")[1] for t in out if t["src"].startswith("ami:")}),
        "speakers": speakers,
        "turns": out,
        "source_mix": sources,
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(DATA / "plan.json"))
    a = ap.parse_args()

    rows = load_meetings()
    llm_raw = json.loads((DATA / "llm_segments.json").read_text())["segments"]
    llm: dict[int, list[dict]] = {}
    for s in llm_raw:
        llm.setdefault(s["k"], []).append(s)
    for k, v in llm.items():
        if len(v) < 3:
            raise SystemExit(f"need >=3 generated segments for k={k}, have {len(v)}")

    used: set[str] = set()
    files = []
    with zipfile.ZipFile(ZIP) as zf:
        for i, spec in enumerate(SET):
            f = build_file(zf, spec, rows, used, llm, ordinal=i)
            files.append(f)
            print(
                f"{f['id']}: k={f['num_speakers']} est={f['est_s']/60:.2f} min "
                f"target={f['target_s']/60:.0f} min turns={len(f['turns'])} "
                f"words={sum(len(t['text'].split()) for t in f['turns'])} "
                f"src={f['source_mix']} meetings={','.join(f['meetings'])}"
            )
    DATA.mkdir(parents=True, exist_ok=True)
    Path(a.out).write_text(json.dumps({"files": files}, indent=1))
    print(f"wrote {a.out}: {len(files)} files, {len(used)} distinct AMI meetings used")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
