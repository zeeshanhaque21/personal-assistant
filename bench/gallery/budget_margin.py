#!/usr/bin/env python3
"""How much headroom do the frozen Gallery prompts actually have?

Why this exists
---------------
`selection.json` freezes every prompt against

    input_budget_tokens = max_tokens - system_prompt_tokens - output_reserve
                        = 4000 - 813 - 512 = 2675 tokens -> 6971 chars @ 2.606

and the frozen prompts land on 6970 chars, i.e. **one character** under that ceiling. That is a
zero-margin plan, and it rests on `system_prompt_tokens = 813` being right. 813 is *not*
device-measured: `select_cases.py:58` derives it from the bundled system prompt's source length
(2061 chars with send-email off, 2119 with it on) divided by the same 2.606 ratio. If Gallery's
real prompt-side overhead is one token larger, every one of the 33 cases renders

    Input token ids are too long. Exceeding the maximum number of tokens allowed: N >= 4000

and the scored run yields zero intents.

The device measurement that exists
----------------------------------
One case (tag `smoke`, id `ami-011`) overflowed on a real device and Gallery said so verbatim:

    11932 prompt chars -> 4578 input tokens, limit 4000

Note what 4578 means: it is the *whole* input side (Gallery's system prompt + skill descriptions +
the user prompt), because that is what the engine rejects. So

    H2 (blended):  tokens_in = chars / 2.606            -> 11932/2.606 = 4578   MATCHES exactly
    H1 (additive): tokens_in = 813 + chars / 2.606      -> 813 + 4578 = 5391    OFF by 813

H1 is the model `select_cases.py` encodes, and it contradicts the one measurement we have. H2
reproduces it to the token. If H2 is right, the 2.606 ratio already absorbs the system prompt and
adding 813 again double-counts it, which means the frozen selection is *needlessly* conservative
and could have carried ~9095-char prompts.

This script does not decide between them - one device run at a known prompt size does that. It
reports the margin under both, so the run either has the headroom it needs or fails loudly here
instead of on the phone.

Usage:
    /usr/bin/python3 bench/gallery/budget_margin.py
    /usr/bin/python3 bench/gallery/budget_margin.py --json
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent

#: The device overflow, verbatim from Gallery's rendered chat (tag `smoke`, id `ami-011`).
MEASURED_PROMPT_CHARS = 11932
MEASURED_INPUT_TOKENS = 4578

#: Gallery's rendered failure text, and the two things it pins down.
REJECT_LIMIT_TOKENS = 4000


def load_prompts(path: Path) -> list[dict]:
    rows = []
    with path.open() as fh:
        for line in fh:
            if line.strip():
                rows.append(json.loads(line))
    return rows


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--selection", default=str(HERE / "selection.json"))
    ap.add_argument("--prompts", default=str(HERE / "selected_prompts.jsonl"))
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    sel = json.loads(Path(args.selection).read_text())
    rows = load_prompts(Path(args.prompts))

    max_tokens = sel["max_tokens"]
    sys_tokens = sel["system_prompt_tokens"]
    reserve = sel["output_reserve_tokens"]
    cpt = sel["chars_per_token"]

    # --- 1. does the harness's own ratio reproduce the one device measurement? ---------------
    h2_from_measure = MEASURED_PROMPT_CHARS / cpt
    h1_from_measure = sys_tokens + h2_from_measure

    # --- 2. margins for the frozen prompts under both models ---------------------------------
    chars = sorted(len(r["prompt"]) for r in rows)
    frozen_max = chars[-1]

    # H1: what select_cases.py assumes. Ceiling on chars.
    h1_char_ceiling = (max_tokens - sys_tokens - reserve) * cpt
    # H2: what the measurement supports. Ceiling on chars.
    h2_char_ceiling = (max_tokens - reserve) * cpt

    out = {
        "n_cases": len(rows),
        "frozen_prompt_chars": {"min": chars[0], "median": chars[len(chars) // 2], "max": frozen_max},
        "harness_model": {
            "formula": "sys + chars/cpt + reserve <= max_tokens",
            "system_prompt_tokens": sys_tokens,
            "system_prompt_tokens_source": "derived from bundled prompt source length, NOT measured",
            "char_ceiling": round(h1_char_ceiling, 1),
            "margin_chars": round(h1_char_ceiling - frozen_max, 1),
            "predicted_tokens_for_frozen_max": round(sys_tokens + frozen_max / cpt + reserve, 1),
        },
        "measured_model": {
            "formula": "chars/cpt + reserve <= max_tokens  (system prompt absorbed by the ratio)",
            "char_ceiling": round(h2_char_ceiling, 1),
            "margin_chars": round(h2_char_ceiling - frozen_max, 1),
            "predicted_tokens_for_frozen_max": round(frozen_max / cpt + reserve, 1),
        },
        "device_measurement": {
            "prompt_chars": MEASURED_PROMPT_CHARS,
            "input_tokens_reported_by_gallery": MEASURED_INPUT_TOKENS,
            "limit": REJECT_LIMIT_TOKENS,
            "harness_model_predicts": round(h1_from_measure, 1),
            "measured_model_predicts": round(h2_from_measure, 1),
            "harness_model_error": round(h1_from_measure - MEASURED_INPUT_TOKENS, 1),
            "measured_model_error": round(h2_from_measure - MEASURED_INPUT_TOKENS, 1),
        },
    }

    if args.json:
        print(json.dumps(out, indent=1))
        return 0

    d = out["device_measurement"]
    print("device measurement (ami-011, tag smoke):")
    print(f"  prompt {d['prompt_chars']} chars -> Gallery reported {d['input_tokens_reported_by_gallery']} input tokens (limit {d['limit']})")
    print(f"  harness model (sys + chars/cpt) predicts {d['harness_model_predicts']}  -> error {d['harness_model_error']:+.1f}")
    print(f"  measured model (chars/cpt)      predicts {d['measured_model_predicts']}  -> error {d['measured_model_error']:+.1f}")
    print()
    print(f"frozen prompts: n={out['n_cases']} max={frozen_max} chars")
    for key, label in (("harness_model", "H1 harness model"), ("measured_model", "H2 measured model")):
        m = out[key]
        verdict = "OK" if m["margin_chars"] > 0 else "OVERFLOW"
        print(f"  {label:18} ceiling {m['char_ceiling']:>7.1f} chars  margin {m['margin_chars']:>8.1f}  {verdict}")
        print(f"    {m['formula']}")
    print()
    hm = out["harness_model"]
    if hm["margin_chars"] <= 0:
        print("VERDICT: the frozen selection does NOT fit the harness's own budget. Re-freeze smaller.")
    elif hm["margin_chars"] < 100:
        print(f"VERDICT: {hm['margin_chars']:.0f} chars of margin under the harness's model - this is a")
        print("         zero-margin plan. The 813 figure is source-derived, not measured, so any")
        print("         extra system-prompt token overflows all 33 cases. The device measurement")
        print(f"         above supports the looser model, which has {out['measured_model']['margin_chars']:.0f} chars to spare.")
        print("         Decisive test: one device case at a known prompt size, read the reported token count.")
    else:
        print("VERDICT: fits both models with margin.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
