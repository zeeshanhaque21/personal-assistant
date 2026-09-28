#!/usr/bin/env python3
"""Scores an on-device or remote LLM-actions run against bench/llm/snippets.json.

Reads the JSON written by the debug probe (`externalFilesDir("llm")/<tag>.json`, pulled to
`bench/llm/results/<tag>.json`) or by `remote_baseline.py`, and reports four things per snippet:

* **json** - exactly one `run_intent` call and its `parameters` argument parses as a JSON object.
* **intent** - the intent name matches the expected action (or, for the `none` case, no call at all).
* **time** - every absolute date/time the snippet implies is right: calendar `begin_time`/`end_time`
  compared as instants, alarm `hour`/`minutes`, and for SMS the resolved time appearing in the body.
* **grounded** - no relative phrase ("tomorrow", "next Tuesday") survived into the emitted parameters.

Usage:
    python3 bench/llm/score.py bench/llm/results/<tag>.json [more.json ...]
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

HERE = Path(__file__).resolve().parent
SNIPPETS = HERE / "snippets.json"

#: Parameter names that hold drafted prose. Relative phrases there are normal English ("send a plumber this
#: week"), not an unresolved date, so `grounded` only looks at the structured time fields.
BODY_KEYS = frozenset({"extra_text", "text", "description", "message", "extra_subject", "title"})

#: Phrases that mean the model echoed the user's words instead of resolving them.
RELATIVE = re.compile(
    r"\b(tomorrow|today|tonight|this (morning|afternoon|evening|week|friday|monday|tuesday|wednesday"
    r"|thursday|saturday|sunday)|next (week|month|monday|tuesday|wednesday|thursday|friday|saturday"
    r"|sunday)|in an? (hour|minute|min|week|day)|later|now)\b",
    re.IGNORECASE,
)


def parse_dt(value: object) -> datetime | None:
    """Parse the absolute date/time shapes a model plausibly emits."""
    if not isinstance(value, str):
        return None
    text = value.strip().replace("T", " ")
    text = re.sub(r"(Z|[+-]\d{2}:?\d{2})$", "", text).strip()
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d", "%m/%d/%Y %H:%M", "%m/%d/%Y"):
        try:
            return datetime.strptime(text, fmt)
        except ValueError:
            continue
    return None


def expected_instant(now: datetime, spec: dict) -> datetime:
    """Turn a snippet's `{"day": 1, "time": "09:00"}` / `{"weekday": "Tuesday"}` into an instant."""
    hh, mm = (int(x) for x in str(spec.get("time", "00:00")).split(":"))
    if "day" in spec:
        day = (now + timedelta(days=int(spec["day"]))).date()
    else:
        target = spec["weekday"]
        days = [i for i in range(0, 8) if (now + timedelta(days=i)).strftime("%A") == target]
        # "next Tuesday" / "this Friday" both mean the coming one; only a same-weekday-today match is
        # ambiguous, and no snippet relies on it.
        day = (now + timedelta(days=days[0])).date()
    return datetime(day.year, day.month, day.day, hh, mm, tzinfo=now.tzinfo)


def normalize_calls(row: dict) -> list[dict]:
    """Flatten the device and remote tool-call shapes into `{intent, parameters_text, parameters}`."""
    out = []
    for call in row.get("toolCalls") or []:
        args = call.get("arguments")
        if isinstance(args, str):
            try:
                args = json.loads(args)
            except json.JSONDecodeError:
                args = {}
        if not isinstance(args, dict):
            args = {}
        params_text = args.get("parameters")
        params = None
        if isinstance(params_text, str):
            try:
                params = json.loads(params_text)
            except json.JSONDecodeError:
                params = None
        elif isinstance(params_text, dict):
            params = params_text
        out.append(
            {
                "name": call.get("name"),
                "intent": args.get("intent"),
                "parameters_text": params_text if isinstance(params_text, str) else json.dumps(params_text),
                "parameters": params if isinstance(params, dict) else None,
            }
        )
    return out


