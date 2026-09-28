#!/usr/bin/env python3
"""Proves the MiniCPM5-2B template repair against LiteRT-LM's own minijinja environment.

LiteRT-LM renders chat templates with minijinja configured in
`runtime/components/rust/minijinja_template.rs::create_env`: trim_blocks + lstrip_blocks +
keep_trailing_newline, filters `tojson`/`lstrip`/`rstrip`, functions `strftime_now`/`raise_exception`,
test `none`. This script builds the identical environment in Python and renders the model's stock
template against a tool-carrying turn, then the repaired one.

The stock template fails with `too many arguments (in template:6)` because its `tojson` call passes
`ensure_ascii=False`; LiteRT-LM's `tojson` filter takes exactly one argument. Line 6 of the template
is the `tool | tojson(ensure_ascii=False)` call inside the `<tools>` block, which only renders when
`tools` is non-empty - i.e. every tool-use turn, and no plain turn.

Usage: python3 bench/llm/verify_template.py /tmp/llmspike/models/MiniCPM5-2B_int4.litertlm
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

import minijinja

import litertlm_meta

#: `tojson(ensure_ascii=<bool>)` -> `tojson`. Mirrors LlmModelFile.TOJSON_ENSURE_ASCII.
TOJSON_ARG = re.compile(r"""tojson\(\s*ensure_ascii\s*=\s*(?:False|false|true|True)\s*\)""")

TOOLS = [
    {
        "type": "function",
        "function": {
            "name": "run_intent",
            "description": "Perform a phone action.",
            "parameters": {
                "type": "object",
                "properties": {
                    "intent": {"type": "string"},
                    "parameters": {"type": "string"},
                },
                "required": ["intent", "parameters"],
            },
        },
    }
]


def env() -> minijinja.Environment:
    """The exact environment LiteRT-LM builds (see module docstring)."""
    e = minijinja.Environment()
    e.trim_blocks = True
    e.lstrip_blocks = True
    e.keep_trailing_newline = True
    e.add_filter("tojson", lambda v: json.dumps(v, separators=(", ", ": ")))
    e.add_filter("lstrip", lambda s: s.lstrip())
    e.add_filter("rstrip", lambda s: s.rstrip())
    e.add_function("strftime_now", lambda fmt: "2026-09-27 06:00:00")
    e.add_function("raise_exception", lambda msg: (_ for _ in ()).throw(RuntimeError(msg)))
    e.add_test("none", lambda v: v is None)
    return e


def extract_template(path: Path) -> str:
    """The template string, read out of the .litertlm FlatBuffer the same way LlmModelFile does.

    A NUL-delimited scan for the first `{{` would be shorter but wrong: the bytes immediately before the
    template are the protobuf field's length varint and tag, so the scan returns them as part of the
    template and that junk is then prepended to every prompt ahead of the BOS token.
    """
    buf = path.open("rb").read(1024 * 1024)
    section = next(s for s in litertlm_meta.read_sections(buf) if s[0] == litertlm_meta.LLM_METADATA_PROTO)
    proto = buf[section[1]:section[2]]
    for field, wire, payload in litertlm_meta.parse_proto(proto, 0, len(proto)):
        if field == 7 and wire == 2:
            return payload.decode("utf-8")
    raise SystemExit("no jinja_prompt_template in the model header")


def render(template: str, e: minijinja.Environment) -> tuple[bool, str]:
    ctx = {
        "messages": [{"role": "user", "content": "Remind me to call the dentist tomorrow at nine."}],
        "tools": TOOLS,
        "add_generation_prompt": True,
        "bos_token": "<s>",
        "eos_token": "</s>",
        "extra_context": {},
    }
    try:
        return True, e.render_str(template, **ctx)
    except Exception as exc:  # noqa: BLE001 - the failure text is the result
        return False, f"{type(exc).__name__}: {exc}"


def main() -> int:
    model = Path(sys.argv[1] if len(sys.argv) > 1 else "/tmp/llmspike/models/MiniCPM5-2B_int4.litertlm")
    stock = extract_template(model)
    repaired = TOJSON_ARG.sub("tojson", stock)
    print(f"model={model.name} template_bytes={len(stock)} repaired={repaired != stock}")
    print(f"tojson-with-argument occurrences: {len(TOJSON_ARG.findall(stock))}")

    e = env()
    ok, out = render(stock, e)
    print(f"\nSTOCK    tools render: {'OK' if ok else 'FAIL -> ' + out[:120]}")
    ok2, out2 = render(repaired, e)
    print(f"REPAIRED tools render: {'OK' if ok2 else 'FAIL -> ' + out2[:120]}")
    if ok2:
        has_tool = "run_intent" in out2
        has_params = "begin_time" in out2 or "parameters" in out2
        print(f"  tool schema present: {has_tool}; parameters present: {has_params}")
        print(f"  first 200 chars: {out2[:200]!r}")

    # A turn with no tools must render on both, since the failing line is inside `{% if tools %}`.
    ctx = {"messages": [{"role": "user", "content": "hi"}], "tools": [], "add_generation_prompt": True,
           "bos_token": "<s>", "eos_token": "</s>", "extra_context": {}}
    for label, tmpl in (("stock", stock), ("repaired", repaired)):
        try:
            e.render_str(tmpl, **ctx)
            print(f"NO-TOOLS {label}: OK")
        except Exception as exc:  # noqa: BLE001
            print(f"NO-TOOLS {label}: FAIL -> {exc}")

    return 0 if (not ok and ok2) else 1


if __name__ == "__main__":
    sys.exit(main())
