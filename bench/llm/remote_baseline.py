#!/usr/bin/env python3
"""Remote baseline for the P0 LLM-actions spike.

Runs the same 10 transcripts and the same `run_intent(intent, parameters)` tool shape that the
on-device bench uses (`bench/llm/snippets.json`, `core/.../llm/DeviceActionTool.kt`) against the
OmniRoute provider's OpenAI-compatible ``tools`` API, so the on-device model can be compared with a
cloud model on identical inputs.

The system prompt is rendered from the same source of truth as the device: the skill text lives in
``core/src/main/assets/skills/run_intent/SKILL.md`` and its placeholders are substituted here with the
same values the Kotlin ``ActionSkill.render`` uses. Any drift shows up as a scorer failure, not as a
silently different prompt.

Usage:
    python3 bench/llm/remote_baseline.py                 # default route
    python3 bench/llm/remote_baseline.py --model X --tag x
"""
from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

REPO = Path(__file__).resolve().parents[2]
SKILL = REPO / "app/android/core/src/main/assets/skills/run_intent/SKILL.md"
SNIPPETS = Path(__file__).resolve().parent / "snippets.json"
OUT_DIR = Path(__file__).resolve().parent / "results"

DEFAULT_MODEL = "llamacpp/qwen38-flash-next-iq3xxs"
BASE = os.environ.get("OPENAI_BASE_URL", "https://moonscapenas.time-mora.ts.net/v1").rstrip("/")

#: Retries per snippet against the gateway's cold-route 504s (see `main`).
RETRIES = 4
RETRY_BACKOFF_S = 5

#: Actions the device exposes, in the order ``DeviceAction`` declares them.
ACTIONS: list[tuple[str, str]] = [
    ("send_email", "extra_email, extra_subject, extra_text"),
    ("send_sms", "phone_number, text"),
    ("create_calendar_event", "title, description, begin_time, end_time, location"),
    ("read_calendar_events", "date"),
    ("get_current_date_and_time", "none"),
    ("schedule_notification", "title, description, begin_time"),
    ("add_contact", "name, phone_number, email"),
    ("set_alarm", "hour, minutes, message"),
    ("show_map", "query"),
    ("share_text", "text"),
]

TOOL = {
    "type": "function",
    "function": {
        "name": "run_intent",
        "description": "Run an Android intent. It is used to interact with the app to perform certain actions.",
        "parameters": {
            "type": "object",
            "properties": {
                "intent": {"type": "string", "description": "The intent to run."},
                "parameters": {
                    "type": "string",
                    "description": "A JSON string containing the parameter values required for the intent.",
                },
            },
            "required": ["intent", "parameters"],
        },
    },
}


def local_zone_id(now: datetime) -> str:
    """IANA zone id, the same string ``TimeZone.getDefault().id`` yields on the device.

    ``now.tzname()`` would give the abbreviation ("PDT") instead, which is not what the device sends.
    """
    localtime = Path("/etc/localtime")
    try:
        if localtime.is_symlink():
            name = os.readlink(localtime).split("zoneinfo/")[-1]
            if name and name != "localtime":
                return name
    except OSError:
        pass
    return now.tzname() or "UTC"


def render_skill(now: datetime) -> str:
    """Render SKILL.md exactly as ``ActionSkill.render`` does on device."""
    text = SKILL.read_text()
    actions = "\n".join(f"- `{a}` parameters: {p}" for a, p in ACTIONS)
    return (
        text.replace("{{DATETIME}}", now.strftime("%Y-%m-%d %H:%M:%S"))
        .replace("{{WEEKDAY}}", now.strftime("%A"))
        .replace("{{TIMEZONE}}", local_zone_id(now))
        .replace("{{ACTIONS}}", actions)
        .replace("{{CALENDAR}}", calendar_table(now))
    )


def calendar_table(now: datetime, days: int = 11) -> str:
    """Same table ``ActionSkill.calendar`` prints: ``- Tuesday 2026-09-29``, today first."""
    return "\n".join(
        f"- {(now.date() + timedelta(days=i)).strftime('%A')} {(now.date() + timedelta(days=i)).isoformat()}"
        for i in range(days)
    )


def _key() -> str:
    key = os.environ.get("OMNIROUTE_API_KEY") or os.environ.get("OPENAI_API_KEY")
    if not key:
        raise SystemExit("set OMNIROUTE_API_KEY or OPENAI_API_KEY")
    return key


