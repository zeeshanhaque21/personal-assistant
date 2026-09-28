#!/usr/bin/env python3
"""Aggregates the desktop LiteRT-LM runs into the RESULTS.md table.

Reads `out/<model>-<set>-<form>.{json,jsonl}`, shells out to the two existing scorers
(`bench/llm/score.py` for the snippets set, `bench/actions/score.py` for the frozen Gallery
selection), and prints one markdown row per (model, set, system-form) with the four accuracy
metrics plus Mac decode tok/s.

Usage: /usr/bin/python3 bench/llm/desktop/aggregate.py
"""
from __future__ import annotations

import json
import statistics
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent.parent
OUT = HERE / "out"
TMP = Path("/tmp/desktop-eval")
PY = "/usr/bin/python3"

MODELS = ["minicpm", "minicpm8", "gemma", "gemma4b"]
FORMS = ["text"]
SETS = ["snippets", "gallery"]


def decode_tok_s(path: Path, form: str) -> tuple[float | None, int, int, list[str], float | None]:
    """Median decode tok/s, cases scored, cases errored, distinct error strings, median wall s/case."""
    rates, errs, n = [], 0, 0
    walls: list[float] = []
    errors: list[str] = []
    if path.suffix == ".jsonl":
        rows = [json.loads(l) for l in path.read_text().splitlines() if l.strip()]
    else:
        rows = json.loads(path.read_text()).get("snippets", [])
    for r in rows:
        n += 1
        if r.get("error"):
            errs += 1
            if r["error"] not in errors:
                errors.append(r["error"])
        v = r.get("decodeTokPerSec")
        if isinstance(v, (int, float)):
            rates.append(float(v))
        w = r.get("wallMs")
        if isinstance(w, (int, float)):
            walls.append(float(w) / 1000.0)
    return (
        statistics.median(rates) if rates else None,
        n,
        errs,
        errors,
        statistics.median(walls) if walls else None,
    )


def score_snippets(path: Path) -> dict:
    TMP.mkdir(parents=True, exist_ok=True)
    js = TMP / (path.stem + ".scored.json")
    p = subprocess.run([PY, str(REPO / "bench/llm/score.py"), str(path), "--json-out", str(js)],
                       capture_output=True, text=True)
    if not js.exists():
        return {"error": p.stdout[-400:] + p.stderr[-400:]}
    rep = json.loads(js.read_text())[0]
    return rep["summary"]


def gallery_json_validity(path: Path) -> tuple[str, int, int]:
    """`(rate, valid, n_with_calls)` where valid = the case emitted only `run_intent` calls whose
    `parameters` argument is a JSON object (the snippets-set `json` definition, applied per case).
    Cases that emit no call at all are excluded: abstention is scored as abstention, not as
    malformed JSON."""
    rows = [json.loads(l) for l in path.read_text().splitlines() if l.strip()]
    ok = with_calls = 0
    for r in rows:
        calls = r.get("toolCalls") or []
        if not calls:
            continue
        with_calls += 1
        good = True
        for c in calls:
            args = c.get("arguments")
            if not isinstance(args, dict):
                good = False
                break
            params = args.get("parameters")
            if isinstance(params, str):
                try:
                    params = json.loads(params)
                except json.JSONDecodeError:
                    good = False
                    break
            if not isinstance(params, dict):
                good = False
                break
        ok += 1 if good else 0
    return f"{ok}/{with_calls}", ok, with_calls


def score_gallery(path: Path, ids: list[str] | None = None, label: str = "",
                  exclude: str | None = "summarize") -> dict:
    TMP.mkdir(parents=True, exist_ok=True)
    cases = REPO / "bench/gallery/selected_cases.jsonl"
    preds = path
    if ids:
        keep = set(ids)
        cases = TMP / "cases21.jsonl"
        cases.write_text("".join(
            l for l in (REPO / "bench/gallery/selected_cases.jsonl").read_text().splitlines(True)
            if l.strip() and json.loads(l)["id"] in keep))
        preds = TMP / f"preds21-{path.stem}{label}.jsonl"
        preds.write_text("".join(
            l for l in path.read_text().splitlines(True) if l.strip() and json.loads(l)["id"] in keep))
    js = TMP / (path.stem + label + ".gallery.json")
    cmd = [PY, str(REPO / "bench/actions/score.py"),
           "--cases", str(cases), "--predictions", str(preds), "--report", str(js)]
    if exclude:
        cmd += ["--exclude-type", exclude]
    p = subprocess.run(cmd, capture_output=True, text=True)
    if not js.exists():
        return {"error": p.stdout[-400:] + p.stderr[-400:]}
    return json.loads(js.read_text())["summary"]


