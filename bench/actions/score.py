#!/usr/bin/env python3
"""Score predictions against ``bench/actions/cases.jsonl``.

Usage
-----
    uv run --with jsonschema bench/actions/score.py --predictions preds.jsonl
    uv run --with jsonschema bench/actions/score.py --empty      # baseline
    uv run --with jsonschema bench/actions/score.py --predictions preds.jsonl --judge
    uv run --with jsonschema bench/actions/score.py --predictions preds.jsonl \
        --anchor-date 2026-09-27 --report bench/actions/score_report.json
    uv run --with jsonschema --with numpy --with scipy bench/actions/score.py --self-test

Prediction format (one JSON object per line)::

    {"id": "text-001", "actions": [{"type": "calendar_event", "arguments": {...}}]}

An optional per-row ``"anchor_date": "YYYY-MM-DD"`` declares the clock that row's
relative dates were resolved against; it takes precedence over ``--anchor-date``.

``--empty`` scores the trivial "predicted nothing" baseline: every case counts as
a miss, which is what makes the report's denominators auditable.

``--anchor-date`` re-resolves the ground truth's relative dates against that day
before scoring. The on-device model reads the phone clock, which a benchmark run
cannot set, so a baseline that resolves "tomorrow" against the day it ran must be
scored against that day rather than the case's recorded date. Absolute dates
("March 12th", explicit ISO) stay put. The per-case detail goes to a temp file
unless ``--report`` is given, so a bare run never overwrites checked-in results.

Metrics
-------
* ``validity``      - fraction of predicted calls that satisfy ``actions_spec.ACTION_SPEC``
                      (unknown type, missing/extra/mistyped argument, non-ISO datetime).
* ``type_p/r/f1``   - micro precision/recall over the action *type* multiset, matched
                      one-to-one per case (a case that expects one calendar_event and
                      gets two counts one hit and one false action). Within one action
                      type the pairing is chosen by Hungarian assignment on argument
                      agreement, so reversing a prediction's order cannot change a score.
* ``arg_accuracy``  - of the matched pairs, the fraction whose non-datetime arguments
                      agree. Strings compare case-insensitively after punctuation
                      folding; the fields a model writes itself (email body/subject,
                      SMS body, reminder/notification message, share text) count as
                      correct at token-F1 >= 0.5, as do summary key points (token-F1
                      over the concatenated points); phone numbers compare on digits;
                      integer alarm fields must match. Datetimes are excluded here and
                      scored by ``date_accuracy`` instead, so a wrong date costs one
                      metric, not two.
* ``date_accuracy`` - of the matched pairs that carry a datetime argument, the fraction
                      with an exact instant. Reported separately because dates are the
                      hardest part of the task and the plan calls them out.
* ``optional_args`` - an expected action may list argument names the recording never
                      spoke (``"optional_args": ["location"]``). Those are not scored
                      for argument or date accuracy, and predicting them anyway is not
                      penalised: the ground truth cannot demand a value it never said.
* ``false_action_rate`` - predicted calls that match no expected call (of all predictions).
* ``distractor_hits``   - unmatched predicted calls (false actions) on cases whose
                      ``negatives`` list a distractor utterance - a model that fires
                      where the recording frames an utterance as not-an-action. It is
                      the false-action subset a case was built to catch; negatives
                      carry no action type, so the count is of calls, not types.
* ``summary``       - optional LLM judge (same verifier route) on text cases; skipped
                      when the case has no ``summary_key_points`` (all audio cases).

Per-case results go to ``--report``, or to a temporary file when it is omitted, so a
bare run cannot overwrite the checked-in ``bench/actions/score_report.json``.
"""
from __future__ import annotations

import argparse
import copy
import itertools
import json
import os
import re
import subprocess
import sys
import tempfile
from collections import Counter, defaultdict
from datetime import datetime, timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import actions_spec as spec  # noqa: E402

CASES = HERE / "cases.jsonl"

PUNCT = re.compile(r"[^a-z0-9@.+ ]+")
SPACE = re.compile(r"\s+")

#: Arguments the model writes itself (email body/subject, SMS body, reminder or
#: notification message, share text). A paraphrase is a correct answer, so these
#: score on token-F1; every other string argument needs an exact match.
#: Titles, labels and locations are short names any model paraphrases ('Start supper' vs 'Supper',
#: 'meeting room' vs 'the meeting room'), so they are scored like free text, not exact match.
FREE_TEXT_FIELDS = frozenset({"extra_text", "extra_subject", "sms_body", "message", "text",
                              "title", "label", "location", "subject", "query"})

#: Token-F1 at or above this counts as correct for the fields above.
FREE_TEXT_F1_MIN = 0.5

#: Arguments that hold a telephone number; compared on digits only so that
#: "07700 900123", "07700-900123" and "07700900123" are the same number.
PHONE_FIELDS = frozenset({"phone_number"})


def norm_text(value: str) -> str:
    """Case/punctuation-insensitive comparison for free-text arguments."""
    text = PUNCT.sub(" ", str(value).lower())
    return SPACE.sub(" ", text).strip()


def norm_phone(value) -> str:
    """Keep digits only, so a number's punctuation and spacing do not matter."""
    return re.sub(r"\D+", "", str(value if value is not None else ""))


def token_f1(want: str, have: str) -> float:
    """Token multiset F1 between two free-text values (0.0 when either is empty)."""
    a = norm_text(want).split()
    b = norm_text(have).split()
    if not a or not b:
        return 0.0
    common = Counter(a) & Counter(b)
    overlap = sum(common.values())
    if not overlap:
        return 0.0
    precision = overlap / len(b)
    recall = overlap / len(a)
    return 2 * precision * recall / (precision + recall)


