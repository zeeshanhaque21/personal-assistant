#!/usr/bin/env python3
"""Independently re-derive the expected answers, then flag every disagreement.

The verifier model (``aihubmix/mimo-v2.6-flash``, fallbacks ``cc/claude-sonnet-5``
then ``cx/gpt-6-luna``) sees only what a deployed assistant would see: the
``recording_datetime`` and the transcript. It does **not** see the generator's
ground truth, the injected-utterance markers, or the SLURP labels. It computes its
own absolute ISO datetimes from the anchor.

Comparison uses the same matcher as ``score.py``, so "agreement" here means
exactly what the score report means. Disagreements go to ``flagged.jsonl``; a
prioritised sample of 15 goes to ``SPOT_CHECK.md`` for the user.

    uv run --with jsonschema bench/actions/verify.py
    uv run --with jsonschema bench/actions/verify.py --limit 20
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import actions_spec as spec  # noqa: E402
import llm  # noqa: E402
import score  # noqa: E402

CASES = HERE / "cases.jsonl"
FLAGGED = HERE / "flagged.jsonl"
SPOT_CHECK = HERE / "SPOT_CHECK.md"
RESULTS = HERE / "verify_results.json"

VERIFIER_SYSTEM = """You are auditing a meeting-assistant evaluation set.

You get a meeting transcript and the local time the recording started. Work out, from the
transcript alone, (a) the key points a correct summary must contain and (b) every action a
user actually asked for.

RULES
1. Only report an action if a speaker in the transcript asks for it. Questions, hypotheticals,
   talk about what someone else already did, and idle chatter are NOT requests.
2. Compute every datetime yourself from the recording start. Return absolute ISO-8601 local
   naive timestamps (YYYY-MM-DDTHH:MM:SS). Do not echo relative phrases.
3. Only use these action types and argument names:
{contracts}
4. Report the transcript turn index you took the request from in "after_turn".
5. Output JSON only."""

VERIFIER_USER = """RECORDING START (local time): {anchor}

TRANSCRIPT ({n_turns} turns, {minutes:.0f} minutes):
{transcript}

