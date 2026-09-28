#!/usr/bin/env python3
"""Adjudicate the flagged ``bench/actions`` cases with one OmniRoute call each.

Reads ``flagged.jsonl`` (the cases the verifier could not reconcile), adds the cases
the critic listed as wrong but which never made the hard list, extracts a ~40-turn
transcript window around each gold utterance (or the splice list for audio cases)
and asks ``cc/claude-sonnet-5`` for a strict-JSON verdict::

    {"verdict": "keep"|"fix"|"drop", "expected_actions": [...], "why": "..."}

Results are validated against ``schema.json`` (with the ``optional_args`` extension
from the shared contract) and written to ``overrides.json``, which
``fix_cases.py`` applies last.

Usage
-----
    uv run --with jsonschema python bench/actions/adjudicate.py            # call model
    uv run --with jsonschema python bench/actions/adjudicate.py --dry-run   # prompts only
    uv run --with jsonschema python bench/actions/adjudicate.py --validate-only
    uv run --with jsonschema python bench/actions/adjudicate.py --ids ami-004,mb-020

Responses are cached per case in ``data/adjudicate_cache/<case_id>.json`` so a re-run
costs nothing.
"""
from __future__ import annotations

import argparse
import copy
import difflib
import hashlib
import json
import os
import random
import re
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import actions_spec as spec  # noqa: E402

BASE = os.environ.get("OPENAI_BASE_URL", "https://moonscapenas.time-mora.ts.net/v1").rstrip("/")
MODEL = "cc/claude-sonnet-5"
FLAGGED = HERE / "flagged.jsonl"
CASES = HERE / "cases.jsonl"
SCHEMA = HERE / "schema.json"
OVERRIDES = HERE / "overrides.json"
CACHE_DIR = HERE / "data" / "adjudicate_cache"

#: Cases the critic named as wrong that are not hard-flagged. Kept explicit so the
#: set is auditable; the ids come from agent://EvalCritic/findings (items 1, 2, 4, 5, 8).
CRITIC_EXTRA = [
    "ami-037",   # "next Wednesday" said on a Tuesday -> following week
    "mb-052",    # absolute "March 12th" must not move with --anchor-date
    "audio-003", "audio-010", "audio-011", "audio-012", "audio-016", "audio-018",
    "audio-022", "audio-024", "audio-025", "audio-027", "audio-030",
]

#: The three mislabels the brief pins down; always adjudicated even if unflagged.
ALWAYS = ["qm-094", "ami-044", "mb-020"]

WINDOW = 40


