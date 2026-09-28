#!/usr/bin/env python3
"""Generate action-rich meeting dialogue with OmniRoute, for insertion into the Kokoro audio set.

The AMI corpus gives natural turn-taking but contains no digits at all (its transcriptions spell every
number out) and no action items. The same audio has to feed both the STT/diarization benchmark and the
LLM-action benchmark, so every generated file interleaves these segments: meetings whose participants
state dates, times, email addresses, phone numbers and reminders explicitly.

Uses the shared OmniRoute client `bench/actions/llm.py` read-only (streaming route
`wbuddy/deepseek-v4.1-flash`, disk-cached by request hash), so re-runs are free.

    bench/audio_synth/.venv/bin/python bench/audio_synth/llm_segments.py
"""
from __future__ import annotations

import json
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
sys.path.insert(0, str(REPO / "bench" / "actions"))

import llm  # noqa: E402  (shared OmniRoute client, read-only)

OUT = ROOT / "data" / "llm_segments.json"

#: Cast sizes to cover, and how many segments per size.
CAST_SIZES = (2, 3, 4, 5)
PER_CAST = 3
TARGET_WORDS = 420

SYSTEM = """You write realistic transcripts of workplace meetings for a speech-recognition benchmark.

Rules:
- Output JSON only, no prose, matching: {"turns": [{"speaker": <int 1..K>, "text": "<sentence>"}]}
- Exactly K distinct speaker numbers appear, numbered 1..K, all of them speaking.
- Turns are consecutive and never overlap; no stage directions, no brackets, no timestamps, no speaker names.
- Plain spoken English sentences. Use digits for numbers, times and dates (e.g. "March 14", "3:30 pm",
  "10 mg", "$4,200"). Spell out nothing that a person would say as a number.
- Include at least 6 concrete action items spread over the meeting: explicit dates, times, deadlines,
  email addresses (someone@example.com), phone numbers, reminders and assigned owners.
- Keep every turn under 40 words. Vary turn length; some turns are one short sentence.
- Do not use the word "overlap" or any meta commentary."""


def prompt(k: int, seed: int, offset: int) -> list[dict]:
    topics = [
        "quarterly budget review for a regional sales team",
        "planning a product launch for a hardware accessory",
        "a clinical trial recruitment sync",
        "triaging an incident and agreeing follow-ups",
        "scheduling a conference talk and travel",
        "a hiring loop debrief and offer timeline",
        "a warehouse inventory and supplier call",
        "a school district facilities committee meeting",
        "a podcast episode planning call",
        "a nonprofit fundraiser coordination meeting",
        "a construction punch-list walkthrough",
        "a customer escalation review for an API outage",
    ]
    topic = topics[(seed * 7 + offset * 3 + k) % len(topics)]
    user = (
        f"Write a meeting transcript with exactly {k} participants about {topic}. "
        f"About {TARGET_WORDS} words of dialogue in total. "
        f"Participants are numbered 1 to {k}. Return JSON only."
    )
    return [{"role": "system", "content": SYSTEM}, {"role": "user", "content": user}]


def clean(text: str) -> str:
    text = text.replace("—", " - ").replace("–", " - ").replace("“", '"').replace("”", '"')
    text = text.replace("’", "'").replace("…", "...").replace("&", " and ")
    return " ".join(text.split()).strip()


def generate(k: int, offset: int) -> dict:
    payload, response = llm.complete_json(
        "generator", prompt(k, 0, offset), temperature=0.85, max_tokens=3000, cache_tag="kokoro_seg_v1"
    )
    turns = payload["turns"] if isinstance(payload, dict) else payload
    out = []
    for t in turns:
        spk = int(t["speaker"])
        text = clean(str(t["text"]))
        if not text:
            continue
        out.append({"speaker": min(max(spk, 1), k), "text": text})
    used = sorted({t["speaker"] for t in out})
    if used != list(range(1, k + 1)):
        raise ValueError(f"k={k} offset={offset}: speakers {used} != 1..{k}")
    words = sum(len(t["text"].split()) for t in out)
    return {
        "id": f"llm_k{k}_{offset:02d}",
        "k": k,
        "route": response.get("route"),
        "cached": response.get("cached"),
        "words": words,
        "turns": out,
    }


def main() -> int:
    jobs = [(k, o) for k in CAST_SIZES for o in range(PER_CAST)]
    results: list[dict] = []
    with ThreadPoolExecutor(max_workers=4) as pool:
        for res in pool.map(lambda a: generate(*a), jobs):
            results.append(res)
            print(f"{res['id']}: {len(res['turns'])} turns, {res['words']} words, route={res['route']}", flush=True)
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps({"segments": results}, indent=1))
    print(f"wrote {OUT} ({len(results)} segments, {sum(r['words'] for r in results)} words)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