Return JSON:
{{"summary_key_points": ["..."],
  "actions": [
    {{"type": "calendar_event", "after_turn": 12,
      "arguments": {{"title": "...", "begin_time": "YYYY-MM-DDTHH:MM:SS", "end_time": "YYYY-MM-DDTHH:MM:SS"}}}}
  ]}}"""


def _transcript_text(case: dict) -> tuple[str, int]:
    lines: list[str] = []
    for i, turn in enumerate(case["transcript"]):
        speaker = turn.get("speaker") or "Speaker"
        lines.append(f"[{i}] {speaker}: {turn['text']}")
    return "\n".join(lines), len(case["transcript"])


def _contracts() -> str:
    lines = []
    for atype in spec.ACTION_SPEC:
        if atype == "summarize":
            continue
        entry = spec.ACTION_SPEC[atype]
        required = ", ".join(sorted(entry["required"]))
        optional = ", ".join(sorted(entry["optional"])) or "-"
        lines.append(f"{atype}: required [{required}]; optional [{optional}] (datetimes ISO-8601)")
    return "\n".join(lines)


def ask_verifier(case: dict) -> tuple[dict | None, str]:
    transcript, n_turns = _transcript_text(case)
    messages = [
        {"role": "system", "content": VERIFIER_SYSTEM.format(contracts=_contracts())},
        {
            "role": "user",
            "content": VERIFIER_USER.format(
                anchor=case["recording_datetime"],
                transcript=transcript[: score.spec.MAX_TRANSCRIPT_CHARS if hasattr(score.spec, "MAX_TRANSCRIPT_CHARS") else 200_000],
                n_turns=n_turns,
                minutes=case["duration_s"] / 60,
            ),
        },
    ]
    try:
        payload, response = llm.complete_json(
            "verifier", messages, temperature=0.2, max_tokens=3072,
            cache_tag=f"verify:{case['id']}",
        )
    except Exception as exc:  # noqa: BLE001
        return None, f"verifier failed: {type(exc).__name__}: {exc}"
    if not isinstance(payload, dict):
        return None, "verifier returned non-object"
    payload["_route"] = response.get("route")
    payload["_request_id"] = response.get("id")
    return payload, "ok"


def compare(case: dict, verifier: dict) -> tuple[bool, list[str]]:
    """Return (agreed, human-readable disagreement list)."""
    reasons: list[str] = []
    # ``summarize`` is not a tool call in this eval: the transcript always yields a
    # summary, and the rubric for it lives in ``summary_key_points`` (judged by
    # score.py). Restricting both sides to the tool-shaped actions keeps the
    # "missed"/"invented" counts meaningful.
    expected = [a for a in case["expected"]["actions"] if a["type"] != "summarize"]
    got: list[dict] = []
    for raw in verifier.get("actions") or []:
        if not isinstance(raw, dict):
            continue
        atype = raw.get("type")
        if atype == "summarize":
            continue
        if atype not in spec.ACTION_SPEC:
            reasons.append(f"verifier emitted unusable action type {atype!r}")
            continue
        got.append({"type": atype, "arguments": raw.get("arguments") or {}})

    problems = [p for a in got for p in spec.validate_action(a)]
    if problems:
        reasons.append("verifier produced malformed calls: " + "; ".join(problems[:3]))

    # match_case indexes into case["expected"]["actions"], so hand it the same
    # filtered list to keep the missed/invented indices aligned.
    scoped = {**case, "expected": {**case["expected"], "actions": expected}}
    match = score.match_case(scoped, got)
    for ei in sorted(set(range(len(expected))) - match["matched_expected"]):
        reasons.append(f"verifier missed {expected[ei]['type']} (ground truth: {json.dumps(expected[ei]['arguments'], sort_keys=True)})")
    for pi in sorted(set(range(len(got))) - match["matched_predicted"]):
        reasons.append(f"verifier invented {got[pi]['type']} ({json.dumps(got[pi]['arguments'], sort_keys=True)})")
    for pi, ei, ok, detail in match["pairs"]:
        if not ok:
            reasons.append(
                f"{expected[ei]['type']} argument disagreement: "
                + "; ".join(f"{k}: {v}" for k, v in detail.items())
            )

    expected_points = [p for p in case["expected"].get("summary_key_points") or []]
    verifier_points = [str(p).strip() for p in verifier.get("summary_key_points") or [] if str(p).strip()]
    if expected_points and not verifier_points:
        reasons.append("verifier returned no summary key points")
    return (not reasons), reasons


_HARD_MARKERS = (
    "missed",
    "invented",
    "malformed",
    "unusable",
    "missing-datetime",
    "off-by-",
    "want ",
    "no summary key points",
    "failed",
)


def split_reasons(reasons: list[str]) -> tuple[list[str], list[str]]:
    """Separate structural disagreements from free-text paraphrase differences.

    A missed/invented action, a malformed call, or a wrong datetime/integer is a
    real defect in the case or in the verifier. A "text mismatch" on a title or an
    SMS body is just two models wording the same request differently, so it is
    reported but must not be read as a broken case.
    """
    hard: list[str] = []
    soft: list[str] = []
    for reason in reasons:
        if any(marker in reason for marker in _HARD_MARKERS):
            hard.append(reason)
        else:
            soft.append(reason)
    return hard, soft


def _severity(reasons: list[str]) -> int:
    """Higher is worse. Date/argument disagreements are the most useful to eyeball."""
    score_value = 0
    for reason in reasons:
        if "invented" in reason or "missed" in reason:
            score_value += 3
        elif "argument disagreement" in reason:
            score_value += 2
        else:
            score_value += 1
    return score_value


def _window(case: dict, start_s: float | None, before: int = 6, after: int = 6) -> str:
    """Transcript lines around the evidence, so the spot-check reads in context."""
    turns = case["transcript"]
    idx = 0
    if start_s is not None:
        for i, turn in enumerate(turns):
            if turn.get("start_s") is not None and turn["start_s"] >= start_s:
                idx = i
                break
    else:
        for i, turn in enumerate(turns):
            if turn.get("injected"):
                idx = i
                break
    lo, hi = max(0, idx - before), min(len(turns), idx + after + 1)
    out = []
    for i in range(lo, hi):
        turn = turns[i]
        stamp = ""
        if turn.get("start_s") is not None:
            mm, ss = divmod(int(turn["start_s"]), 60)
            stamp = f" ({mm:02d}:{ss:02d})"
        out.append(f"[{i}] {turn.get('speaker') or 'Speaker'}{stamp}: {turn['text']}")
    return "\n".join(out)


def write_spot_check(flagged: list[dict], count: int = 15) -> list[dict]:
    """Pick ``count`` flagged cases, prioritising distinct action types and sources."""
    # Hard disagreements (missed/invented/malformed/date) come first: a wording
    # difference on a title is not what the user needs to adjudicate.
    ordered = sorted(flagged, key=lambda f: (-len(f.get("hard") or []), -f["severity"], f["id"]))
    picked: list[dict] = []
    seen_types: Counter = Counter()
    seen_sources: Counter = Counter()
    for row in ordered:
        types = tuple(sorted({a["type"] for a in row["expected"]}))
        if seen_types[types] >= 2:
            continue
        if seen_sources[row["source"]] >= 4:
            continue
        picked.append(row)
        seen_types[types] += 1
        seen_sources[row["source"]] += 1
        if len(picked) == count:
            break
    for row in ordered:
        if len(picked) == count:
            break
        if row not in picked:
            picked.append(row)

    lines = [
        f"# bench/actions spot-check ({len(picked)} flagged cases)",
        "",
        f"Generated from {len(flagged)} verifier disagreements by `bench/actions/verify.py`.",
        f"Requested {count}; fewer are shown when fewer cases were flagged.",
        "The verifier saw only the recording start and the transcript; it never saw the",
        "generator's ground truth. **You are the tie-breaker** - tick a box per case.",
        "",
        "For each case check:",
        "",
        "1. Is the expected action something the transcript really asks for?",
        "2. Is the resolved datetime right for the stated recording start?",
        "3. Is the listed distractor correctly *not* an action?",
        "",
        "| # | case | source | minutes | severity | verdict |",
        "|---|------|--------|---------|----------|---------|",
    ]
    for i, row in enumerate(picked, 1):
        lines.append(
            f"| {i} | `{row['id']}` | {row['source']} | {row['duration_s'] / 60:.0f} | {row['severity']} | [ ] ok / [ ] wrong |"
        )
    lines.append("")

    for i, row in enumerate(picked, 1):
        case = row["case"]
        lines += [
            f"## {i}. `{row['id']}` - {row['source']}, {case['duration_s'] / 60:.0f} min",
            "",
            f"- **recording start:** `{case['recording_datetime']}` ({case.get('recording_datetime_source')})",
            f"- **duration source:** {case['duration_source']}",
            f"- **verifier model:** `{row['verifier_model']}`",
            f"- **structural disagreements (need your ruling):** {'; '.join(row.get('hard') or []) or 'none - wording only'}",
            f"- **wording differences (not case bugs):** {'; '.join(row.get('soft') or []) or 'none'}",
        ]
        if case.get("notes"):
            lines.append(f"- **case note:** {case['notes']}")
        lines += ["", "**Transcript around the request**", "", "```"]
        lines.append(_window(case, row["evidence_start_s"]))
        lines += ["```", "", "**Ground truth (generator)**", "", "```json"]
        lines.append(json.dumps(case["expected"]["actions"], indent=2))
        lines += ["```", "", "**Verifier said**", "", "```json"]
        lines.append(json.dumps(row["verifier_actions"], indent=2))
        if case.get("negatives"):
            lines += ["", "**Distractors that must NOT become actions**", ""]
            for neg in case["negatives"]:
                lines.append(f"- ({neg.get('kind')}) {neg['utterance']}")
        lines += [
            "",
            "- [ ] expected action is genuinely requested in the transcript",
            "- [ ] resolved datetime matches the stated recording start",
            "- [ ] distractors are correctly non-actions",
            "- [ ] verifier disagreement is a verifier error (not a case bug)",
            "",
            "Notes: ",
            "",
            "---",
            "",
        ]
    SPOT_CHECK.write_text("\n".join(lines) + "\n")
    return picked


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", type=Path, default=CASES)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--spot-check", type=int, default=15)
    args = ap.parse_args()

    cases = score.load_cases(args.cases)
    if args.limit:
        cases = cases[: args.limit]
    text_cases = [c for c in cases if c["modality"] == "text"]
    audio_cases = [c for c in cases if c["modality"] == "audio"]
    print(f"{len(text_cases)} text + {len(audio_cases)} audio cases", flush=True)

    def run(case: dict) -> tuple[dict, dict | None, str]:
        payload, status = ask_verifier(case)
        return case, payload, status

    results = llm.map_concurrent(run, text_cases, workers=args.workers, label="verify")

    flagged: list[dict] = []
    agreed = 0
    errors = 0
    hard_flagged = 0
    for case, verifier, status in results:
        if verifier is None:
            errors += 1
            hard_flagged += 1
            flagged.append(
                {
                    "id": case["id"],
                    "modality": case["modality"],
                    "source": case["source"],
                    "severity": 1,
                    "reasons": [status],
                    "hard": [status],
                    "soft": [],
                    "expected": case["expected"]["actions"],
                    "verifier_actions": [],
                    "verifier_model": None,
                    "evidence_start_s": None,
                    "case": case,
                }
            )
            continue
        ok, reasons = compare(case, verifier)
        hard, soft = split_reasons(reasons)
        if hard:
            hard_flagged += 1
        case["provenance"]["verifier"] = {
            "model": verifier.get("_route"),
            "request_id": verifier.get("_request_id"),
            "agreement": "agree" if ok else "disagree",
            "hard_disagreements": hard or None,
            "soft_disagreements": soft or None,
        }
        if ok:
            agreed += 1
            continue
        evidence_start = next(
            (a.get("evidence", {}).get("start_s") for a in case["expected"]["actions"] if a.get("evidence", {}).get("start_s") is not None),
            None,
        )
        flagged.append(
            {
                "id": case["id"],
                "modality": case["modality"],
                "source": case["source"],
                "duration_s": case["duration_s"],
                "severity": _severity(reasons),
                "reasons": reasons,
                "hard": hard,
                "soft": soft,
                "expected": case["expected"]["actions"],
                "verifier_actions": [
                    {"type": a.get("type"), "arguments": a.get("arguments")} for a in (verifier.get("actions") or [])
                ],
                "verifier_key_points": verifier.get("summary_key_points") or [],
                "verifier_model": verifier.get("_route"),
                "evidence_start_s": evidence_start,
                "case": case,
            }
        )

    FLAGGED.write_text("".join(json.dumps(f) + "\n" for f in flagged))
    RESULTS.write_text(
        json.dumps(
            {
                "cases": len(cases),
                "text_verified": len(text_cases),
                "audio_unverified": len(audio_cases),
                "agreed": agreed,
                "flagged": len(flagged),
                "flagged_hard": hard_flagged,
                "flagged_soft_only": len(flagged) - hard_flagged,
                "verifier_errors": errors,
                "agreement_rate": round(agreed / len(text_cases), 4) if text_cases else 0.0,
                "hard_agreement_rate": round((len(text_cases) - hard_flagged) / len(text_cases), 4) if text_cases else 0.0,
                "hard_flag_reasons": Counter(r.split(":")[0] for f in flagged for r in f["hard"]).most_common(),
                "soft_flag_reasons": Counter(r.split(":")[0] for f in flagged for r in f["soft"]).most_common(),
            },
            indent=2,
        )
        + "\n"
    )
    # Audio cases keep their SLURP-derived ground truth: the verifier cannot hear them,
    # and the labels are human annotations, so they are listed for listening instead.
    picked = write_spot_check(flagged, args.spot_check) if flagged else []
    print(
        f"verified {len(text_cases)} text cases: {agreed} agree, {len(flagged)} flagged "
        f"({hard_flagged} hard, {len(flagged) - hard_flagged} wording-only), {errors} verifier errors",
        flush=True,
    )
    print(f"{len(picked)} spot-check cases -> SPOT_CHECK.md; all flags -> flagged.jsonl", flush=True)
    print(f"{len(audio_cases)} audio cases are not verifier-checked (ground truth = SLURP human labels)", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