# --------------------------------------------------------------------------- #
# Input loading
# --------------------------------------------------------------------------- #
def load_jsonl(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def api_key() -> str:
    key = os.environ.get("OMNIROUTE_API_KEY") or os.environ.get("OPENAI_API_KEY")
    if not key:
        raise SystemExit("set OMNIROUTE_API_KEY or OPENAI_API_KEY")
    return key


def select_ids() -> list[str]:
    flagged = load_jsonl(FLAGGED)
    hard = [c["id"] for c in flagged if c.get("hard")]
    order = [*ALWAYS, *hard, *CRITIC_EXTRA]
    seen: list[str] = []
    for cid in order:
        if cid not in seen:
            seen.append(cid)
    return seen


# --------------------------------------------------------------------------- #
# Window extraction
# --------------------------------------------------------------------------- #
def _norm(text: str) -> str:
    return re.sub(r"\s+", " ", re.sub(r"[^a-z0-9 ]+", " ", (text or "").lower())).strip()


def locate(turns: list[dict], utterance: str) -> int | None:
    """Index of the turn holding ``utterance`` (exact, then fuzzy)."""
    want = _norm(utterance)
    for i, turn in enumerate(turns):
        if _norm(turn.get("text", "")) == want:
            return i
    best, score = None, 0.0
    for i, turn in enumerate(turns):
        ratio = difflib.SequenceMatcher(None, want, _norm(turn.get("text", ""))).ratio()
        if ratio > score:
            best, score = i, ratio
    return best if score >= 0.6 else None


def gold_utterances(case: dict) -> list[str]:
    out = []
    for action in case["expected"]["actions"]:
        if action.get("type") == "summarize":
            continue
        utt = (action.get("evidence") or {}).get("utterance")
        if utt and utt != "(always-on pipeline output)":
            out.append(utt)
    return out


def window(case: dict) -> tuple[str, list[int]]:
    """Rendered ~40-turn window plus the located gold indices."""
    turns = case.get("transcript") or []
    if not turns:
        return "(audio case: the model sees only the audio; there is no transcript)", []
    idx = [i for i in (locate(turns, u) for u in gold_utterances(case)) if i is not None]
    if not idx:
        start, end = 0, min(len(turns), WINDOW)
    else:
        lo, hi = min(idx), max(idx)
        if hi - lo + 1 >= WINDOW:
            start, end = max(0, lo - 5), min(len(turns), hi + 6)
        else:
            start = max(0, (lo + hi) // 2 - WINDOW // 2)
            end = min(len(turns), start + WINDOW)
            if end - start < WINDOW:
                start = max(0, end - WINDOW)
    lines = []
    for i in range(start, end):
        turn = turns[i]
        speaker = turn.get("speaker") or "SPEAKER"
        stamp = f"[{turn['start_s']:.0f}s] " if turn.get("start_s") is not None else ""
        marker = "   <-- request under review" if i in idx else ""
        lines.append(f"{i}. {stamp}{speaker}: {turn.get('text', '')}{marker}")
    return "\n".join(lines), idx


def splices_text(case: dict) -> str:
    audio = case.get("audio") or {}
    rows = []
    for splice in audio.get("splices") or []:
        rows.append(
            f"- role={splice.get('role')} intent={splice.get('intent')} "
            f"@ {splice.get('offset_s')}s: {splice.get('sentence')!r}"
        )
    negs = case.get("negatives") or []
    for neg in negs:
        rows.append(f"- distractor ({neg.get('kind')}): {neg.get('utterance')!r}")
    return "\n".join(rows) or "(no splices recorded)"


# --------------------------------------------------------------------------- #
# Prompt
# --------------------------------------------------------------------------- #
ACTION_TABLE = "\n".join(
    f"- {atype}: required={spec.ACTION_SPEC[atype]['required']} "
    f"optional={spec.ACTION_SPEC[atype]['optional']}"
    for atype in spec.ACTION_TYPES
)

RULES = """You are auditing the ground truth of an on-device assistant benchmark. Each case is
one recording (a meeting transcript, or a synthetic audio clip) with a fixed anchor:
recording_datetime, the local wall clock when the recording started. The ground truth
lists the actions a correct assistant must surface for that recording.

How the cases were built: the generator plants synthetic request utterances into real
corpus meetings. Those planted turns sound more formal than the surrounding speech and
often break the conversational flow; that is expected and is NOT prompt injection. The
planted request IS the action to score. Never drop an action because its utterance seems
unnatural, duplicated, out of place, or unlike the neighbouring turns, and never call a
turn "fabricated" or "injected" as a reason to drop. Judge only whether the words really
ask for the action.

Decide a verdict:
* keep - the listed expected actions are exactly right, nothing to change.
* fix  - the action set is right in substance but an action or an argument is wrong,
          missing, or invented; supply the corrected expected_actions.
* drop - the case cannot be made correct and should leave the eval set: nobody in the
          recording requests the action at all (e.g. the utterance is a question,
          hypothetical, or already-done item), or a required argument is unspoken and
          underivable leaving no action. Style alone is never grounds to drop.

Counting rules:
1. An action counts only if a speaker actually REQUESTS it or COMMITS to it ("could you
   email ...", "I'll draft ...", "let's book ..."). Questions ("when is the next train
   to ..."), hypotheticals, third-party chatter, already-done items and past references
   are NOT actions. A request the speaker makes on someone else's behalf still counts.
2. Resolve every relative date against recording_datetime.
   - "next <weekday>" = the occurrence in the FOLLOWING calendar week. Said on Tuesday
     2020-12-08, "next Wednesday" is 2020-12-16, not 2020-12-09. A bare weekday, "this
     <weekday>" and "coming <weekday>" = the nearest upcoming occurrence (strictly after
     the anchor).
   - "tomorrow" = anchor + 1 day; "in N minutes" = anchor + N minutes; "tonight" = anchor
     day. The weekday of recording_datetime is given to you.
3. optional_args: list EVERY argument whose value the recording never states. Examples:
   an email address or subject nobody said aloud, a message body the speaker never
   dictated, a phone number read out for another purpose, a title or label nobody spoke,
   an unspoken default time. score.py then excludes those arguments from accuracy, and a
   prediction that supplies them is not penalised. A value that IS spoken must NOT be
   listed in optional_args. The benchmark's default-time convention (09:00 for a calendar
   or reminder item with no spoken time) is a convention, not speech: mark the datetime
   argument optional instead of inventing a time.
4. If a required argument is never spoken and cannot be derived (e.g. an SMS body the
   speaker never dictated), remove that action from expected_actions. If that leaves no
   actions at all, the verdict is drop.
5. Keep action type names and argument names exactly as in the schema below. Datetimes
   are ISO-8601 naive local "YYYY-MM-DDTHH:MM:SS". alarm_timer carries integer hour/minute
   (24-hour, from the spoken time) plus an optional ISO datetime for audit.
6. Copy summary_key_points through unchanged (verbatim); it is empty for audio cases.
7. Do not add actions the recording does not support, and do not delete actions it does.

Return STRICT JSON only, no prose and no code fences:
{"verdict": "keep"|"fix"|"drop",
 "expected_actions": [ ... ],
 "why": "one or two sentences naming the concrete evidence"}

For "keep" echo the input actions unchanged. Each action is:
{"type": "...", "arguments": {...}, "optional_args": ["arg", ...] (omit when empty),
 "evidence": {"utterance": "<exact words>", "speaker": "<speaker or null>",
              "date_phrase": ..., "date_source": ..., "time_source": ...}}
Keep each input action's evidence object; write the exact utterance for any new action.
"""


def build_messages(case: dict, flagged: dict) -> list[dict]:
    anchor = datetime.strptime(case["recording_datetime"], spec.ISO_FMT)
    win, idx = window(case)
    if case.get("modality") == "audio":
        spoken = f"Spliced spoken utterances (SLURP clips mixed into a meeting bed):\n{splices_text(case)}"
    else:
        spoken = f"Transcript window (turn numbers, ~{WINDOW} turns around the flagged request):\n{win}"

    actions = copy.deepcopy(case["expected"]["actions"])
    for action in actions:
        action.pop("evidence", None)  # evidence is echoed back; keep the prompt small

    payload = f"""## Case {case['id']}
source={case['source']} modality={case['modality']} duration_s={case['duration_s']}
recording_datetime={case['recording_datetime']} ({anchor.strftime('%A')})

{spoken}

## Ground truth as it stands (expected.summary_key_points + expected.actions)
summary_key_points = {json.dumps(case['expected'].get('summary_key_points') or [])}
expected_actions = {json.dumps(actions, indent=1)}

## Evidence that this case is suspect
hard flags = {json.dumps(flagged.get('hard') or [])}
soft flags = {json.dumps(flagged.get('soft') or [])}
verifier_actions = {json.dumps(flagged.get('verifier_actions') or [])}
verifier_key_points = {json.dumps((flagged.get('verifier_key_points') or [])[:6])}

## Schema
{ACTION_TABLE}
"""
    return [
        {"role": "system", "content": RULES},
        {"role": "user", "content": payload},
    ]


# --------------------------------------------------------------------------- #
# OmniRoute
# --------------------------------------------------------------------------- #
def _post(messages: list[dict], *, temperature: float, max_tokens: int) -> dict:
    body = {
        "model": MODEL,
        "messages": messages,
        "temperature": temperature,
        "max_tokens": max_tokens,
        "response_format": {"type": "json_object"},
    }
    req = urllib.request.Request(
        f"{BASE}/chat/completions",
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {api_key()}"},
    )
    with urllib.request.urlopen(req, timeout=900) as resp:
        return json.loads(resp.read())


def _cache_path(case_id: str, messages: list[dict]) -> Path:
    digest = hashlib.sha1(
        json.dumps({"m": MODEL, "msgs": messages}, sort_keys=True).encode()
    ).hexdigest()[:16]
    return CACHE_DIR / f"{case_id}.{digest}.json"


_JSON_BLOCK = re.compile(r"```(?:json)?\s*(.*?)```", re.S)


def extract_json(text: str) -> object:
    if not text:
        raise ValueError("empty response")
    fenced = _JSON_BLOCK.search(text)
    if fenced:
        text = fenced.group(1)
    text = text.strip()
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        pass
    start = text.find("{")
    if start >= 0:
        depth, in_str, esc = 0, False, False
        for i in range(start, len(text)):
            ch = text[i]
            if in_str:
                if esc:
                    esc = False
                elif ch == "\\":
                    esc = True
                elif ch == '"':
                    in_str = False
                continue
            if ch == '"':
                in_str = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return json.loads(text[start : i + 1])
    raise ValueError(f"no JSON in response: {text[:200]!r}")


def ask(case_id: str, messages: list[dict], *, refresh: bool = False) -> dict:
    """One call per case, cached on disk by prompt hash."""
    path = _cache_path(case_id, messages)
    if path.exists() and not refresh:
        cached = json.loads(path.read_text())
        cached["cached"] = True
        return cached
    errors = []
    for attempt in range(3):
        try:
            response = _post(messages, temperature=0.2, max_tokens=8000)
            content = (response["choices"][0]["message"].get("content") or "").strip()
            parsed = extract_json(content)
            if isinstance(parsed, list):  # model returned a bare action list
                parsed = {"verdict": "fix", "expected_actions": parsed, "why": "bare list"}
            result = {"case_id": case_id, "parsed": parsed, "raw": content, "cached": False}
            CACHE_DIR.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(result))
            return result
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", "replace")[:200]
            errors.append(f"HTTP {exc.code}: {detail}")
            if exc.code in (400, 401, 403, 404, 422):
                break
        except Exception as exc:  # noqa: BLE001 - network flake or bad JSON, retry
            errors.append(f"{type(exc).__name__}: {exc}")
        time.sleep(min(2 ** attempt, 8) + random.random())
    raise RuntimeError(f"{case_id}: {errors}")


# --------------------------------------------------------------------------- #
# Validation
# --------------------------------------------------------------------------- #
def relaxed_schema() -> dict:
    """schema.json plus the shared contract's per-action ``optional_args``."""
    schema = json.loads(SCHEMA.read_text())
    action = schema["$defs"]["action"]
    action.setdefault("properties", {})["optional_args"] = {
        "type": "array",
        "items": {"type": "string"},
        "description": "Arguments the recording never states; excluded from scoring.",
    }
    return schema


def normalise_action(action: dict) -> tuple[dict, list[str]]:
    """Move ``optional_args`` out of arguments, drop unknown argument keys."""
    problems: list[str] = []
    out = copy.deepcopy(action)
    args = out.get("arguments")
    if not isinstance(args, dict):
        return out, ["arguments is not an object"]
    if "optional_args" in args:
        out["optional_args"] = args.pop("optional_args")
    atype = out.get("type")
    if atype in spec.ACTION_SPEC:
        known = set(spec.ACTION_SPEC[atype]["types"])
        for key in list(args):
            if key not in known:
                problems.append(f"unknown argument {key!r} on {atype}")
                args.pop(key)
        for key in spec.ACTION_SPEC[atype]["required"]:
            if args.get(key) in (None, "", []):
                problems.append(f"{atype} missing required {key!r}")
        for key in list(out.get("optional_args") or []):
            if key not in known:
                problems.append(f"optional_args names unknown field {key!r} on {atype}")
    if atype == "alarm_timer" and "datetime" in args:
        moment = spec.parse_iso(args["datetime"])
        if moment is None:
            problems.append("alarm_timer datetime is not ISO")
        else:
            if args.get("hour") != moment.hour or args.get("minute") != moment.minute:
                args["hour"], args["minute"] = moment.hour, moment.minute
    for field in spec.ACTION_SPEC.get(atype, {}).get("datetime", []):
        if field in args and spec.parse_iso(args[field]) is None:
            problems.append(f"{atype}.{field} is not ISO: {args[field]!r}")
    return out, problems


def validate_actions(actions: list[dict]) -> list[str]:
    """jsonschema + actions_spec validation; returns human-readable problems."""
    from jsonschema import Draft202012Validator

    schema = relaxed_schema()
    # ``$defs`` only: the root schema describes a whole case, not an action.
    action_schema = {"$defs": schema["$defs"], "$ref": "#/$defs/action"}
    sub = Draft202012Validator(action_schema)
    problems: list[str] = []
    if not isinstance(actions, list) or not actions:
        return ["expected_actions is empty"]
    for i, action in enumerate(actions):
        errs = sorted(sub.iter_errors(action), key=lambda e: e.path)
        problems += [f"action[{i}] schema: {e.message}" for e in errs]
        problems += [f"action[{i}] spec: {p}" for p in spec.validate_action(action)]
        if action.get("type") == "summarize" and "key_points" in (action.get("arguments") or {}):
            kp = action["arguments"]["key_points"]
            if not isinstance(kp, list) or len(kp) > 8:
                problems.append(f"action[{i}] key_points must be a list of <=8 items")
    return problems


def _inherit_evidence(case: dict, fixed: list[dict]) -> None:
    """Fill in evidence the model omitted, matching by (type, nth-of-that-type).

    ``score.reanchor_case`` re-resolves an override's datetimes through
    ``evidence.date_phrase``; losing the phrase would silently fall back to a
    whole-day shift and mis-score ``--anchor-date`` runs.
    """
    originals = case["expected"]["actions"]
    seen: dict[str, int] = {}
    for action in fixed:
        atype = action.get("type")
        nth = seen.get(atype, 0)
        seen[atype] = nth + 1
        match = None
        for candidate in originals:
            if candidate.get("type") != atype:
                continue
            if nth == 0:
                match = candidate
                break
            nth -= 1
        evidence = action.get("evidence")
        if not isinstance(evidence, dict) or not evidence.get("utterance"):
            if match and isinstance(match.get("evidence"), dict):
                action["evidence"] = copy.deepcopy(match["evidence"])
            elif evidence is None:
                action.pop("evidence", None)
        if match and "optional_args" not in action and match.get("optional_args"):
            action["optional_args"] = list(match["optional_args"])


def apply_result(case: dict, parsed: dict) -> tuple[dict, list[str]]:
    """Turn one model reply into an override entry, collecting problems."""
    problems: list[str] = []
    verdict = parsed.get("verdict")
    if verdict not in ("keep", "fix", "drop"):
        return {}, [f"bad verdict {verdict!r}"]
    actions_in = parsed.get("expected_actions")
    if verdict == "keep":
        if actions_in:
            problems.append("keep carried expected_actions; ignored")
        return {"verdict": "keep", "why": str(parsed.get("why") or "")[:400]}, problems
    if verdict == "drop":
        return {"verdict": "drop", "why": str(parsed.get("why") or "")[:400]}, problems
    if not isinstance(actions_in, list):
        return {}, ["fix without an expected_actions list"]
    fixed = []
    for action in actions_in:
        clean, sub = normalise_action(action)
        problems += sub
        fixed.append(clean)
    # summarise is the always-on pipeline output: keep the case's own key points.
    # Audio cases have no summarize (their ground truth is the splice labels), so the
    # restore only applies when the case actually carried one.
    original_summary = next(
        (a for a in case["expected"]["actions"] if a.get("type") == "summarize"), None
    )
    have_summary = any(a.get("type") == "summarize" for a in fixed)
    if original_summary and not have_summary:
        problems.append("fix dropped the summarize action; restored from cases.jsonl")
        fixed.insert(0, copy.deepcopy(original_summary))
    elif original_summary:
        for action in fixed:
            if action.get("type") == "summarize":
                action["arguments"] = copy.deepcopy(original_summary["arguments"])
    else:
        for action in fixed:
            if action.get("type") == "summarize":
                problems.append("summarize invented for an audio case; removed")
        fixed = [a for a in fixed if a.get("type") != "summarize"]
    _inherit_evidence(case, fixed)
    problems += validate_actions(fixed)
    return {
        "verdict": "fix",
        "expected_actions": fixed,
        "why": str(parsed.get("why") or "")[:400],
    }, problems


# --------------------------------------------------------------------------- #
# Main
# --------------------------------------------------------------------------- #
def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--ids", help="comma-separated case ids to adjudicate")
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--dry-run", action="store_true", help="print prompts, call nothing")
    ap.add_argument("--refresh", action="store_true", help="ignore the disk cache")
    ap.add_argument("--validate-only", action="store_true", help="re-validate cached replies")
    ap.add_argument("--merge", action="store_true", help="update --out in place instead of rewriting")
    ap.add_argument("--out", default=str(OVERRIDES))
    args = ap.parse_args()

    cases = {c["id"]: c for c in load_jsonl(CASES)}
    flagged = {c["id"]: c for c in load_jsonl(FLAGGED)}
    ids = args.ids.split(",") if args.ids else select_ids()
    missing = [i for i in ids if i not in cases]
    if missing:
        raise SystemExit(f"unknown case ids: {missing}")

    if args.dry_run:
        for cid in ids[:2]:
            print(f"===== {cid} =====")
            print("\n".join(m["content"] for m in build_messages(cases[cid], flagged.get(cid, {}))))
        print(f"[dry-run] {len(ids)} cases: {ids}")
        return 0

    jobs = {cid: build_messages(cases[cid], flagged.get(cid, {})) for cid in ids}
    if args.validate_only:
        replies = {}
        for cid in ids:
            path = _cache_path(cid, jobs[cid])
            if not path.exists():
                print(f"  no cache for {cid}", file=sys.stderr)
                continue
            replies[cid] = json.loads(path.read_text())["parsed"]
    else:
        replies = {}
        with ThreadPoolExecutor(max_workers=args.workers) as pool:
            futures = {
                pool.submit(ask, cid, jobs[cid], refresh=args.refresh): cid for cid in ids
            }
            for future, cid in futures.items():
                try:
                    replies[cid] = future.result()["parsed"]
                    print(f"  ok {cid}", file=sys.stderr)
                except Exception as exc:  # noqa: BLE001
                    print(f"  FAIL {cid}: {exc}", file=sys.stderr)

    overrides: dict[str, dict] = {}
    problems: dict[str, list[str]] = {}
    for cid in ids:
        if cid not in replies:
            problems.setdefault(cid, []).append("no reply")
            continue
        entry, sub = apply_result(cases[cid], replies[cid])
        if entry:
            overrides[cid] = entry
        if sub:
            problems[cid] = sub

    out_path = Path(args.out)
    if args.merge and out_path.exists():
        merged = json.loads(out_path.read_text())
        merged.update(overrides)
        overrides = merged

    out_path.write_text(json.dumps(overrides, indent=1, ensure_ascii=False) + "\n")

    counts = {"keep": 0, "fix": 0, "drop": 0}
    for entry in overrides.values():
        counts[entry["verdict"]] += 1
    print(f"wrote {out_path}: {len(overrides)} overrides {counts}")
    if problems:
        print(f"validation problems on {len(problems)} cases:")
        for cid, items in problems.items():
            print(f"  {cid}: {items[:4]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