def score_row(row: dict, snippet: dict, now: datetime) -> dict:
    expect = snippet.get("expect") or {}
    calls = normalize_calls(row)
    out: dict = {"id": snippet["id"], "category": snippet.get("category"), "calls": len(calls)}

    if expect.get("intent") is None:
        out["json"] = not calls
        out["intent"] = not calls
        out["time"] = None
        out["grounded"] = not calls
        out["detail"] = (row.get("text") or "").strip()[:160]
        return out

    out["json"] = len(calls) == 1 and calls[0]["name"] == "run_intent" and calls[0]["parameters"] is not None
    call = calls[0] if calls else {}
    params = call.get("parameters") or {}
    out["intent"] = call.get("intent") == expect["intent"]
    out["detail"] = json.dumps(params, sort_keys=True)[:200]

    blob = json.dumps({k: v for k, v in params.items() if k not in BODY_KEYS}).lower()
    out["grounded"] = not RELATIVE.search(blob)

    time_ok: bool | None = None
    if "begin" in expect:
        begin = parse_dt(params.get("begin_time"))
        end = parse_dt(params.get("end_time"))
        want_begin = expected_instant(now, expect["begin"])
        want_end = expected_instant(now, expect["end"])
        time_ok = bool(
            begin
            and end
            and begin.replace(tzinfo=None) == want_begin.replace(tzinfo=None)
            and end.replace(tzinfo=None) == want_end.replace(tzinfo=None)
        )
        out["want"] = f"{want_begin:%Y-%m-%d %H:%M} -> {want_end:%Y-%m-%d %H:%M}"
        out["got"] = f"{params.get('begin_time')} -> {params.get('end_time')}"
    elif "hour" in expect:
        # The run_intent schema types every parameter as a string ("06"); the device parses with toIntOrNull().
        def as_int(v):
            try:
                return int(str(v).strip())
            except (TypeError, ValueError):
                return None
        time_ok = as_int(params.get("hour")) == expect["hour"] and as_int(params.get("minutes")) == expect["minutes"]
        out["want"] = f"{expect['hour']:02d}:{expect['minutes']:02d}"
        out["got"] = f"{params.get('hour')}:{params.get('minutes')}"
    elif "body_time" in expect:
        want = expected_instant(now, expect["body_time"])
        forms = {
            want.strftime("%H:%M"),
            want.strftime("%H.%M"),
            want.strftime("%I:%M").lstrip("0"),
            want.strftime("%I:%M %p").lstrip("0").lower(),
            want.strftime("%I %p").lstrip("0").lower(),
            want.strftime("%I%p").lstrip("0").lower(),
        }
        body = re.sub(r"\s+", " ", str(params.get("text", ""))).lower()
        time_ok = any(f in body for f in forms)
        out["want"] = f"a body containing {sorted(forms)}"
        out["got"] = body[:120]
    out["time"] = time_ok

    keys = set(params)
    allowed = {
        "send_email": {"extra_email", "extra_subject", "extra_text"},
        "send_sms": {"phone_number", "text"},
        "create_calendar_event": {"title", "description", "begin_time", "end_time"},
        "set_alarm": {"hour", "minutes", "message"},
    }.get(expect["intent"])
    if allowed is not None:
        out["keys"] = not (keys - allowed)

    # `body_contains`/`title_contains` are what make an intent match mean something: a `send_email` with an
    # empty body satisfies the intent check while being useless to the user. The device puts the drafted text
    # in `extra_text`/`text` and the calendar subject in `title`; an alarm carries its label in `message`.
    wants = expect.get("body_contains")
    if wants:
        # `extra_subject` counts: "Send Rachel an email about the invoice" legitimately carries "invoice" in
        # the subject with a short body, so requiring the word in `extra_text` alone would fail a good draft.
        body = " ".join(
            str(params.get(k, "")) for k in ("extra_text", "text", "description", "message", "extra_subject")
        ).lower()
        out["body"] = all(w.lower() in body for w in wants)
        out["want_body"] = wants
        out["got_body"] = body.strip()[:120]
    title_wants = expect.get("title_contains")
    if title_wants:
        title = str(params.get("title", "")).lower()
        out["title"] = all(w.lower() in title for w in title_wants)
        out["want_title"] = title_wants
        out["got_title"] = title.strip()[:120]
    return out


def score_file(path: Path, snippets: dict[str, dict]) -> dict:
    data = json.loads(path.read_text())
    now_ms = data.get("nowMillis") or 0
    tz = data.get("timezone") or "UTC"
    try:
        zone = ZoneInfo(tz)
    except Exception:  # noqa: BLE001 - an odd zone id must not kill scoring
        zone = ZoneInfo("UTC")
    now = datetime.fromtimestamp(now_ms / 1000, tz=zone)
    rows = {r["id"]: r for r in data.get("snippets") or []}
    if not rows and data.get("prefill"):
        # A prefill-only run (`--ez skipSnippets true`) carries no snippet rows by design; reporting every
        # snippet as MISSING would be noise, so the report just carries the prefill rows.
        return {
            "file": str(path),
            "tag": data.get("tag") or path.stem,
            "model": data.get("model"),
            "backend": data.get("backendRequested") or data.get("backend") or "remote",
            "now": now.isoformat(),
            "device": data.get("device"),
            "initMs": data.get("initMs"),
            "peakRssKb": data.get("peakRssKb"),
            "prefill": data.get("prefill"),
            "rows": [],
            "prefill_only": True,
        }
    results = []
    for sid, snippet in snippets.items():
        row = rows.get(sid)
        if row is None:
            results.append({"id": sid, "missing": True})
            continue
        scored = score_row(row, snippet, now)
        scored["error"] = row.get("error")
        results.append(scored)
    return {
        "file": str(path),
        "tag": data.get("tag") or path.stem,
        "model": data.get("model"),
        "backend": data.get("backendRequested") or data.get("backend") or "remote",
        "now": now.isoformat(),
        "device": data.get("device"),
        "initMs": data.get("initMs"),
        "peakRssKb": data.get("peakRssKb"),
        "prefill": data.get("prefill"),
        "rows": results,
    }