BASELINE21 = ['ami-002', 'ami-003', 'ami-004', 'ami-007', 'ami-008', 'ami-011', 'ami-013',
              'ami-037', 'ami-038', 'ami-039', 'ami-041', 'ami-043', 'ami-044', 'ami-071',
              'ami-073', 'ami-074', 'mb-016', 'mb-017', 'mb-018', 'mb-021', 'mb-024']


def baseline_row() -> dict:
    """The frozen Gallery baseline (`bench/gallery/runs/v6/predictions.jsonl`, Gemma-4-E4B-it) scored
    through this same pipeline, so the model rows and the published bar are produced by one scorer.
    `predictions.jsonl` is the scored artifact (`raw.jsonl` + the re-captured `ami-038`/`ami-039`
    rows and the `ami-003` maps panel fix)."""
    preds = REPO / "bench/gallery" / "runs" / "v6" / "predictions.jsonl"
    out: dict = {"model": "baseline-v6", "form": "n/a", "set": "gallery", "path": preds.name}
    for label, ids, excl in (("", None, None), ("_excl", None, "summarize"),
                             ("_n21", BASELINE21, "summarize")):
        sm = score_gallery(preds, ids, label, exclude=excl)
        if "error" in sm:
            out |= {"status": "score-failed", "detail": sm["error"]}
            return out
        key = {"": "all", "_excl": "excl", "_n21": "n21"}[label]
        out[key] = {"f1": round(sm["type_f1"], 3), "arg": round(sm["arg_accuracy"], 3),
                    "date": round(sm["date_accuracy"], 3), "date_pairs": sm["date_pairs"],
                    "pred": sm["predicted_calls"], "exp": sm["expected_calls"],
                    "false_action": round(sm["false_action_rate"], 3),
                    "missed": sm["missed_calls"]}
    out["status"] = "ok"
    return out


def main() -> int:
    rows = [baseline_row()]
    for model in MODELS:
        for form in FORMS:
            for s in SETS:
                path = OUT / f"{model}-{s}-{form}.{'jsonl' if s == 'gallery' else 'json'}"
                row = {"model": model, "form": form, "set": s, "path": path.name}
                if not path.exists():
                    row["status"] = "missing"
                    rows.append(row)
                    continue
                rate, n, errs, errors, wall = decode_tok_s(path, form)
                row |= {"tok_s": rate, "n": n, "errors": errs, "error_samples": errors,
                        "wall_s": wall}
                if s == "snippets":
                    sm = score_snippets(path)
                    if "error" in sm:
                        row |= {"status": "score-failed", "detail": sm["error"]}
                    else:
                        row |= {"status": "ok", "json": f"{sm['json_valid']}/{sm['n_action']}",
                                "intent": f"{sm['intent_correct']}/{sm['n_action']}",
                                "date": f"{sm['time_correct']}/{sm['n_time']}",
                                "arg": f"{sm['keys_exact']}/{sm['n_keys']}",
                                "body": f"{sm['body_ok']}/{sm['n_body']}",
                                "title": f"{sm['title_ok']}/{sm['n_title']}",
                                "grounded": f"{sm['grounded']}/{sm['n_action']}",
                                "tok_s_all": round(rate, 1) if rate else None,
                                "wall_s_all": round(wall, 1) if wall else None}
                else:
                    sm = score_gallery(path)
                    sm21 = score_gallery(path, BASELINE21, "-n21")
                    # The published headline (0.218 / 0.182 / 0.000) is the *no-exclusion* variant over
                    # all 32 cases, so the model rows need that same variant to be comparable.
                    small = score_gallery(path, None, "-all", exclude=None)
                    jv, jok, jn = gallery_json_validity(path)
                    if "error" in sm:
                        row |= {"status": "score-failed", "detail": sm["error"]}
                    else:
                        row |= {"status": "ok",
                                "json": jv,
                                "intent_all": f"F1 {small['type_f1']:.3f}",
                                "arg_all": f"{small['arg_accuracy']:.3f}",
                                "date_all": f"{small['date_accuracy']:.3f} ({small['date_pairs']})",
                                "exp_all": small["expected_calls"],
                                "intent": f"F1 {sm['type_f1']:.3f}",
                                "date": f"{sm['date_accuracy']:.3f}",
                                "arg": f"{sm['arg_accuracy']:.3f}",
                                "f1_21": f"{sm21['type_f1']:.3f}",
                                "arg_21": f"{sm21['arg_accuracy']:.3f}",
                                "date_21": f"{sm21['date_accuracy']:.3f} ({sm21['date_pairs']})",
                                "pred_calls": sm["predicted_calls"],
                                "false_action": f"{sm['false_action_rate']:.3f}",
                                "missed": sm["missed_calls"]}
                rows.append(row)
    print(json.dumps(rows, indent=2))
    TMP.mkdir(parents=True, exist_ok=True)
    (TMP / "table.json").write_text(json.dumps(rows, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