def chat(model: str, messages: list[dict], tools: list[dict], timeout: int = 600) -> dict:
    """One chat-completions call, streaming when the route requires it."""
    body: dict = {"model": model, "messages": messages, "tools": tools, "temperature": 0.0, "stream": True}
    req = urllib.request.Request(
        f"{BASE}/chat/completions",
        data=json.dumps(body).encode(),
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {_key()}",
            "Accept": "text/event-stream",
            # Measured: without this header OmniRoute appends its own `memory_search` tool to every request,
            # and the baseline model calls *that* instead of `run_intent` (it answers "Text mom ..." with
            # `{"query":"mom phone number contact"}`, and the response carries a `tool_results` field the
            # gateway executed). That makes the baseline measure the gateway's memory tool, not the model's
            # tool-calling, so the header is mandatory for a comparable score.
            "x-omniroute-no-memory": "true",
        },
    )
    # Streaming is unconditional: measured on this gateway, a non-streamed request to a cold route returns
    # 504 DIRECT_RESPONSE_START_TIMEOUT after 30 s ("direct response did not start within 30000ms") for
    # every snippet, which zeroes the baseline. A streamed response starts immediately and is accumulated
    # below into the same non-streamed message shape.
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        content: list[str] = []
        calls: dict[int, dict] = {}
        last: dict = {}
        for raw in resp:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("data:"):
                continue
            payload = line[5:].strip()
            if payload == "[DONE]":
                break
            try:
                chunk = json.loads(payload)
            except json.JSONDecodeError:
                continue
            last = chunk
            for choice in chunk.get("choices") or []:
                delta = choice.get("delta") or {}
                if delta.get("content"):
                    content.append(delta["content"])
                for call in delta.get("tool_calls") or []:
                    slot = calls.setdefault(
                        call.get("index", 0),
                        {"function": {"name": "", "arguments": ""}},
                    )
                    fn = call.get("function") or {}
                    if fn.get("name"):
                        slot["function"]["name"] += fn["name"]
                    if fn.get("arguments"):
                        slot["function"]["arguments"] += fn["arguments"]
    message: dict = {"role": "assistant", "content": "".join(content) or None}
    if calls:
        message["tool_calls"] = [calls[k] for k in sorted(calls)]
    return {
        "model": last.get("model") or model,
        "choices": [{"message": message}],
        "usage": last.get("usage") or {},
    }


def run_snippet(snippet: dict, system: str, model: str, timeout: int) -> dict:
    """One transcript through the gateway, with the cold-route retry loop.

    Every snippet is independent (its own messages, no shared conversation), so they are safe to run in
    parallel; the route is the bottleneck, not this process.
    """
    row: dict = {"id": snippet["id"], "prompt": snippet["transcript"]}
    started = time.time()
    last_error: str | None = None
    for attempt in range(1, RETRIES + 1):
        try:
            resp = chat(
                model,
                [
                    {"role": "system", "content": system},
                    {"role": "user", "content": snippet["transcript"]},
                ],
                [TOOL],
                timeout=timeout,
            )
            msg = resp["choices"][0]["message"]
            row["wallMs"] = int((time.time() - started) * 1000)
            row["attempts"] = attempt
            row["text"] = msg.get("content") or ""
            row["toolCalls"] = [
                {"name": (c.get("function") or {}).get("name"), "arguments": (c.get("function") or {}).get("arguments")}
                for c in (msg.get("tool_calls") or [])
            ]
            row["usage"] = resp.get("usage") or {}
            print(f"  {row['id']}: calls={len(row['toolCalls'])} {row['wallMs']}ms (attempt {attempt})", flush=True)
            last_error = None
            break
        except urllib.error.HTTPError as e:
            last_error = f"HTTP {e.code}: {e.read()[:300].decode('utf-8', 'replace')}"
            print(f"  {row['id']} attempt {attempt}/{RETRIES} FAILED {last_error}", flush=True)
        except Exception as e:  # noqa: BLE001 - one bad snippet must not kill the run
            last_error = repr(e)
            print(f"  {row['id']} attempt {attempt}/{RETRIES} FAILED {last_error}", flush=True)
        if attempt < RETRIES:
            time.sleep(RETRY_BACKOFF_S * attempt)
    if last_error is not None:
        row["error"] = last_error
        row["attempts"] = RETRIES
    return row


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default=DEFAULT_MODEL)
    ap.add_argument("--tag", default=None)
    ap.add_argument("--timeout", type=int, default=600)
    ap.add_argument("--jobs", type=int, default=10, help="snippets in flight at once")
    args = ap.parse_args()
    tag = args.tag or re.sub(r"[^a-z0-9]+", "-", args.model.lower()).strip("-")

    now = datetime.now().astimezone()
    system = render_skill(now)
    spec = json.loads(SNIPPETS.read_text())
    snippets = spec["snippets"]
    print(f"model={args.model} snippets={len(snippets)} jobs={args.jobs} now={now.isoformat()}", flush=True)

    def envelope(rows: list[dict]) -> dict:
        return {
            "tag": tag,
            "model": args.model,
            "base": BASE,
            "nowMillis": int(now.timestamp() * 1000),
            "now": now.isoformat(),
            "timezone": now.tzname(),
            "systemPrompt": system,
            "snippets": rows,
        }

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / f"remote-{tag}.json"
    # Rows are written as each snippet lands, not once at the end: this route takes ~260 s per snippet, so
    # an interrupted run previously lost every completed row. Order is restored at the end.
    by_id: dict[str, dict] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.jobs) as pool:
        futures = {pool.submit(run_snippet, s, system, args.model, args.timeout): s["id"] for s in snippets}
        for done, future in enumerate(concurrent.futures.as_completed(futures), 1):
            row = future.result()
            by_id[row["id"]] = row
            ordered = [by_id[s["id"]] for s in snippets if s["id"] in by_id]
            out.write_text(json.dumps(envelope(ordered), indent=2) + "\n")
            print(f"  [{done}/{len(snippets)}] wrote {out.name}", flush=True)

    rows = [by_id[s["id"]] for s in snippets]
    out.write_text(json.dumps(envelope(rows), indent=2) + "\n")
    ok = sum(1 for r in rows if not r.get("error"))
    print(f"wrote {out} ({ok}/{len(rows)} snippets answered)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
