#!/usr/bin/env python3
"""Optional LLM rubric judge for the summary half of a prediction.

``score.py --judge`` imports this module and calls :func:`run` with the scored rows.
The judge is the same verifier route as ``verify.py`` (``aihubmix/mimo-v2.6-flash``,
fallbacks ``cc/claude-sonnet-5`` then ``cx/gpt-6-luna``) so the two independent
checks agree on what "correct" means.

Audio cases are skipped: their ``expected.summary_key_points`` is empty by design
(the graded part of an audio case is the spliced request, not the summary).
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import llm  # noqa: E402

JUDGE_SYSTEM = """You grade a meeting summary against a reference summary.

You get the reference key points and a candidate summary. Score the candidate on:
- coverage: fraction of reference key points that appear (paraphrase counts),
- faithfulness: 1.0 if nothing in the candidate contradicts the reference, else 0.0,
- concision: 1.0 if the candidate has no padding or repetition, else 0.0.

Reply with JSON only:
{"coverage": 0.0-1.0, "faithfulness": 0.0-1.0, "concision": 0.0-1.0, "notes": "one sentence"}"""


def _candidate_summary(predicted: list[dict]) -> str:
    """The summary the assistant would store: the ``summarize`` call's text, if any."""
    for pred in predicted:
        if pred.get("type") != "summarize":
            continue
        args = pred.get("arguments") or {}
        for key in ("summary", "text", "key_points"):
            value = args.get(key)
            if isinstance(value, str) and value.strip():
                return value.strip()
            if isinstance(value, list) and value:
                return "; ".join(str(v) for v in value)
    return ""


def run(rows: list[dict]) -> dict:
    """Judge every text case that both expects and predicts a summary."""
    graded: list[dict] = []
    scores: list[float] = []
    for row in rows:
        case = row["case"]
        if case["modality"] != "text":
            continue
        points = case["expected"].get("summary_key_points") or []
        if not points:
            continue
        candidate = _candidate_summary(row["predicted"])
        if not candidate:
            graded.append({"id": row["id"], "coverage": 0.0, "faithfulness": 0.0, "concision": 0.0, "notes": "no summary predicted"})
            scores.append(0.0)
            continue
        prompt = (
            f"Reference key points:\n"
            + "\n".join(f"- {p}" for p in points)
            + f"\n\nCandidate summary:\n{candidate}\n"
        )
        try:
            verdict, _response = llm.complete_json(
                "verifier",
                [
                    {"role": "system", "content": JUDGE_SYSTEM},
                    {"role": "user", "content": prompt},
                ],
                cache_tag=f"judge:{row['id']}",
            )
        except llm.RouteError as exc:
            return {"error": str(exc), "graded": len(graded)}
        coverage = float(verdict.get("coverage") or 0.0)
        faithfulness = float(verdict.get("faithfulness") or 0.0)
        concision = float(verdict.get("concision") or 0.0)
        composite = round(0.6 * coverage + 0.3 * faithfulness + 0.1 * concision, 4)
        scores.append(composite)
        graded.append(
            {
                "id": row["id"],
                "coverage": coverage,
                "faithfulness": faithfulness,
                "concision": concision,
                "composite": composite,
                "notes": str(verdict.get("notes") or "")[:200],
            }
        )

    return {
        "graded_cases": len(graded),
        "mean_composite": round(sum(scores) / len(scores), 4) if scores else None,
        "mean_coverage": round(
            sum(g["coverage"] for g in graded) / len(graded), 4
        )
        if graded
        else None,
        "per_case": graded,
    }


if __name__ == "__main__":
    payload = json.loads(sys.stdin.read() or "[]")
    print(json.dumps(run(payload), indent=2))
