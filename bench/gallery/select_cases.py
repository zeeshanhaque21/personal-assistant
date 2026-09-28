#!/usr/bin/env python3
"""Deterministically select the Gallery baseline subset from bench/actions/cases.jsonl.

Why a script and not a hand-written list: the P3 bar is "beat Gallery on the *same* case ids and
the *same* input bytes", so the subset and the exact prompt text have to be reproducible from the
corpus alone. Re-running this script on the same cases.jsonl always yields the same ids and the
same excerpt sha256s.

Selection rules (all from the text split; audio cases need a recorder and are out of scope here):

  * head-to-head pool: every non-`summarize` action of the case must be one Gallery can express
    (create_calendar_event / schedule_notification / interactive-map / send_email). Cases
    expecting contact/share/alarm_timer cannot be scored fairly against Gallery and are reported
    separately as a clearly-labelled non-head-to-head number.
  * at least `--n` cases (default 36), spread round-robin over the four types and the length
    strata, preferring cases that carry distractor utterances (`negatives`).
  * **measured** token budget, not the old 3.5 chars/token guess. Gallery passes
    `ConfigKeys.MAX_TOKENS` into `EngineConfig(maxNumTokens=...)`, which is a *total* sequence
    budget (input + output), so the real input cap is
    ``max_tokens - gallery_system_prompt_tokens - output_reserve``.
    The chars/token figure is measured: 11932 chars of prompt produced 4578 tokens
    (`Input token ids are too long ... 4578 >= 4000`), i.e. 2.606 chars/token for this
    speaker-tagged/timestamped transcript text with Gemma's tokenizer.
  * a case whose whole prompt does not fit gets an **excerpt**: a line-snapped window around the
    gold action utterance, expanded to the full budget so the neighbouring distractor utterances
    stay in. The window's char offsets and sha256 are recorded in `selection.json`, and the exact
    bytes are written to `selected_prompts.jsonl` so our P3 run replays the identical input.

Outputs (all inside bench/gallery/):
  selected_cases.txt      -- one case id per line, the frozen subset (the file P3 must match)
  selected_cases.jsonl    -- the same cases, verbatim, so score.py --cases can score the subset
  selected_prompts.jsonl  -- {"id","prompt","sha256_16"} the *exact* bytes both systems receive
  full_9type_cases.jsonl  -- h2h cases + an equal sample of unexpressible ones (reference only)
  selection.json          -- per-case reason, stratum, budget maths, window offsets + shas
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CASES = REPO / "bench" / "actions" / "cases.jsonl"

#: The ordering gate lives beside this script; importing it keeps one implementation of the
#: leak test. A corpus whose injected turn is clocked out of order (or whose gold utterance was
#: lost) measures the generator, not the model, so it must never be frozen into a selection.
sys.path.insert(0, str(HERE))
import check_ordering  # noqa: E402

#: The four action types Gallery can actually express (create_calendar_event, schedule_notification,
#: interactive-map skill, send_email intent). The other types (contact, share, alarm_timer) are not
#: head-to-head: see RESULTS.md section 5.3.
H2H_TYPES = ["calendar_event", "reminder", "maps", "email_draft"]

#: Measured, not assumed: 11932 prompt chars -> 4578 input tokens (the device's own error text).
CHARS_PER_TOKEN = 2.606
#: Gallery's own system instruction + the 9 enabled skill descriptions, measured from the source
#: (2061 chars with send-email off, 2119 with it on) -> 813 tokens at the measured ratio.
SYSTEM_PROMPT_TOKENS = 813
#: Reserve for the model's own output inside the same total budget.
OUTPUT_RESERVE_TOKENS = 512
#: Gallery's shipped default for Gemma-4-E4B-it (model_allowlists/1_0_19.json). Overridden by
#: --max-tokens once the UI slider value has been measured on device.
DEFAULT_MAX_TOKENS = 4000

#: prompt-token strata (measured tokens)
STRATA = (("short", 0, 3000), ("mid", 3000, 8000), ("long", 8000, 10**9))


def estimate_tokens(text: str) -> int:
    return int(len(text) / CHARS_PER_TOKEN) + 1


def render_transcript(case: dict) -> str:
    """Byte-identical to gallery_capture.render_transcript - the excerpt offsets depend on it."""
    lines = []
    for t in case.get("transcript") or []:
        spk = t.get("speaker") or t.get("speaker_id") or "SPEAKER"
        txt = (t.get("text") or "").strip()
        ts = t.get("start_s")
        if ts is None:
            lines.append(f"{spk}: {txt}")
        else:
            mm, ss = divmod(int(float(ts)), 60)
            lines.append(f"[{mm:02d}:{ss:02d}] {spk}: {txt}")
    return "\n".join(lines)


def prompt_head(case: dict) -> str:
    """Byte-identical to gallery_capture.prompt_head."""
    anchor = case.get("recording_datetime") or ""
    day = ""
    if anchor:
        try:
            day = datetime.fromisoformat(anchor).strftime(" (%A)")
        except ValueError:
            day = ""
    return f"Recording start: {anchor}{day}.\nTranscript of the recording:\n"


def build_prompt(case: dict) -> str:
    return prompt_head(case) + render_transcript(case)


def prompt_tokens(case: dict) -> int:
    return estimate_tokens(build_prompt(case))


def stratum(tokens: int) -> str:
    for name, lo, hi in STRATA:
        if lo <= tokens < hi:
            return name
    return "long"


def action_types(case: dict) -> list[str]:
    return [a["type"] for a in (case.get("expected") or {}).get("actions") or []]


def non_summarize(case: dict) -> list[str]:
    return [t for t in action_types(case) if t != "summarize"]


def negatives_reachable(case: dict, budget_chars: int | None = None) -> bool:
    """True when at least one distractor utterance fits a window that also covers the gold actions.

    The false-action rate is only meaningful if the excerpt still contains an utterance that must
    *not* fire an action; a distractor left outside the cut is simply not part of the task.
    """
    if not case.get("negatives"):
        return False
    acts, negs = _spans(case)
    if not acts or not negs:
        return False
    if budget_chars is None:
        budget_chars = int(
            (DEFAULT_MAX_TOKENS - SYSTEM_PROMPT_TOKENS - OUTPUT_RESERVE_TOKENS) * CHARS_PER_TOKEN
        )
    head = len(prompt_head(case))
    lo, hi = min(a for a, _ in acts), max(b for _, b in acts)
    for n0, n1 in negs:
        span = max(hi, n1) - min(lo, n0)
        if span + head <= budget_chars:
            return True
    return False


def _spans(case: dict) -> tuple[list[tuple[int, int]], list[tuple[int, int]]]:
    """(action, negative) utterance spans inside the rendered *transcript*."""
    tr = render_transcript(case)
    acts: list[tuple[int, int]] = []
    for a in (case.get("expected") or {}).get("actions") or []:
        if a.get("type") == "summarize":
            continue
        utt = ((a.get("evidence") or {}).get("utterance") or "").strip()
        if utt:
            i = tr.find(utt)
            if i >= 0:
                acts.append((i, i + len(utt)))
    negs: list[tuple[int, int]] = []
    for n in case.get("negatives") or []:
        utt = (n.get("utterance") or n.get("text") or "").strip()
        if utt:
            i = tr.find(utt)
            if i >= 0:
                negs.append((i, i + len(utt)))
    return acts, negs


def _line_index(tr: str) -> tuple[list[int], list[int]]:
    """(start, end) char offsets of every transcript line, excluding the newline separators."""
    starts: list[int] = []
    ends: list[int] = []
    i = 0
    for line in tr.split("\n"):
        starts.append(i)
        ends.append(i + len(line))
        i += len(line) + 1
    return starts, ends


def window_for(case: dict, budget_chars: int) -> dict | None:
    """The excerpt window (transcript offsets) for one case, or None if the gold actions cannot fit.

    Built on whole transcript lines, never mid-turn: start from the lines carrying the gold action
    utterances and grow one line at a time, always towards the side with the cheaper next line,
    until the budget is full. Growing (rather than shrinking a guess) means the loop always makes
    progress, and it spends the whole budget on neighbouring context - which is what keeps the
    distractor utterances (the false-action probe) inside the window.

    Returns the offsets plus coverage counts, so the manifest states honestly how much of the case
    survived the cut.
    """
    tr = render_transcript(case)
    head = prompt_head(case)
    room = budget_chars - len(head)
    if room <= 0:
        return None
    acts, negs = _spans(case)
    if not acts:
        return None
    starts, ends = _line_index(tr)
    n_lines = len(starts)

    def line_of(pos: int) -> int:
        import bisect
        return max(0, min(n_lines - 1, bisect.bisect_right(starts, pos) - 1))

    # Core span = the gold actions, plus the nearest distractor that can be reached at all. A
    # distractor inside the excerpt is what makes the false-action rate mean something; one left
    # outside the cut is simply not part of the task, so it is pulled in when it fits.
    core_lo, core_hi = min(a for a, _ in acts), max(b for _, b in acts)
    if negs:
        reachable = sorted(
            ((max(core_hi, n1) - min(core_lo, n0)), n0, n1) for n0, n1 in negs
            if max(core_hi, n1) - min(core_lo, n0) + len(head) <= room
        )
        if reachable:
            _, n0, n1 = reachable[0]
            core_lo, core_hi = min(core_lo, n0), max(core_hi, n1)

    a0 = line_of(core_lo)
    a1 = line_of(core_hi - 1)
    if ends[a1] - starts[a0] > room:
        return None                      # the gold actions alone do not fit; skip the case

    lo_i, hi_i = a0, a1
    while True:
        can_l, can_r = lo_i > 0, hi_i < n_lines - 1
        if not (can_l or can_r):
            break
        if can_l and can_r:
            grow_left = (starts[lo_i] - starts[lo_i - 1]) <= (ends[hi_i + 1] - ends[hi_i])
        else:
            grow_left = can_l
        if grow_left:
            if ends[hi_i] - starts[lo_i - 1] > room:
                break
            lo_i -= 1
        else:
            if ends[hi_i + 1] - starts[lo_i] > room:
                break
            hi_i += 1
    lo, hi = starts[lo_i], ends[hi_i]

    excerpt = tr[lo:hi]
    return {
        "window_start_char": lo,
        "window_end_char": hi,
        "window_lines": hi_i - lo_i + 1,
        "excerpt_chars": len(excerpt),
        # The sha of the windowed transcript substring itself. Distinct from prompt_sha256_16
        # (which covers the whole sent prompt, head included) and from full_prompt_sha256_16
        # (the uncut prompt): this is the one that says "the bytes at these offsets are still
        # these bytes", so a corpus rewrite is caught even if the offsets happen to survive.
        "excerpt_sha256_16": hashlib.sha256(excerpt.encode()).hexdigest()[:16],
        "excerpt_tokens_est": estimate_tokens(head + excerpt),
        "actions_total": len(acts),
        "actions_inside_excerpt": sum(1 for a, b in acts if lo <= a and b <= hi),
        "negatives_total": len(negs),
        "negatives_inside_excerpt": sum(1 for n, b in negs if lo <= n and b <= hi),
        "distractor_in_core": bool(negs and any(lo <= n and b <= hi for n, b in negs)),
        "request_char_pos_in_excerpt": [
            (a - lo if lo <= a and b <= hi else None) for a, b in acts
        ],
    }


def make_prompt(case: dict, win: dict | None) -> str:
    """The exact bytes Gallery is given: whole prompt when it fits, else the recorded window."""
    if win is None:
        return build_prompt(case)
    tr = render_transcript(case)
    return prompt_head(case) + tr[win["window_start_char"]: win["window_end_char"]]


def select_head_to_head(cases: list[dict], n: int) -> tuple[list[dict], dict[str, str]]:
    """Pick ``n`` cases whose *every* non-summarize action is one Gallery can express."""
    pool = [
        c
        for c in cases
        if c.get("modality") == "text"
        and non_summarize(c)
        and all(t in H2H_TYPES for t in non_summarize(c))
        and not check_ordering.check_case(c)["leak"]
    ]
    by_stratum: dict[str, list[dict]] = defaultdict(list)
    for c in pool:
        by_stratum[stratum(prompt_tokens(c))].append(c)
    for k in by_stratum:
        # Prefer cases whose distractor utterance can actually survive the cut: a negative that
        # falls outside the excerpt measures nothing, so `negatives_reachable` is the first key.
        by_stratum[k].sort(key=lambda c: (0 if negatives_reachable(c) else 1, c["id"]))

    picked: list[dict] = []
    reasons: dict[str, str] = {}

    def take(case: dict, reason: str) -> bool:
        if case["id"] in reasons or len(picked) >= n:
            return False
        picked.append(case)
        reasons[case["id"]] = reason
        return True

    order = ["short", "mid", "long"]
    while len(picked) < n:
        progressed = False
        for name in order:
            bucket = by_stratum.get(name, [])
            for atype in H2H_TYPES:
                if len(picked) >= n:
                    break
                cand = next(
                    (c for c in bucket if c["id"] not in reasons and atype in non_summarize(c)), None
                )
                if cand is not None:
                    progressed = take(cand, f"h2h:{atype} stratum:{name}")
        if not progressed:
            for name in order:
                for c in by_stratum.get(name, []):
                    if len(picked) >= n:
                        break
                    take(c, f"h2h:topup stratum:{name}")
            break
    return picked, reasons


def unsupported_sample(cases: list[dict], n: int, exclude: set[str]) -> list[dict]:
    """An equal-size sample of the types Gallery cannot express (reference number only)."""
    pool = [
        c
        for c in cases
        if c.get("modality") == "text"
        and c["id"] not in exclude
        and any(t not in H2H_TYPES and t != "summarize" for t in non_summarize(c))
    ]
    by_stratum: dict[str, list[dict]] = defaultdict(list)
    for c in pool:
        by_stratum[stratum(prompt_tokens(c))].append(c)
    for k in by_stratum:
        # Prefer cases whose distractor utterance can actually survive the cut: a negative that
        # falls outside the excerpt measures nothing, so `negatives_reachable` is the first key.
        by_stratum[k].sort(key=lambda c: (0 if negatives_reachable(c) else 1, c["id"]))
    out: list[dict] = []
    while len(out) < n:
        progressed = False
        for name in ("short", "mid", "long"):
            for c in by_stratum.get(name, []):
                if len(out) >= n:
                    break
                if c["id"] in {x["id"] for x in out}:
                    continue
                out.append(c)
                progressed = True
                break
        if not progressed:
            break
    return out


def main() -> int:
    global CHARS_PER_TOKEN

    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", type=Path, default=CASES)
    ap.add_argument("--out-dir", type=Path, default=HERE)
    ap.add_argument("--n", type=int, default=36, help="head-to-head case count")
    ap.add_argument("--input-budget-tokens", type=int, default=0,
                    help="use this as the prompt input budget directly, ignoring the "
                         "maxTokens-sys-reserve derivation. Set from MEASURED latency: on this "
                         "Note 10+ a 1727-token prompt answered in 13.5 s while a 2302-token one "
                         "had not answered after 80 s (prefill, not rejection - no engine error), "
                         "so the cap is a time budget for a 33-case run, not a token-limit bug.")
    ap.add_argument("--max-tokens", type=int, default=DEFAULT_MAX_TOKENS,
                    help="Gallery's effective maxTokens (total sequence budget). Measure it from "
                         "the on-device slider; the default is the shipped allowlist value.")
    ap.add_argument("--system-prompt-tokens", type=int, default=SYSTEM_PROMPT_TOKENS)
    ap.add_argument("--output-reserve", type=int, default=OUTPUT_RESERVE_TOKENS)
    ap.add_argument("--chars-per-token", type=float, default=CHARS_PER_TOKEN)
    ap.add_argument("--safety-margin", type=float, default=0.0,
                    help="fraction of the input budget to hold back (e.g. 0.05 for 5%%). The "
                         "budget is derived from a *measured* chars/token ratio, so the margin "
                         "covers the case where that ratio is optimistic for a particular "
                         "transcript shape; a prompt that lands over Gallery's real cap is "
                         "rejected outright, which costs the whole case.")
    ap.add_argument("--no-excerpt", action="store_true",
                    help="refuse to excerpt: drop over-budget cases instead (keeps prompts whole)")
    args = ap.parse_args()


    CHARS_PER_TOKEN = args.chars_per_token

    cases = [json.loads(l) for l in args.cases.read_text().splitlines() if l.strip()]
    corpus_sha = hashlib.sha256(args.cases.read_bytes()).hexdigest()[:16]
    if args.input_budget_tokens > 0:
        budget_tokens = args.input_budget_tokens
    else:
        budget_tokens = args.max_tokens - args.system_prompt_tokens - args.output_reserve
    budget_chars = int(budget_tokens * args.chars_per_token)
    if args.safety_margin > 0:
        budget_chars = int(budget_chars * (1.0 - args.safety_margin))
        budget_tokens = int(budget_chars / args.chars_per_token)
    args.out_dir.mkdir(parents=True, exist_ok=True)

    picked, reasons = select_head_to_head(cases, args.n)

    # Hard precondition: the ordering gate is not advisory. Every case the selection emits must
    # be clock-clean, and a corpus too leaky to fill the bar must fail loudly here rather than
    # silently shrink the run.
    leak_census = [c["id"] for c in cases if check_ordering.check_case(c)["leak"]]
    picked_leaks = [c["id"] for c in picked if check_ordering.check_case(c)["leak"]]
    if picked_leaks:
        print(f"REFUSING to freeze: {len(picked_leaks)} selected case(s) fail the ordering gate: "
              f"{picked_leaks}", file=sys.stderr)
        return 2
    if len(picked) < args.n:
        print(f"REFUSING to freeze: only {len(picked)}/{args.n} cases survive the ordering gate "
              f"({len(leak_census)} leaky in the corpus)", file=sys.stderr)
        return 2
    extra_rows = unsupported_sample(cases, len(picked), {c["id"] for c in picked})
    full = picked + extra_rows
    with (args.out_dir / "full_9type_cases.jsonl").open("w") as fh:
        for c in sorted(full, key=lambda c: c["id"]):
            fh.write(json.dumps(c) + "\n")

    manifest: list[dict] = []
    dropped: list[dict] = []
    prompts: list[dict] = []
    kept: list[dict] = []
    for c in picked:
        whole = build_prompt(c)
        win = None
        if len(whole) > budget_chars:
            if args.no_excerpt:
                dropped.append({"id": c["id"], "chars": len(whole), "why": "over budget"})
                continue
            win = window_for(c, budget_chars)
            if win is None or win["actions_inside_excerpt"] != win["actions_total"]:
                dropped.append({
                    "id": c["id"], "chars": len(whole),
                    "why": "gold actions do not fit the budget window",
                })
                continue
        prompt = make_prompt(c, win)
        if len(prompt) > budget_chars:
            dropped.append({"id": c["id"], "chars": len(prompt), "why": "excerpt still over budget"})
            continue
        kept.append(c)
        entry = {
            "id": c["id"],
            "source": c.get("source"),
            "reason": reasons[c["id"]],
            "stratum": stratum(prompt_tokens(c)),
            "types": non_summarize(c),
            "n_negatives": len(c.get("negatives") or []),
            "full_prompt_chars": len(whole),
            "full_prompt_tokens_est": estimate_tokens(whole),
            "full_prompt_sha256_16": hashlib.sha256(whole.encode()).hexdigest()[:16],
            "excerpted": win is not None,
            "prompt_chars": len(prompt),
            "prompt_tokens_est": estimate_tokens(prompt),
            "prompt_sha256_16": hashlib.sha256(prompt.encode()).hexdigest()[:16],
        }
        if win is not None:
            entry.update(win)
        manifest.append(entry)
        prompts.append({"id": c["id"], "prompt": prompt,
                        "sha256_16": entry["prompt_sha256_16"]})

    manifest.sort(key=lambda m: (m["stratum"], m["id"]))
    ids = [m["id"] for m in manifest]
    (args.out_dir / "selected_cases.txt").write_text("\n".join(ids) + "\n")
    wanted = set(ids)
    with (args.out_dir / "selected_cases.jsonl").open("w") as fh:
        for c in cases:
            if c["id"] in wanted:
                fh.write(json.dumps(c) + "\n")
    with (args.out_dir / "selected_prompts.jsonl").open("w") as fh:
        for row in prompts:
            fh.write(json.dumps(row) + "\n")

    type_cov: Counter = Counter()
    for m in manifest:
        for t in m["types"]:
            type_cov[t] += 1
    strata_cov = Counter(m["stratum"] for m in manifest)
    n_exc = sum(1 for m in manifest if m["excerpted"])
    (args.out_dir / "selection.json").write_text(json.dumps({
        "mode": "head-to-head",
        "cases_file": str(args.cases),
        "cases_sha256_16": corpus_sha,
        "n_cases": len(manifest),
        "max_tokens": args.max_tokens,
        "system_prompt_tokens": args.system_prompt_tokens,
        "output_reserve_tokens": args.output_reserve,
        "chars_per_token": args.chars_per_token,
        "chars_per_token_source": (
            "measured: 11932 prompt chars -> 4578 input tokens in Gallery's own "
            "'Input token ids are too long ... 4578 >= 4000' error"
        ),
        "safety_margin": args.safety_margin,
        "input_budget_tokens": budget_tokens,
        "input_budget_chars": budget_chars,
        "strata": dict(strata_cov),
        "types": dict(type_cov),
        "cases_with_negatives": sum(1 for m in manifest if m["n_negatives"]),
        "excerpted_cases": n_exc,
        "whole_prompt_cases": len(manifest) - n_exc,
        "negatives_inside_excerpts": sum(m.get("negatives_inside_excerpt", 0) for m in manifest),
        "negatives_total_in_selected": sum(m["n_negatives"] for m in manifest),
        "dropped": dropped,
        "ordering_gate": {
            "script": "check_ordering.py",
            "leaky_in_corpus": leak_census,
            "n_leaky": len(leak_census),
            "clean_selected": len(picked),
        },
        "not_head_to_head_sample": [c["id"] for c in extra_rows],
        "cases": manifest,
    }, indent=1) + "\n")

    print(f"maxTokens={args.max_tokens} sys={args.system_prompt_tokens} reserve={args.output_reserve}"
          f" -> input budget {budget_tokens} tok / {budget_chars} chars @ {args.chars_per_token}")
    print(f"{len(manifest)} cases -> selected_cases.txt / .jsonl / selected_prompts.jsonl")
    print(f"  strata        {dict(strata_cov)}")
    print(f"  types         {dict(type_cov)}")
    print(f"  excerpted     {n_exc}/{len(manifest)}  (whole-prompt {len(manifest) - n_exc})")
    print(f"  negatives     {sum(1 for m in manifest if m['n_negatives'])}/{len(manifest)} cases carry "
          f">=1 distractor ({sum(m['n_negatives'] for m in manifest)} utterances; "
          f"{sum(m.get('negatives_inside_excerpt', 0) for m in manifest)} inside the windows)")
    if dropped:
        print(f"  dropped       {[d['id'] for d in dropped]}")
    for m in manifest:
        print(f"  {m['id']:10s} {m['stratum']:5s} {m['prompt_tokens_est']:6d}tok "
              f"{'exc' if m['excerpted'] else 'all'} neg={m['n_negatives']} {','.join(m['types'])}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
