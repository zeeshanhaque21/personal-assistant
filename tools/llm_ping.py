#!/usr/bin/env python3
"""Probe the configured remote LLM endpoint: reachability, then a tiny completion.

The phone's SUGGEST stage hangs on this endpoint, so this separates "cannot reach it"
from "reaches it but the model is slow". Prints only status and timing, never the key.

    tools/llm_ping.py
"""
import json
import os
import ssl
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("LLM_BASE", "https://moonscapenas.time-mora.ts.net/v1")
MODEL = os.environ.get("LLM_MODEL", "llamacpp/qwen38-flash-next-iq3xxs")
KEY = os.environ.get("LLM_KEY", "")
TIMEOUT = float(os.environ.get("LLM_TIMEOUT", "45"))


def call(path, payload=None, timeout=TIMEOUT):
    url = BASE + path
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET")
    req.add_header("Content-Type", "application/json")
    if KEY:
        req.add_header("Authorization", "Bearer " + KEY)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ssl.create_default_context()) as r:
            body = r.read().decode("utf-8", "replace")
            return r.status, time.time() - t0, body
    except urllib.error.HTTPError as e:
        return e.code, time.time() - t0, e.read().decode("utf-8", "replace")[:300]
    except Exception as e:
        return None, time.time() - t0, f"{type(e).__name__}: {e}"


print(f"endpoint {BASE}  model {MODEL}  key {'present' if KEY else 'MISSING'}")
status, took, body = call("/models", timeout=min(TIMEOUT, 20))
print(f"/models      -> {status} in {took:.1f}s")
if status == 200:
    try:
        ids = [m.get("id") for m in json.loads(body).get("data", [])]
        print(f"  {len(ids)} models; requested one present: {MODEL in ids}")
    except Exception:
        print("  (unparseable body)")

status, took, body = call(
    "/chat/completions",
    {
        "model": MODEL,
        "stream": False,
        "max_tokens": 16,
        "messages": [{"role": "user", "content": "say ok"}],
    },
)
print(f"/chat/completions -> {status} in {took:.1f}s")
print("  " + (body[:300] if body else "<empty>"))
sys.exit(0 if status == 200 else 1)
