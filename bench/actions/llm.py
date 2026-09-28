#!/usr/bin/env python3
"""Thin OmniRoute client for bench/actions: chat, JSON mode and tool calls.

Routes (verified 2026-09-27 against https://moonscapenas.time-mora.ts.net/v1):

* generator ``wbuddy/deepseek-v4.1-flash`` - **streaming only**; a non-stream
  request returns ``non_stream_not_supported``. The client therefore always
  streams and re-assembles.
* verifier ``aihubmix/mimo-v2.6-flash`` - non-stream.
* fallbacks ``cc/claude-sonnet-5``, then ``cx/gpt-6-luna``. ``cx/gpt-6-luna`` is
  *not* in the live catalog (404 ``model_not_found``); it stays in the chain so the
  intended order is preserved if the provider is re-enabled.

Auth: ``OMNIROUTE_API_KEY`` or ``OPENAI_API_KEY``.
"""
from __future__ import annotations

import json
import os
import random
import re
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

BASE = os.environ.get("OPENAI_BASE_URL", "https://moonscapenas.time-mora.ts.net/v1").rstrip("/")
ROUTES = {
    "generator": ["wbuddy/deepseek-v4.1-flash"],
    "verifier": ["aihubmix/mimo-v2.6-flash", "cc/claude-sonnet-5", "cx/gpt-6-luna"],
}
CACHE_DIR = Path(__file__).resolve().parent / "data" / "llm_cache"

#: Routes that only serve ``stream=true``.
STREAM_ONLY = {"wbuddy/deepseek-v4.1-flash"}


def api_key() -> str:
    key = os.environ.get("OMNIROUTE_API_KEY") or os.environ.get("OPENAI_API_KEY")
    if not key:
        raise SystemExit("set OMNIROUTE_API_KEY or OPENAI_API_KEY")
    return key


class RouteError(RuntimeError):
    """All routes for a role failed; carries the per-route errors."""

    def __init__(self, role: str, errors: dict[str, str]):
        super().__init__(f"{role}: all routes failed: {errors}")
        self.role = role
        self.errors = errors


def _cache_key(role: str, model: str, messages: list[dict], extra: dict) -> str:
    import hashlib

    blob = json.dumps({"r": role, "m": model, "msgs": messages, "x": extra}, sort_keys=True)
    return hashlib.sha1(blob.encode()).hexdigest()


def _post(model: str, messages: list[dict], **kwargs) -> dict:
    body = {"model": model, "messages": messages, **kwargs}
    if model in STREAM_ONLY:
        body["stream"] = True
    req = urllib.request.Request(
        f"{BASE}/chat/completions",
        data=json.dumps(body).encode(),
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {api_key()}",
            "Accept": "text/event-stream" if body.get("stream") else "application/json",
        },
    )
    with urllib.request.urlopen(req, timeout=kwargs.pop("_timeout", 900)) as resp:
        if not body.get("stream"):
            return json.loads(resp.read())
        chunks: list[dict] = []
        content: list[str] = []
        calls: dict[int, dict] = {}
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
            chunks.append(chunk)
            for choice in chunk.get("choices") or []:
                delta = choice.get("delta") or {}
                if delta.get("content"):
                    content.append(delta["content"])
                for call in delta.get("tool_calls") or []:
                    slot = calls.setdefault(
                        call.get("index", 0),
                        {"id": "", "type": "function", "function": {"name": "", "arguments": ""}},
                    )
                    if call.get("id"):
                        slot["id"] = call["id"]
                    fn = call.get("function") or {}
                    if fn.get("name"):
                        slot["function"]["name"] += fn["name"]
                    if fn.get("arguments"):
                        slot["function"]["arguments"] += fn["arguments"]
    message: dict = {"role": "assistant", "content": "".join(content) or None}
    if calls:
        message["tool_calls"] = [calls[k] for k in sorted(calls)]
    last = chunks[-1] if chunks else {}
    usage = last.get("usage") or {}
    return {
        "id": last.get("id") or (chunks[0].get("id") if chunks else None),
        "model": last.get("model") or model,
        "choices": [{"message": message, "finish_reason": (last.get("choices") or [{}])[0].get("finish_reason")}],
        "usage": usage,
    }