def free_text_of(field: str, value) -> str:
    """Flatten a value to the text that token-F1 compares.

    ``key_points`` is a list of sentences and is scored as one bag of tokens, so a
    model that splits or merges points is not punished for the packaging.
    """
    if isinstance(value, list):
        return " ".join(str(x) for x in value)
    return str(value if value is not None else "")


def parse_iso_loose(value) -> datetime | None:
    return spec.parse_iso(value) if isinstance(value, str) else None


def _shift_iso(value: str, delta_days: int) -> str:
    """Move an ISO instant by whole days, keeping the time of day."""
    moment = spec.parse_iso(value)
    if moment is None:
        return value
    return (moment + timedelta(days=delta_days)).strftime(spec.ISO_FMT)


def reanchor_case(case: dict, anchor_date: str) -> dict:
    """Re-resolve a case's relative temporal references against ``anchor_date``.

    The Gallery baseline reads the phone clock, which cannot be set, so it resolves
    "tomorrow"/"next Tuesday" against the day the baseline ran rather than the day
    the case was recorded. Re-scoring that run against its own clock means shifting
    every *relative* ground-truth instant by the same number of days.

    The shift is derived from the stored evidence phrase through the same
    ``actions_spec.resolve_datetime`` used at generation time, never by adding a
    delta to the recorded instant: a phrase such as "end of month" resolves to a
    different *distance* from two different anchors, so a naive shift would score
    the baseline against the wrong day. Explicit dates (ISO, "March 12th") are
    absolute and stay put.
    """
    new_anchor = spec.parse_iso(f"{anchor_date}T00:00:00")
    if new_anchor is None:
        raise ValueError(f"bad --anchor-date {anchor_date!r}; expected YYYY-MM-DD")
    out = copy.deepcopy(case)
    old_anchor = spec.parse_iso(case.get("recording_datetime") or "")
    if old_anchor is None:
        return out
    # Keep the recorded time of day: "at 8am" said at 15:00 rolls to tomorrow, and
    # that decision depends on the anchor's clock, not just its calendar date.
    new_anchor = datetime.combine(new_anchor.date(), old_anchor.time())
    rolled = (new_anchor.date() - old_anchor.date()).days

    for action in out["expected"]["actions"]:
        atype = action.get("type")
        args = action.get("arguments") or {}
        evidence = action.get("evidence") or {}
        dt_fields = spec.ACTION_SPEC.get(atype, {}).get("datetime") or []
        original = {f: spec.parse_iso(args[f]) for f in dt_fields if f in args}
        span = None
        if original.get("begin_time") and original.get("end_time"):
            span = original["end_time"] - original["begin_time"]
        for field in dt_fields:
            if field not in args:
                continue
            prefix = "end_" if field in ("end_time", "end_datetime") else ""
            phrase = evidence.get(f"{prefix}date_phrase")
            if phrase and spec.is_absolute_date_source(evidence.get(f"{prefix}date_source")):
                # Absolute date (ISO, "the 12th", "March 12"): the anchor cannot move it.
                continue
            if phrase:
                resolved = spec.resolve_datetime(str(phrase), new_anchor)
                if resolved is None:
                    # Durations ("in thirty minutes") are offsets from the anchor, so
                    # they must be re-resolved too, not shifted by a fixed delta.
                    resolved = spec.resolve_duration(str(phrase), new_anchor)
                if resolved is not None:
                    args[field] = resolved["datetime"]
                    continue
            # Derived end ("begin+1h" and similar): keep the *spoken* interval, so a
            # 90-minute meeting stays 90 minutes instead of collapsing to an hour.
            if field == "end_time" and span is not None and "begin_time" in args:
                begin = spec.parse_iso(args["begin_time"])
                if begin is not None:
                    args[field] = (begin + span).strftime(spec.ISO_FMT)
                    continue
            # No phrase at all: shift by whole days, keeping the time of day.
            args[field] = _shift_iso(args[field], rolled)
        # Alarm hour/minute are derived from the instant, so they move with it.
        if atype == "alarm_timer" and "datetime" in args:
            moment = spec.parse_iso(args["datetime"])
            if moment is not None:
                args["hour"], args["minute"] = moment.hour, moment.minute

    out["recording_datetime"] = f"{anchor_date}T{case['recording_datetime'][11:]}"
    out["provenance"] = {**(out.get("provenance") or {}), "reanchored_to": anchor_date}
    return out


def compare_args(
    atype: str, expected: dict, got: dict, optional: list[str] | None = None
) -> tuple[bool, bool | None, dict, int]:
    """Compare one predicted argument set to the expected one.

    Returns ``(arg_ok, date_ok, detail, agreements)``.

    * ``arg_ok``  - every scored *non-datetime* argument agrees. Datetimes are left
      to ``date_ok`` so that a wrong date costs ``date_accuracy`` only, not both.
    * ``date_ok`` - ``None`` when the expected action carries no datetime argument,
      otherwise every datetime argument agrees (within ``spec.DATE_TOLERANCE_S``).
    * ``detail``  - one entry per disagreeing field, for the report.
    * ``agreements`` - number of scored fields that agree (used to break ties when
      several pairings score the same).

    Fields named in ``optional`` (the expected *action*'s ``optional_args``) are
    skipped: the ground truth cannot demand a value the recording never spoke, and
    predicting them anyway is not penalised either.
    """
    detail: dict[str, str] = {}
    fields = spec.ACTION_SPEC[atype]["types"]
    dt_fields = set(spec.ACTION_SPEC[atype]["datetime"])
    skip = set(optional or ())
    agreements = 0
    arg_ok = True
    date_flags: list[bool] = []
    for field in fields:
        if field in skip:
            continue
        want = expected.get(field)
        have = got.get(field)
        if want in (None, ""):
            continue
        if field in dt_fields:
            want_dt, have_dt = parse_iso_loose(want), parse_iso_loose(have)
            if want_dt is None or have_dt is None:
                date_flags.append(False)
                detail[field] = "missing-datetime"
                continue
            delta = abs((want_dt - have_dt).total_seconds())
            if delta > spec.DATE_TOLERANCE_S:
                date_flags.append(False)
                detail[field] = f"off-by-{int(delta)}s"
            else:
                date_flags.append(True)
                agreements += 1
            continue
        if field in PHONE_FIELDS:
            if norm_phone(want) != norm_phone(have):
                arg_ok = False
                detail[field] = f"want {want}, got {have!r}"
            else:
                agreements += 1
            continue
        if isinstance(want, int) and not isinstance(want, bool):
            if have != want:
                arg_ok = False
                detail[field] = f"want {want}, got {have!r}"
            else:
                agreements += 1
            continue
        if isinstance(want, bool):
            if bool(have) != want:
                arg_ok = False
                detail[field] = f"want {want}, got {have!r}"
            else:
                agreements += 1
            continue
        if isinstance(want, list) or field in FREE_TEXT_FIELDS or field == "key_points":
            f1 = token_f1(free_text_of(field, want), free_text_of(field, have))
            if f1 < FREE_TEXT_F1_MIN:
                arg_ok = False
                detail[field] = f"free-text F1 {f1:.2f}"
            else:
                agreements += 1
            continue
        if norm_text(want) != norm_text(have if have is not None else ""):
            arg_ok = False
            detail[field] = "text mismatch"
        else:
            agreements += 1
    date_ok = all(date_flags) if date_flags else None
    return arg_ok, date_ok, detail, agreements