def summarize(rep: dict) -> dict:
    rows = [r for r in rep["rows"] if not r.get("missing")]
    applicable = [r for r in rows if r.get("intent") is not None]
    json_ok = sum(1 for r in applicable if r.get("json"))
    intent_ok = sum(1 for r in applicable if r.get("intent"))
    time_rows = [r for r in rows if r.get("time") is not None]
    time_ok = sum(1 for r in time_rows if r.get("time"))
    ground_ok = sum(1 for r in applicable if r.get("grounded"))
    keys_rows = [r for r in rows if "keys" in r]
    body_rows = [r for r in rows if "body" in r]
    title_rows = [r for r in rows if "title" in r]
    return {
        "n": len(rows),
        "n_action": len(applicable),
        "json_valid": json_ok,
        "intent_correct": intent_ok,
        "time_correct": time_ok,
        "n_time": len(time_rows),
        "grounded": ground_ok,
        "keys_exact": sum(1 for r in keys_rows if r["keys"]),
        "n_keys": len(keys_rows),
        "body_ok": sum(1 for r in body_rows if r["body"]),
        "n_body": len(body_rows),
        "title_ok": sum(1 for r in title_rows if r["title"]),
        "n_title": len(title_rows),
        "errors": sum(1 for r in rows if r.get("error")),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="+")
    ap.add_argument("--json-out", default=None)
    args = ap.parse_args()

    snippets = {s["id"]: s for s in json.loads(SNIPPETS.read_text())["snippets"]}
    reports = []
    for f in args.files:
        path = Path(f)
        rep = score_file(path, snippets)
        rep["summary"] = summarize(rep)
        reports.append(rep)
        s = rep["summary"]
        print(f"\n=== {rep['tag']}  model={rep['model']} backend={rep['backend']}")
        if rep.get("initMs"):
            print(f"    initMs={rep['initMs']} peakRssKb={rep['peakRssKb']}")
        print(f"    {'id':10} {'json':5} {'intent':6} {'time':5} {'ground':6} {'keys':5} {'body':5} {'title':6}  detail")
        for r in rep["rows"]:
            if r.get("missing"):
                print(f"    {r['id']:10} MISSING")
                continue
            def flag(v):
                return "-" if v is None else ("ok" if v else "FAIL")
            print(
                f"    {r['id']:10} {flag(r.get('json')):5} {flag(r.get('intent')):6} "
                f"{flag(r.get('time')):5} {flag(r.get('grounded')):6} {flag(r.get('keys')):5} "
                f"{flag(r.get('body')):5} {flag(r.get('title')):6}  "
                f"{(r.get('detail') or '')[:70]}"
            )
            if r.get("time") is False:
                print(f"        want {r.get('want')}\n        got  {r.get('got')}")
            if r.get("body") is False:
                print(f"        want body containing {r.get('want_body')}\n        got  {r.get('got_body')}")
            if r.get("title") is False:
                print(f"        want title containing {r.get('want_title')}\n        got  {r.get('got_title')}")
        print(
            f"    -> json {s['json_valid']}/{s['n_action']}  intent {s['intent_correct']}/{s['n_action']}  "
            f"time {s['time_correct']}/{s['n_time']}  grounded {s['grounded']}/{s['n_action']}  "
            f"keys {s['keys_exact']}/{s['n_keys']}  body {s['body_ok']}/{s['n_body']}  "
            f"title {s['title_ok']}/{s['n_title']}  errors {s['errors']}/{s['n']}"
        )
        if rep.get("prefill"):
            for p in rep["prefill"]:
                print(
                    f"    prefill target={p.get('targetTokens')} actual={p.get('prefillTokens')} "
                    f"{p.get('prefillTokPerSec')} tok/s ttft={p.get('ttftMs')}ms decode={p.get('decodeTokPerSec')} tok/s"
                )

    if args.json_out:
        out_path = Path(args.json_out)
        if out_path in {Path(f).resolve() for f in args.files}:
            # Scoring writes a derived report over the input, which would destroy the raw rows the report was
            # derived from (this happened once: the remote baseline's raw tool calls were lost). Keep the raw
            # file and put the report next to it as `<tag>.scored.json`.
            out_path = out_path.with_suffix(".scored.json")
        out_path.write_text(json.dumps(reports, indent=2) + "\n")
        print(f"\nwrote {out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