def complete(
    role: str,
    messages: list[dict],
    *,
    tools: list[dict] | None = None,
    json_mode: bool = False,
    temperature: float = 0.4,
    max_tokens: int = 4096,
    attempts: int = 3,
    use_cache: bool = True,
    cache_tag: str | None = None,
) -> dict:
    """Call the first working route for ``role``; return the raw response + route used.

    Responses are cached on disk by request hash so re-runs are free.
    """
    extra: dict = {}
    if tools:
        extra["tools"] = tools
        extra["tool_choice"] = "auto"
    if json_mode:
        extra["response_format"] = {"type": "json_object"}
    extra["temperature"] = temperature
    extra["max_tokens"] = max_tokens
    key = _cache_key(role, ",".join(ROUTES[role]), messages, {**extra, "tag": cache_tag})
    cache_path = CACHE_DIR / f"{key}.json"
    if use_cache and cache_path.exists():
        cached = json.loads(cache_path.read_text())
        cached["cached"] = True
        return cached

    errors: dict[str, str] = {}
    for model in ROUTES[role]:
        for attempt in range(attempts):
            try:
                response = _post(model, messages, **extra)
                response["route"] = model
                response["cached"] = False
                if use_cache:
                    CACHE_DIR.mkdir(parents=True, exist_ok=True)
                    cache_path.write_text(json.dumps(response))
                return response
            except urllib.error.HTTPError as exc:
                detail = exc.read().decode("utf-8", "replace")[:300]
                errors[model] = f"HTTP {exc.code}: {detail}"
                if exc.code in (400, 401, 403, 404, 422):
                    break
            except Exception as exc:  # noqa: BLE001 - network flake, retry
                errors[model] = f"{type(exc).__name__}: {exc}"
            time.sleep(min(2 ** attempt, 8) + random.random())
    raise RouteError(role, errors)


def content_of(response: dict) -> str:
    return (response["choices"][0]["message"].get("content") or "").strip()


def tool_calls_of(response: dict) -> list[dict]:
    return response["choices"][0]["message"].get("tool_calls") or []


_JSON_BLOCK = re.compile(r"```(?:json)?\s*(.*?)```", re.S)


def extract_json(text: str) -> object:
    """Parse the first JSON object/array in ``text``, tolerating prose and fences."""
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
    for opener, closer in (("{", "}"), ("[", "]")):
        start = text.find(opener)
        if start < 0:
            continue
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
            elif ch == opener:
                depth += 1
            elif ch == closer:
                depth -= 1
                if depth == 0:
                    try:
                        return json.loads(text[start : i + 1])
                    except json.JSONDecodeError:
                        break
    raise ValueError(f"no JSON found in response: {text[:200]!r}")


def complete_json(role: str, messages: list[dict], **kwargs) -> tuple[object, dict]:
    """``complete`` + ``extract_json``; retries once with a repair instruction."""
    response = complete(role, messages, **kwargs)
    try:
        return extract_json(content_of(response)), response
    except ValueError:
        repair = messages + [
            {"role": "assistant", "content": content_of(response)[:2000]},
            {"role": "user", "content": "That was not valid JSON. Reply with the JSON value only."},
        ]
        response = complete(role, repair, use_cache=False, **{k: v for k, v in kwargs.items() if k != "cache_tag"})
        return extract_json(content_of(response)), response


def map_concurrent(fn, items: list, workers: int = 8, label: str = "items") -> list:
    """Run ``fn`` over ``items`` with ``workers`` threads, preserving order."""
    results: list = [None] * len(items)
    done = 0
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = {pool.submit(fn, item): i for i, item in enumerate(items)}
        for future in futures:
            pass
        for future, i in futures.items():
            results[i] = future.result()
            done += 1
            if done % 10 == 0 or done == len(items):
                print(f"  {label}: {done}/{len(items)}", flush=True)
    return results