def arg_matches(
    atype: str, expected: dict, got: dict, optional: list[str] | None = None
) -> tuple[bool, dict]:
    """Full agreement (arguments *and* dates) for one pair; kept for callers.

    ``score.match_case`` uses ``compare_args`` directly so the two metrics stay
    separate; this wrapper is the "is this pair a complete match" convenience.
    """
    arg_ok, date_ok, detail, _ = compare_args(atype, expected, got, optional=optional)
    return (arg_ok and date_ok is not False), detail


def load_cases(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def load_predictions(path: Path | None, cases: list[dict]) -> tuple[dict[str, list[dict]], dict[str, str]]:
    """Return ``({case id: [action, ...]}, {case id: anchor_date})``.

    The anchor map carries a prediction row's own ``anchor_date``, if it declared
    one, so a mixed predictions file is scored against the clock each row used.
    """
    if path is None:
        return {case["id"]: [] for case in cases}, {}
    preds: dict[str, list[dict]] = {}
    anchors: dict[str, str] = {}
    for line in path.read_text().splitlines():
        if not line.strip():
            continue
        obj = json.loads(line)
        cid = str(obj["id"])
        preds[cid] = list(obj.get("actions") or [])
        value = obj.get("anchor_date")
        if isinstance(value, str) and len(value) >= 10:
            anchors[cid] = value[:10]
    return preds, anchors


_ASSIGN_EXACT_MAX = 8


def _assign(cost: list[list[float]]) -> tuple[list[int], list[int]]:
    """Minimum-cost one-to-one assignment for a (possibly rectangular) cost matrix.

    Uses ``scipy.optimize.linear_sum_assignment`` when it is importable; otherwise an
    exact brute-force search for small groups. The objective is fixed and no tie is
    broken at random, so reversing a prediction's order cannot change the totals.
    """
    n_rows = len(cost)
    n_cols = len(cost[0]) if cost else 0
    if n_rows == 0 or n_cols == 0:
        return [], []
    try:
        from scipy.optimize import linear_sum_assignment
        import numpy as np
    except ImportError:
        return _assign_exact(cost)
    rows, cols = linear_sum_assignment(np.array(cost, dtype=float))
    return [int(r) for r in rows], [int(c) for c in cols]


def _assign_exact(cost: list[list[float]]) -> tuple[list[int], list[int]]:
    """Exact assignment without scipy: enumerate permutations for small groups.

    Groups are tiny (one expected action per action type in almost every case), but
    the fallback stays exact rather than greedy up to ``_ASSIGN_EXACT_MAX`` so a
    scipy-free interpreter still scores identically.
    """
    n_rows, n_cols = len(cost), len(cost[0])
    k = min(n_rows, n_cols)
    if max(n_rows, n_cols) <= _ASSIGN_EXACT_MAX:
        if n_rows <= n_cols:
            best = min(
                itertools.permutations(range(n_cols), n_rows),
                key=lambda cols: sum(cost[r][cols[r]] for r in range(n_rows)),
            )
            return list(range(n_rows)), list(best)
        best = min(
            itertools.permutations(range(n_rows), n_cols),
            key=lambda rows: sum(cost[rows[c]][c] for c in range(n_cols)),
        )
        return list(best), list(range(n_cols))
    # Too large to enumerate: deterministic greedy by cost.
    candidates = sorted((cost[r][c], r, c) for r in range(n_rows) for c in range(n_cols))
    rows: list[int] = []
    cols: list[int] = []
    used_r: set[int] = set()
    used_c: set[int] = set()
    for _, r, c in candidates:
        if r in used_r or c in used_c:
            continue
        used_r.add(r)
        used_c.add(c)
        rows.append(r)
        cols.append(c)
        if len(rows) == k:
            break
    return rows, cols


def _pair_cost(atype: str, exp_action: dict, pred: dict) -> float:
    """Cost of pairing one expected action with one predicted action (lower is better).

    The primary objective is the number of metrics the pair satisfies - full argument
    agreement and date agreement - so the assignment maximises ``full_arg_ok +
    date_ok`` first; the number of agreeing fields breaks ties, so among equally good
    pairings the one with the most agreement in common is chosen. The 1000 weight
    keeps the two objectives strictly ordered (a pair has at most a handful of fields).
    """
    arg_ok, date_ok, _, agreements = compare_args(
        atype,
        exp_action.get("arguments") or {},
        pred.get("arguments") or {},
        optional=exp_action.get("optional_args"),
    )
    metric = int(arg_ok) + int(date_ok is True)
    return -(1000.0 * metric + agreements)


def match_case(case: dict, predicted: list[dict]) -> dict:
    """One-to-one match of predicted calls to expected calls, per action type.

    Pairing is confined to one action type (a call can only match an expected action
    of the same type), and within a type it is chosen by Hungarian assignment on
    argument agreement rather than by position, so the score does not depend on the
    order the model emitted its calls in. ``arg_hits`` and ``date_pairs`` stay
    parallel to ``pairs`` so callers can read either metric per pair.
    """
    expected = list(case["expected"]["actions"])
    pred_ids: dict[str, list[int]] = defaultdict(list)
    exp_ids: dict[str, list[int]] = defaultdict(list)
    for pi, pred in enumerate(predicted):
        pred_ids[str(pred.get("type"))].append(pi)
    for ei, exp in enumerate(expected):
        exp_ids[str(exp.get("type"))].append(ei)

    records: list[tuple[int, int, bool, bool | None, dict]] = []
    for atype, pids in pred_ids.items():
        eids = exp_ids.get(atype)
        if not eids or atype not in spec.ACTION_SPEC:
            continue
        cost = [
            [_pair_cost(atype, expected[ei], predicted[pi]) for ei in eids]
            for pi in pids
        ]
        rows, cols = _assign(cost)
        for r, c in zip(rows, cols):
            pi, ei = pids[r], eids[c]
            arg_ok, date_ok, detail, _ = compare_args(
                atype,
                expected[ei].get("arguments") or {},
                predicted[pi].get("arguments") or {},
                optional=expected[ei].get("optional_args"),
            )
            records.append((pi, ei, arg_ok, date_ok, detail))
    records.sort()

    pairs = [(pi, ei, (arg_ok and date_ok is not False), detail) for pi, ei, arg_ok, date_ok, detail in records]
    matched_expected = {ei for _, ei, _, _, _ in records}
    matched_predicted = {pi for pi, _, _, _, _ in records}
    return {
        "pairs": pairs,
        "matched_expected": matched_expected,
        "matched_predicted": matched_predicted,
        "arg_hits": [arg_ok for _, _, arg_ok, _, _ in records],
        "pair_date_ok": [date_ok for _, _, _, date_ok, _ in records],
        "date_pairs": [date_ok for _, _, _, date_ok, _ in records if date_ok is not None],
        "missed_expected": [expected[i]["type"] for i in range(len(expected)) if i not in matched_expected],
        "false_predicted": [predicted[i].get("type") for i in range(len(predicted)) if i not in matched_predicted],
    }


def validate_predictions(predicted: list[dict]) -> tuple[int, list[str]]:
    """Count well-formed calls and collect a bounded sample of violations."""
    bad: list[str] = []
    for pred in predicted:
        problems = spec.validate_action(pred)
        if problems:
            bad.append(problems[0])
    return len(predicted) - len(bad), bad


def summarise(rows: list[dict]) -> dict:
    total_expected = sum(len(r["case"]["expected"]["actions"]) for r in rows)
    total_predicted = sum(len(r["predicted"]) for r in rows)
    tp = sum(len(r["match"]["pairs"]) for r in rows)
    arg_ok = sum(sum(r["match"]["arg_hits"]) for r in rows)
    date_total = sum(len(r["match"]["date_pairs"]) for r in rows)
    date_ok = sum(sum(r["match"]["date_pairs"]) for r in rows)
    valid = sum(r["valid_calls"] for r in rows)
    violations: Counter = Counter()
    for row in rows:
        for v in row["violations"]:
            violations[v] += 1
    by_type: dict[str, dict[str, int]] = defaultdict(lambda: {"expected": 0, "predicted": 0, "matched": 0, "arg_ok": 0})
    for row in rows:
        for exp in row["case"]["expected"]["actions"]:
            by_type[exp["type"]]["expected"] += 1
        for pred in row["predicted"]:
            by_type[str(pred.get("type"))]["predicted"] += 1
        for (_, ei, _ok, _detail), pair_arg_ok in zip(row["match"]["pairs"], row["match"]["arg_hits"]):
            atype = row["case"]["expected"]["actions"][ei]["type"]
            by_type[atype]["matched"] += 1
            by_type[atype]["arg_ok"] += int(pair_arg_ok)

    # A case that lists distractor utterances is one where an action-shaped sentence
    # must *not* produce a call; an unmatched prediction there is the direct signal.
    distractor_hits = sum(
        len(row["match"]["false_predicted"]) for row in rows if row["case"].get("negatives")
    )

    def div(a: int, b: int) -> float:
        return round(a / b, 4) if b else 0.0

    precision = div(tp, total_predicted)
    recall = div(tp, total_expected)
    return {
        "cases": len(rows),
        "text_cases": sum(1 for r in rows if r["case"]["modality"] == "text"),
        "audio_cases": sum(1 for r in rows if r["case"]["modality"] == "audio"),
        "expected_calls": total_expected,
        "predicted_calls": total_predicted,
        "validity": div(valid, total_predicted),
        "type_precision": precision,
        "type_recall": recall,
        "type_f1": round(2 * precision * recall / (precision + recall), 4) if precision + recall else 0.0,
        "arg_accuracy": div(arg_ok, tp),
        "date_accuracy": div(date_ok, date_total),
        "date_pairs": date_total,
        "false_action_rate": div(total_predicted - tp, total_predicted),
        "distractor_hits": distractor_hits,
        "missed_calls": total_expected - tp,
        "top_violations": violations.most_common(8),
        "by_type": {k: dict(v) for k, v in sorted(by_type.items())},
    }


def report_text(summary: dict, extra: dict | None = None) -> str:
    lines = [
        "=== bench/actions score report ===",
        f"cases                 {summary['cases']} (text {summary['text_cases']}, audio {summary['audio_cases']})",
        f"expected / predicted  {summary['expected_calls']} / {summary['predicted_calls']} calls",
        f"tool-call validity    {summary['validity']:.3f}",
        f"action type P/R/F1    {summary['type_precision']:.3f} / {summary['type_recall']:.3f} / {summary['type_f1']:.3f}",
        f"argument accuracy     {summary['arg_accuracy']:.3f} (of matched pairs)",
        f"date accuracy         {summary['date_accuracy']:.3f} ({summary['date_pairs']} datetime args)",
        f"false-action rate     {summary['false_action_rate']:.3f}",
        f"distractor hits       {summary['distractor_hits']}",
        f"missed calls          {summary['missed_calls']}",
    ]
    if summary["top_violations"]:
        lines.append("top violations:")
        lines += [f"  {count:5d}  {msg}" for msg, count in summary["top_violations"]]
    lines.append("per action type (expected / predicted / matched / args ok):")
    for atype, row in summary["by_type"].items():
        lines.append(
            f"  {atype:16s} {row['expected']:4d} / {row['predicted']:4d} / {row['matched']:4d} / {row['arg_ok']:4d}"
        )
    if extra:
        lines.append(json.dumps(extra, indent=2))
    return "\n".join(lines)


def _score_rows(cases: list[dict], preds: dict[str, list[dict]]) -> list[dict]:
    """Build the per-case rows ``summarise`` consumes."""
    rows: list[dict] = []
    for case in cases:
        predicted = preds.get(case["id"], [])
        valid_calls, violations = validate_predictions(predicted)
        rows.append(
            {
                "id": case["id"],
                "case": case,
                "predicted": predicted,
                "match": match_case(case, predicted),
                "valid_calls": valid_calls,
                "violations": violations,
            }
        )
    return rows


def _gold_predictions(cases: list[dict]) -> dict[str, list[dict]]:
    """The ground truth fed back as predictions: every case must score perfectly."""
    return {
        case["id"]: [
            {"type": a["type"], "arguments": copy.deepcopy(a.get("arguments") or {})}
            for a in case["expected"]["actions"]
        ]
        for case in cases
    }


def _case_for(cases: list[dict], atype: str, *, exclude_type: str | None = None, negatives: bool = False) -> dict:
    """First case expecting ``atype`` (and, optionally, not expecting ``exclude_type``)."""
    for case in cases:
        types = [a["type"] for a in case["expected"]["actions"]]
        if atype not in types or (exclude_type is not None and exclude_type in types):
            continue
        if negatives and not case.get("negatives"):
            continue
        return case
    raise AssertionError(f"no case expects {atype!r} (negatives={negatives})")


def _synthetic_case(case_id: str, action: dict) -> dict:
    """A minimal one-action case, so a check can isolate one rule."""
    return {
        "id": case_id,
        "modality": "text",
        "recording_datetime": "2026-01-05T10:00:00",
        "expected": {"actions": [action], "summary_key_points": []},
        "negatives": [],
    }


def _match_signature(row: dict) -> list[tuple[str, bool, bool | None, str]]:
    """Order-independent view of a row's match, for the order-independence check.

    Pair indices necessarily move when the prediction list is reversed; what must
    not move is *which* action type was paired, and with what agreement.
    """
    expected = row["case"]["expected"]["actions"]
    return sorted(
        (expected[ei]["type"], bool(ok), -1 if date_ok is None else int(date_ok), json.dumps(detail, sort_keys=True))
        for (_, ei, ok, detail), date_ok in zip(row["match"]["pairs"], row["match"]["pair_date_ok"])
    )


def _self_test() -> int:
    """Self-checks for the scoring rules. Prints one line per check; exits nonzero on failure.

    Every check is an assertion, so a silent pass is the only pass. The last check runs
    the script as a subprocess to prove a bare invocation leaves the checked-in
    ``score_report.json`` alone.
    """
    checks = 0

    def check(label: str, ok: bool, detail: str = "") -> None:
        nonlocal checks
        checks += 1
        status = "ok  " if ok else "FAIL"
        print(f"  {status} {label}{(' - ' + detail) if detail else ''}")
        assert ok, f"{label} {detail}"

    cases = load_cases(CASES)
    print(f"self-test on {len(cases)} cases from {CASES.name}")

    # 1. Gold in, gold out: perfect scores everywhere, no false or missed actions.
    gold = _gold_predictions(cases)
    gold_rows = _score_rows(cases, gold)
    s = summarise(gold_rows)
    print("1. gold predictions score 1.0")
    for key in ("type_precision", "type_recall", "type_f1", "arg_accuracy", "date_accuracy", "validity"):
        check(f"{key} == 1.0", s[key] == 1.0, f"got {s[key]}")
    check("false_action_rate == 0.0", s["false_action_rate"] == 0.0, f"got {s['false_action_rate']}")
    check("missed_calls == 0", s["missed_calls"] == 0, f"got {s['missed_calls']}")
    check("distractor_hits == 0", s["distractor_hits"] == 0, f"got {s['distractor_hits']}")
    check("date_pairs > 0 (dates were actually scored)", s["date_pairs"] > 0, f"got {s['date_pairs']}")

    # 2. Order independence: reversing every prediction list changes nothing.
    reversed_rows = _score_rows(cases, {cid: list(reversed(actions)) for cid, actions in gold.items()})
    print("2. shuffling prediction order changes nothing")
    check("summary identical under reversal", summarise(reversed_rows) == s)
    check(
        "per-case match content identical under reversal",
        [_match_signature(r) for r in reversed_rows] == [_match_signature(r) for r in gold_rows],
    )
    # The critic's example: audio-011 expects 3 alarm_timers, where a positional matcher
    # could pair the wrong ones. Reversed, the assignment must still be perfect.
    tie_case = next((c for c in cases if sum(1 for a in c["expected"]["actions"] if a["type"] == "alarm_timer") >= 3), None)
    if tie_case is not None:
        rev = _score_rows([tie_case], {tie_case["id"]: list(reversed(gold[tie_case["id"]]))})[0]
        check(f"{tie_case['id']}: 3+ alarms still match exactly reversed", rev["match"]["arg_hits"] == [True] * len(rev["match"]["pairs"]))

    # 3. A wrong date costs date accuracy only.
    dated = next(
        (
            c
            for c in cases
            if any(a["type"] == "calendar_event" and "begin_time" in (a.get("arguments") or {}) for a in c["expected"]["actions"])
        ),
        None,
    )
    assert dated is not None, "no case with a calendar_event begin_time"
    print("3. one wrong date lowers only date accuracy")
    bad_date = {cid: copy.deepcopy(actions) for cid, actions in gold.items()}
    for pred in bad_date[dated["id"]]:
        if pred["type"] == "calendar_event" and "begin_time" in pred["arguments"]:
            pred["arguments"]["begin_time"] = _shift_iso(pred["arguments"]["begin_time"], 1)
    s_bad = summarise(_score_rows(cases, bad_date))
    check("date_accuracy dropped", s_bad["date_accuracy"] < s["date_accuracy"], f"{s_bad['date_accuracy']} < {s['date_accuracy']}")
    check("arg_accuracy unchanged", s_bad["arg_accuracy"] == s["arg_accuracy"], f"{s_bad['arg_accuracy']} vs {s['arg_accuracy']}")
    check("type P/R/F1 unchanged", (s_bad["type_precision"], s_bad["type_recall"], s_bad["type_f1"]) == (s["type_precision"], s["type_recall"], s["type_f1"]))
    check("false_action_rate unchanged", s_bad["false_action_rate"] == s["false_action_rate"])
    check("wrong date is not silently a missed action", s_bad["missed_calls"] == 0, f"got {s_bad['missed_calls']}")

    # 4. A hallucinated action lowers precision and counts as a false action.
    print("4. a hallucinated action lowers precision and counts toward false-action")
    target = _case_for(cases, "summarize", exclude_type="maps", negatives=True)
    hallucinated = {cid: copy.deepcopy(actions) for cid, actions in gold.items()}
    hallucinated[target["id"]].append({"type": "maps", "arguments": {"query": "nearest coffee"}})
    s_hall = summarise(_score_rows(cases, hallucinated))
    check("type_precision dropped", s_hall["type_precision"] < s["type_precision"], f"{s_hall['type_precision']} < {s['type_precision']}")
    check("false_action_rate rose", s_hall["false_action_rate"] > s["false_action_rate"])
    check("recall unchanged", s_hall["type_recall"] == s["type_recall"])
    if target.get("negatives"):
        check("distractor_hits rose", s_hall["distractor_hits"] == s["distractor_hits"] + 1, f"got {s_hall['distractor_hits']}")

    # 5. A missed action lowers recall.
    print("5. a missed action lowers recall")
    missed = {cid: copy.deepcopy(actions) for cid, actions in gold.items()}
    dropped = missed[target["id"]].pop()
    s_miss = summarise(_score_rows(cases, missed))
    check("type_recall dropped", s_miss["type_recall"] < s["type_recall"], f"{s_miss['type_recall']} < {s['type_recall']}")
    check("precision unchanged", s_miss["type_precision"] == s["type_precision"])
    check("missed_calls == 1", s_miss["missed_calls"] == 1, f"got {s_miss['missed_calls']}")
    check("the dropped call is the missed one", missed[target["id"]] == gold[target["id"]][:-1], f"dropped {dropped['type']}")

    # 6. An omitted optional argument keeps argument accuracy at 1.0.
    print("6. an omitted optional arg keeps argument accuracy at 1.0")
    opt_action = {
        "type": "calendar_event",
        "arguments": {"title": "Sync", "begin_time": "2026-01-06T09:00:00", "end_time": "2026-01-06T09:30:00", "location": "Room 4"},
        "optional_args": ["location"],
    }
    opt_case = _synthetic_case("self-optional", opt_action)
    omitted = {"self-optional": [{"type": "calendar_event", "arguments": {"title": "Sync", "begin_time": "2026-01-06T09:00:00", "end_time": "2026-01-06T09:30:00"}}]}
    s_omit = summarise(_score_rows([opt_case], omitted))
    check("arg_accuracy == 1.0 without the optional arg", s_omit["arg_accuracy"] == 1.0, f"got {s_omit['arg_accuracy']}")
    check("date_accuracy == 1.0 without the optional arg", s_omit["date_accuracy"] == 1.0)
    wrong_opt = {"self-optional": [{"type": "calendar_event", "arguments": {**opt_action["arguments"], "location": "somewhere else"}}]}
    s_wrong_opt = summarise(_score_rows([opt_case], wrong_opt))
    check("a wrong optional value is not penalised", s_wrong_opt["arg_accuracy"] == 1.0, f"got {s_wrong_opt['arg_accuracy']}")
    required_missing = {"self-optional": [{"type": "calendar_event", "arguments": {"begin_time": "2026-01-06T09:00:00", "end_time": "2026-01-06T09:30:00"}}]}
    s_req = summarise(_score_rows([opt_case], required_missing))
    check("a missing *required* arg still costs accuracy", s_req["arg_accuracy"] < 1.0, f"got {s_req['arg_accuracy']}")

    # 7. A paraphrased free-text argument (token-F1 ~0.7) counts as correct.
    print("7. a paraphrased email body counts as correct")
    want = "Hi Sam, the meeting moved to Thursday at 3pm in the main conference room. Please bring the updated deck."
    para = "Hi Sam, the meeting is now Thursday at 3pm in the main conference room. Please bring the updated slides."
    f1 = token_f1(want, para)
    check("paraphrase token-F1 is mid-range", 0.5 <= f1 <= 0.9, f"F1 {f1:.2f}")
    email_action = {"type": "email_draft", "arguments": {"extra_email": "sam@example.com", "extra_subject": "Meeting", "extra_text": want}}
    email_case = _synthetic_case("self-email", email_action)
    para_pred = {"self-email": [{"type": "email_draft", "arguments": {**email_action["arguments"], "extra_text": para}}]}
    s_para = summarise(_score_rows([email_case], para_pred))
    check("paraphrased body scores 1.0", s_para["arg_accuracy"] == 1.0, f"got {s_para['arg_accuracy']}")
    off_topic = {"self-email": [{"type": "email_draft", "arguments": {**email_action["arguments"], "extra_text": "Completely unrelated text about lunch plans and the weather."}}]}
    s_off = summarise(_score_rows([email_case], off_topic))
    check("an unrelated body still scores 0.0", s_off["arg_accuracy"] == 0.0, f"got {s_off['arg_accuracy']}")
    check("token_f1 rejects an empty side", token_f1(want, "") == 0.0 and token_f1("", want) == 0.0)

    # 8. Phone numbers compare on digits only.
    print("8. phone numbers compare on digits only")
    sms_action = {"type": "sms_draft", "arguments": {"phone_number": "07700 900123", "sms_body": "on my way"}}
    sms_case = _synthetic_case("self-sms", sms_action)
    for variant in ("07700-900123", "07700900123", "07700 900123"):
        s_sms = summarise(_score_rows([sms_case], {"self-sms": [{"type": "sms_draft", "arguments": {"phone_number": variant, "sms_body": "On my way!"}}]}))
        check(f"phone {variant!r} matches", s_sms["arg_accuracy"] == 1.0, f"got {s_sms['arg_accuracy']}")
    s_sms_bad = summarise(_score_rows([sms_case], {"self-sms": [{"type": "sms_draft", "arguments": {"phone_number": "07700 900124", "sms_body": "on my way"}}]}))
    check("a different number still fails", s_sms_bad["arg_accuracy"] == 0.0, f"got {s_sms_bad['arg_accuracy']}")

    # 9. --anchor-date re-resolves relative references and leaves absolute ones alone.
    print("9. --anchor-date moves relative dates only")
    anchor = "2026-09-27"
    absolute = next(
        c
        for c in cases
        if any(
            spec.is_absolute_date_source(((a.get("evidence") or {}).get("date_source")))
            and a["type"] in ("calendar_event", "reminder")
            for a in c["expected"]["actions"]
        )
    )
    relative = next(
        c
        for c in cases
        if any(
            "next" in str(((a.get("evidence") or {}).get("date_source") or ""))
            and a["type"] == "calendar_event"
            for a in c["expected"]["actions"]
        )
    )
    abs_before = [a["arguments"] for a in absolute["expected"]["actions"] if a["type"] == "calendar_event"]
    abs_after = [a["arguments"] for a in reanchor_case(absolute, anchor)["expected"]["actions"] if a["type"] == "calendar_event"]
    check(f"{absolute['id']}: absolute date stayed put", abs_before == abs_after, f"{abs_before} -> {abs_after}")
    rel_before = [a["arguments"].get("begin_time") for a in relative["expected"]["actions"] if a["type"] == "calendar_event"]
    rel_after = [a["arguments"].get("begin_time") for a in reanchor_case(relative, anchor)["expected"]["actions"] if a["type"] == "calendar_event"]
    check(f"{relative['id']}: relative date moved", rel_before != rel_after, f"{rel_before} -> {rel_after}")
    check("reanchored clock recorded", reanchor_case(relative, anchor)["recording_datetime"].startswith(anchor))
    # The old code only skipped `date_source == "explicit-iso"`, so a spoken
    # day-of-month was re-resolved as if it were relative.
    for source in ("the 12th", "march 12", "12th", "explicit-iso"):
        check(f"date_source {source!r} counts as absolute", spec.is_absolute_date_source(source))
    for source in ("tomorrow", "next wednesday", "in thirty minutes", "anchor+30min", "anchor-date", "rolled-forward"):
        check(f"date_source {source!r} counts as relative", not spec.is_absolute_date_source(source))
    # "March 12th" is spoken absolutely and the resolver tags it as the day-of-month.
    check(
        "a spoken 'March 12th' resolves to an absolute source tag",
        spec.resolve_datetime("March 12th at 2pm", spec.parse_iso("2019-03-04T18:00:00"))["date_source"] == "the 12th",
    )
    spoken = _synthetic_case(
        "self-absolute",
        {
            "type": "calendar_event",
            "arguments": {"title": "Committee", "begin_time": "2019-03-12T14:00:00", "end_time": "2019-03-12T15:30:00"},
            "evidence": {"date_phrase": "March 12th at 2pm", "date_source": "the 12th"},
        },
    )
    spoken["recording_datetime"] = "2019-03-04T18:00:00"
    moved = reanchor_case(spoken, anchor)["expected"]["actions"][0]["arguments"]
    check("a spoken absolute date survives re-anchoring", moved["begin_time"] == "2019-03-12T14:00:00", moved["begin_time"])

    # 10. The assignment engine agrees with exact enumeration.
    print("10. Hungarian assignment agrees with exact enumeration")
    try:
        import scipy.optimize  # noqa: F401
        engine = "scipy"
    except ImportError:
        engine = "brute-force fallback"
    rng = __import__("random").Random(7)
    for trial in range(20):
        n, m = rng.randint(1, 5), rng.randint(1, 5)
        cost = [[float(rng.randint(0, 30)) for _ in range(m)] for _ in range(n)]
        r1, c1 = _assign(cost)
        r2, c2 = _assign_exact(cost)
        t1 = sum(cost[r][c] for r, c in zip(r1, c1))
        t2 = sum(cost[r][c] for r, c in zip(r2, c2))
        assert t1 == t2, f"trial {trial}: {t1} != {t2}"
        assert len(set(r1)) == len(r1) and len(set(c1)) == len(c1)
    check(f"20 random cost matrices: same total as brute force (engine: {engine})", True)

    # 11. A bare invocation must not clobber the checked-in report.
    print("11. a bare invocation does not clobber score_report.json")
    checked_in = HERE / "score_report.json"
    before = checked_in.read_bytes() if checked_in.exists() else None
    proc = subprocess.run(
        [sys.executable, str(Path(__file__).resolve()), "--empty", "--limit", "2"],
        capture_output=True,
        text=True,
        cwd=str(HERE.parent.parent),
    )
    check("bare run exited 0", proc.returncode == 0, proc.stderr.strip()[-300:])
    after = checked_in.read_bytes() if checked_in.exists() else None
    check("score_report.json untouched", before == after, "file changed" if before != after else "")
    check("bare run reported the temp-file fallback", "--report not given" in proc.stdout)
    written = next((ln.split("->", 1)[1].strip() for ln in proc.stdout.splitlines() if "per-case detail ->" in ln), "")
    check(
        "detail went to a temp file, not the checked-in report",
        bool(written) and Path(written).resolve() != checked_in.resolve(),
        f"wrote {written}",
    )

    print(f"self-test: {checks} checks passed")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", type=Path, default=CASES)
    ap.add_argument("--predictions", type=Path, help="predictions.jsonl")
    ap.add_argument("--empty", action="store_true", help="score the empty-prediction baseline")
    ap.add_argument("--judge", action="store_true", help="run the LLM summary judge on text cases")
    ap.add_argument(
        "--anchor-date",
        metavar="YYYY-MM-DD",
        help="re-resolve every relative ground-truth date against this date before "
        "scoring. Use it to score a run that resolved relative phrases against its "
        "own clock (the Gallery baseline cannot set the phone clock): the ground "
        "truth moves to that day, times of day are kept, and absolute dates "
        "('March 12th') stay put. A per-prediction `anchor_date` field takes "
        "precedence over this value.",
    )
    ap.add_argument(
        "--report",
        type=Path,
        default=None,
        help="write per-case JSON detail here. Defaults to a temporary file, so a "
        "bare run can never overwrite the checked-in bench/actions/score_report.json.",
    )
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument(
        "--self-test",
        action="store_true",
        help="run the scoring rules' self-checks against cases.jsonl and exit. "
        "Needs neither --predictions nor --empty.",
    )
    ap.add_argument(
        "--exclude-type",
        action="append",
        default=[],
        metavar="TYPE",
        help="drop this action type from both expected and predicted before scoring "
        "(repeatable; e.g. --exclude-type summarize for a baseline with no summarizer)",
    )
    args = ap.parse_args()
    if args.self_test:
        return _self_test()
    if not args.predictions and not args.empty:
        ap.error("pass --predictions FILE or --empty")
    if args.anchor_date:
        try:
            spec.parse_iso(f"{args.anchor_date}T00:00:00")
        except ValueError:
            ap.error(f"--anchor-date must be YYYY-MM-DD, got {args.anchor_date!r}")
    report_path = args.report
    if report_path is None:
        handle, tmp_name = tempfile.mkstemp(prefix="bench-actions-score-", suffix=".json")
        os.close(handle)
        report_path = Path(tmp_name)

    cases = load_cases(args.cases)
    if args.limit:
        cases = cases[: args.limit]
    preds, row_anchors = load_predictions(args.predictions, cases)

    # Re-anchor the ground truth to the clock the predictions were resolved against.
    # A row's own ``anchor_date`` wins over the run-level flag.
    if args.anchor_date or row_anchors:
        for case in cases:
            anchor = row_anchors.get(case["id"]) or args.anchor_date
            if anchor:
                case.update(reanchor_case(case, anchor))

    if args.exclude_type:
        dropped = set(args.exclude_type)
        for case in cases:
            case["expected"]["actions"] = [
                a for a in case["expected"]["actions"] if a.get("type") not in dropped
            ]
        preds = {
            cid: [a for a in actions if a.get("type") not in dropped]
            for cid, actions in preds.items()
        }

    rows: list[dict] = []
    for case in cases:
        predicted = preds.get(case["id"], [])
        valid_calls, violations = validate_predictions(predicted)
        rows.append(
            {
                "id": case["id"],
                "case": case,
                "predicted": predicted,
                "match": match_case(case, predicted),
                "valid_calls": valid_calls,
                "violations": violations,
            }
        )

    summary = summarise(rows)
    extra: dict = {}
    if args.judge:
        import summary_judge

        extra["summary_judge"] = summary_judge.run(rows)
        summary["summary_judge"] = extra["summary_judge"]

    per_case = [
        {
            "id": row["id"],
            "modality": row["case"]["modality"],
            "expected": [a["type"] for a in row["case"]["expected"]["actions"]],
            "predicted": [a.get("type") for a in row["predicted"]],
            "missed": row["match"]["missed_expected"],
            "false": row["match"]["false_predicted"],
            "args_ok": sum(row["match"]["arg_hits"]),
            "args_total": len(row["match"]["arg_hits"]),
        }
        for row in rows
    ]
    report_path.write_text(json.dumps({"summary": summary, "cases": per_case}, indent=2) + "\n")
    print(report_text(summary, extra))
    try:
        shown = report_path.resolve().relative_to(HERE.parent.parent)
    except ValueError:
        shown = report_path.resolve()
    print(f"\nper-case detail -> {shown}")
    if args.report is None:
        print("(--report not given: detail written to a temp file, nothing overwritten)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
