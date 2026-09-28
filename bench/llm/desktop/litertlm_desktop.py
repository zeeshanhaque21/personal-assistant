#!/usr/bin/env python3
"""Runs the app's action-suggestion prompt against a `.litertlm` model on macOS, through LiteRT-LM.

The point of this harness is that it exercises **the same runtime generation, the same model files, the
same system prompt and the same tool schema as the Android app** (`LlmRuntime.kt` +
`DeviceActionTool.kt` + `assets/skills/run_intent/SKILL.md`), so an accuracy number measured here is a
number about the model, not about the phone. Only the speed numbers are Mac-specific.

Runtime: the `CLiteRTLM_mac.xcframework` dylib from LiteRT-LM's own v0.17.1 release, driven through the
C API by ctypes. The pip `litert-lm` package is deliberately *not* used: 0.13.1's
`create_conversation` exposes neither `prompt_template` nor a thinking config, and both are required
here (MiniCPM5-2B's bundled template must be repaired, and thinking must be off for either model to
answer at all). The xcf dylib is the same 0.17.1 runtime the app ships.

Three things the app does are reproduced exactly:

* `enable_thinking = false` - LiteRT-LM's `ThinkingConfig` defaults to `true`, and with it on MiniCPM5
  spends the whole output budget in its `<think>` channel and Gemma 4 in `<|channel>thought`.
* the MiniCPM5 model-type byte patch - the file declares `generic_model`, which has no tool-call
  parser, so `run_intent` would come back as raw text. Applied to a *clone* of the file under /tmp so
  the repo's weights stay byte-identical to what was downloaded.
* the `tojson(ensure_ascii=False)` template repair - LiteRT-LM's minijinja rejects that spelling, which
  fails every tool-carrying turn. Passed as `prompt_template`; `null` for Gemma, whose template is fine.

Usage:
    python3 bench/llm/desktop/litertlm_desktop.py --model gemma --set snippets --out /tmp/g.json
    python3 bench/llm/desktop/litertlm_desktop.py --model minicpm --set gallery --out /tmp/m.jsonl
"""
from __future__ import annotations

import argparse
import ctypes
import json
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime, timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent.parent
sys.path.insert(0, str(REPO / "bench" / "llm"))

import litertlm_meta  # noqa: E402

DYLIB = Path("/tmp/litertlm-desktop/xcf/CLiteRTLM_mac.xcframework/macos-arm64_x86_64/libCLiteRTLM_mac.dylib")
MODELS = {
    "minicpm": REPO / "models" / "llm" / "MiniCPM5-2B_int4.litertlm",
    "minicpm8": REPO / "models" / "llm" / "MiniCPM5-2B-Mobile-INT8-16k.litertlm",
    "gemma": REPO / "models" / "llm" / "gemma-4-E2B-it.litertlm",
    "gemma4b": REPO / "models" / "llm" / "gemma-4-E4B-it.litertlm",
}
PATCHED_DIR = Path("/tmp/litertlm-desktop/models")
CACHE_DIR = Path("/tmp/litertlm-desktop/cache")

SKILL = REPO / "app/android/core/src/main/assets/skills/run_intent/SKILL.md"
SNIPPETS = REPO / "bench/llm/snippets.json"
GALLERY = REPO / "bench/gallery/selected_prompts.jsonl"

#: The clock the system prompt declares. Pinned, not `now()`, so a rerun next week measures the model
#: rather than the calendar - and pinned to the same 2026-09-27 the device rows and the remote baseline
#: ran against, so the three are comparable.
NOW = datetime.fromisoformat("2026-09-27T10:30:30-07:00")
TIMEZONE = "America/Los_Angeles"

#: Actions the device exposes, in the order `DeviceAction` declares them (`remote_baseline.py`).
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

#: Exactly the schema `DeviceActionTool`'s `@Tool`/`@ToolParam` reflection produces, as reported by
#: `bench/llm/RESULTS.md` §10 ("tool schema present: True; parameters present: True").
TOOLS = [
    {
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
]

MAX_OUTPUT_TOKENS = 512
NUM_THREADS = 8

#: `LlmModelType.minicpm5` / `generic_model`, field numbers of the `llm_model_type` oneof.
MINICPM5_MODEL_TYPE = 12
GENERIC_MODEL_TYPE = 1
MODEL_TYPE_FIELD = 6
TOJSON_ARG = re.compile(r"""tojson\(\s*ensure_ascii\s*=\s*(?:False|false|true|True)\s*\)""")


# --------------------------------------------------------------------------------------------
# runtime
# --------------------------------------------------------------------------------------------


def load_lib() -> ctypes.CDLL:
    if not DYLIB.exists():
        raise SystemExit(f"missing {DYLIB}; run /tmp/litertlm-desktop/fetch.py first")
    lib = ctypes.CDLL(str(DYLIB))
    sig = {
        "litert_lm_engine_settings_create": ([ctypes.c_char_p] * 4, ctypes.c_void_p),
        "litert_lm_engine_settings_set_num_threads": ([ctypes.c_void_p, ctypes.c_int], None),
        "litert_lm_engine_settings_set_cache_dir": ([ctypes.c_void_p, ctypes.c_char_p], None),
        "litert_lm_engine_settings_set_max_num_tokens": ([ctypes.c_void_p, ctypes.c_int], None),
        "litert_lm_engine_settings_enable_benchmark": ([ctypes.c_void_p], None),
        "litert_lm_engine_settings_delete": ([ctypes.c_void_p], None),
        "litert_lm_engine_create": ([ctypes.c_void_p], ctypes.c_void_p),
        "litert_lm_engine_delete": ([ctypes.c_void_p], None),
        "litert_lm_sampler_params_create": ([ctypes.c_int], ctypes.c_void_p),
        "litert_lm_sampler_params_set_top_k": ([ctypes.c_void_p, ctypes.c_int], None),
        "litert_lm_sampler_params_set_top_p": ([ctypes.c_void_p, ctypes.c_float], None),
        "litert_lm_sampler_params_set_temperature": ([ctypes.c_void_p, ctypes.c_float], None),
        "litert_lm_sampler_params_set_seed": ([ctypes.c_void_p, ctypes.c_int], None),
        "litert_lm_sampler_params_delete": ([ctypes.c_void_p], None),
        "litert_lm_session_config_create": ([], ctypes.c_void_p),
        "litert_lm_session_config_set_max_output_tokens": ([ctypes.c_void_p, ctypes.c_int], None),
        "litert_lm_session_config_set_sampler_params": ([ctypes.c_void_p, ctypes.c_void_p], None),
        "litert_lm_session_config_delete": ([ctypes.c_void_p], None),
        "litert_lm_thinking_config_create": ([], ctypes.c_void_p),
        "litert_lm_thinking_config_set_enable_thinking": ([ctypes.c_void_p, ctypes.c_bool], None),
        "litert_lm_thinking_config_delete": ([ctypes.c_void_p], None),
        "litert_lm_conversation_config_create": ([], ctypes.c_void_p),
        "litert_lm_conversation_config_set_session_config": ([ctypes.c_void_p, ctypes.c_void_p], None),
        "litert_lm_conversation_config_set_system_message": ([ctypes.c_void_p, ctypes.c_char_p], None),
        "litert_lm_conversation_config_set_tools": ([ctypes.c_void_p, ctypes.c_char_p], None),
        "litert_lm_conversation_config_set_prompt_template": ([ctypes.c_void_p, ctypes.c_char_p], None),
        "litert_lm_conversation_config_set_enable_constrained_decoding": ([ctypes.c_void_p, ctypes.c_bool], None),
        "litert_lm_conversation_config_set_thinking_config": ([ctypes.c_void_p, ctypes.c_void_p], None),
        "litert_lm_conversation_config_delete": ([ctypes.c_void_p], None),
        "litert_lm_conversation_create": ([ctypes.c_void_p, ctypes.c_void_p], ctypes.c_void_p),
        "litert_lm_conversation_delete": ([ctypes.c_void_p], None),
        "litert_lm_conversation_send_message": (
            [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_void_p],
            ctypes.c_void_p,
        ),
        "litert_lm_json_response_get_string": ([ctypes.c_void_p], ctypes.c_char_p),
        "litert_lm_json_response_delete": ([ctypes.c_void_p], None),
        "litert_lm_conversation_get_benchmark_info": ([ctypes.c_void_p], ctypes.c_void_p),
        "litert_lm_benchmark_info_delete": ([ctypes.c_void_p], None),
        "litert_lm_benchmark_info_get_time_to_first_token": ([ctypes.c_void_p], ctypes.c_double),
        "litert_lm_benchmark_info_get_total_init_time_in_second": ([ctypes.c_void_p], ctypes.c_double),
        "litert_lm_benchmark_info_get_num_prefill_turns": ([ctypes.c_void_p], ctypes.c_int),
        "litert_lm_benchmark_info_get_num_decode_turns": ([ctypes.c_void_p], ctypes.c_int),
        "litert_lm_benchmark_info_get_prefill_token_count_at": ([ctypes.c_void_p, ctypes.c_int], ctypes.c_int),
        "litert_lm_benchmark_info_get_decode_token_count_at": ([ctypes.c_void_p, ctypes.c_int], ctypes.c_int),
        "litert_lm_benchmark_info_get_prefill_tokens_per_sec_at": ([ctypes.c_void_p, ctypes.c_int], ctypes.c_double),
        "litert_lm_benchmark_info_get_decode_tokens_per_sec_at": ([ctypes.c_void_p, ctypes.c_int], ctypes.c_double),
    }
    for name, (argtypes, restype) in sig.items():
        fn = getattr(lib, name)
        fn.argtypes = argtypes
        fn.restype = restype
    return lib


# --------------------------------------------------------------------------------------------
# model preparation (mirrors LlmModelFile.kt / LlmRuntime.open)
# --------------------------------------------------------------------------------------------


def metadata_proto(path: Path) -> tuple[int, int]:
    buf = path.open("rb").read(64 * 1024 * 1024)
    section = next(s for s in litertlm_meta.read_sections(buf) if s[0] == litertlm_meta.LLM_METADATA_PROTO)
    return section[1], section[2]


def raw_template(path: Path) -> str | None:
    begin, end = metadata_proto(path)
    with path.open("rb") as fh:
        fh.seek(begin)
        proto = fh.read(end - begin)
    for field, wire, payload in litertlm_meta.parse_proto(proto, 0, len(proto)):
        if field == 7 and wire == 2:
            return payload.decode("utf-8")
    return None


def model_type_patch(path: Path) -> tuple[int, int] | None:
    """`(absolute_offset, replacement_byte)` turning `generic_model` into `minicpm5`, or None."""
    begin, end = metadata_proto(path)
    with path.open("rb") as fh:
        fh.seek(begin)
        proto = fh.read(end - begin)
    pos = 0
    while pos < len(proto):
        tag = 0
        shift = 0
        while True:
            b = proto[pos]
            pos += 1
            tag |= (b & 0x7F) << shift
            shift += 7
            if not b & 0x80:
                break
        field, wire = tag >> 3, tag & 7
        if wire == 2:
            length = 0
            shift = 0
            while True:
                b = proto[pos]
                pos += 1
                length |= (b & 0x7F) << shift
                shift += 7
                if not b & 0x80:
                    break
            if field == MODEL_TYPE_FIELD:
                if length != 2 or proto[pos + 1] != 0:
                    return None
                if proto[pos] != ((GENERIC_MODEL_TYPE << 3) | 2):
                    return None
                return begin + pos, (MINICPM5_MODEL_TYPE << 3) | 2
                # unreachable
            pos += length
        elif wire == 0:
            while proto[pos] & 0x80:
                pos += 1
            pos += 1
        else:
            raise ValueError(f"unexpected wire type {wire}")
    return None


def prepare(model: str, model_patch: bool = True, template_repair: bool = True) -> tuple[Path, str | None, list[str]]:
    """Path to load, the repaired template (or None), and notes about what was changed.

    The two patches are independent: the model-type byte selects MiniCPM's tool-call parser, the template
    repair rewrites `tojson(ensure_ascii=False)` to `tojson` (this build's minijinja rejects the argument,
    `prompt_template.cc:131` -> "too many arguments"). Either can be switched off to measure whether the
    file really needs it.
    """
    src = MODELS[model]
    notes: list[str] = []
    path = src
    patch = model_type_patch(src) if model_patch else None
    if patch:
        PATCHED_DIR.mkdir(parents=True, exist_ok=True)
        dst = PATCHED_DIR / src.name
        if not dst.exists() or dst.stat().st_size != src.stat().st_size:
            subprocess.run(["cp", "-c", str(src), str(dst)], check=True)
        with dst.open("r+b") as fh:
            fh.seek(patch[0])
            fh.write(bytes([patch[1]]))
        notes.append(f"model type byte patched at offset {patch[0]} in a clone ({dst})")
        path = dst
    template = raw_template(src)
    repaired = TOJSON_ARG.sub("tojson", template) if (template and template_repair) else None
    if repaired is not None and repaired != template:
        notes.append("prompt template repaired (tojson(ensure_ascii=...)) -> tojson")
        template = repaired
    else:
        notes.append("prompt template used as shipped (no repair needed)" if template_repair
                     else "prompt template used as shipped (repair disabled: --no-template-repair)")
        template = None
    return path, template, notes


# --------------------------------------------------------------------------------------------
# engine
# --------------------------------------------------------------------------------------------


class Engine:
    def __init__(self, lib: ctypes.CDLL, model_path: Path, template: str | None, max_num_tokens: int | None,
                 system_form: str = "text"):
        self.lib = lib
        self.template = template
        self.system_form = system_form
        CACHE_DIR.mkdir(parents=True, exist_ok=True)
        settings = lib.litert_lm_engine_settings_create(
            str(model_path).encode(), b"cpu", None, None
        )
        if not settings:
            raise SystemExit(f"engine settings failed for {model_path}")
        lib.litert_lm_engine_settings_set_num_threads(settings, NUM_THREADS)
        lib.litert_lm_engine_settings_set_cache_dir(settings, str(CACHE_DIR).encode())
        lib.litert_lm_engine_settings_enable_benchmark(settings)
        if max_num_tokens:
            lib.litert_lm_engine_settings_set_max_num_tokens(settings, max_num_tokens)
        t0 = time.time()
        self.ptr = lib.litert_lm_engine_create(settings)
        self.init_s = time.time() - t0
        lib.litert_lm_engine_settings_delete(settings)
        if not self.ptr:
            raise SystemExit("litert_lm_engine_create failed")

    def close(self) -> None:
        if getattr(self, "ptr", None):
            self.lib.litert_lm_engine_delete(self.ptr)
            self.ptr = None

    def run(self, system: str, prompt: str) -> dict:
        lib = self.lib
        session = lib.litert_lm_session_config_create()
        lib.litert_lm_session_config_set_max_output_tokens(session, MAX_OUTPUT_TOKENS)
        # The app asks for `SamplerConfig(topK=1, topP=1.0, temperature=0.0)`, i.e. argmax. This macOS
        # 0.17.1 build implements only the TopP sampler (`sampler_factory.cc` rejects TopK and Greedy
        # with "Sampler type: N not implemented yet"), so TopP is used with the app's own topP=1.0 and
        # temperature=0.0 - still argmax, just reached through the one sampler this build has.
        params = lib.litert_lm_sampler_params_create(2)  # kLiteRtLmSamplerTypeTopP
        lib.litert_lm_sampler_params_set_top_k(params, 1)
        lib.litert_lm_sampler_params_set_top_p(params, 1.0)
        lib.litert_lm_sampler_params_set_temperature(params, 0.0)
        lib.litert_lm_sampler_params_set_seed(params, 0)
        lib.litert_lm_session_config_set_sampler_params(session, params)

        thinking = lib.litert_lm_thinking_config_create()
        lib.litert_lm_thinking_config_set_enable_thinking(thinking, False)

        cfg = lib.litert_lm_conversation_config_create()
        lib.litert_lm_conversation_config_set_session_config(cfg, session)
        # The system message is the *content* of the system turn, and both shipped chat templates read it
        # as a string (`messages[0].content`): MiniCPM5 concatenates it with the tool definitions, so a
        # parts array makes that a `map + string` and the template aborts. Passing the raw text (a JSON
        # string is equivalent - the runtime unwraps it) leaves `messages[0].content` a string, which is
        # what the Android path produces too. See RESULTS.md "system message encoding".
        if self.system_form == "parts":
            # What the Android binding sends: `Message(Role.SYSTEM, Contents.of(text)).toJson()` ->
            # `{"role":"system","content":[{"type":"text","text":...}]}`.
            payload = json.dumps({"role": "system", "content": [{"type": "text", "text": system}]})
        else:
            payload = json.dumps(system)
        lib.litert_lm_conversation_config_set_system_message(cfg, payload.encode())
        lib.litert_lm_conversation_config_set_tools(cfg, json.dumps(TOOLS).encode())
        lib.litert_lm_conversation_config_set_enable_constrained_decoding(cfg, True)
        lib.litert_lm_conversation_config_set_thinking_config(cfg, thinking)
        if self.template:
            lib.litert_lm_conversation_config_set_prompt_template(cfg, self.template.encode())

        conv = lib.litert_lm_conversation_create(self.ptr, cfg)
        lib.litert_lm_conversation_config_delete(cfg)
        lib.litert_lm_thinking_config_delete(thinking)
        lib.litert_lm_session_config_delete(session)
        lib.litert_lm_sampler_params_delete(params)
        if not conv:
            raise RuntimeError("litert_lm_conversation_create failed")

        t0 = time.time()
        resp = lib.litert_lm_conversation_send_message(
            conv,
            json.dumps({"role": "user", "content": [{"type": "text", "text": prompt}]}).encode(),
            b"{}",
            None,
        )
        wall_ms = int((time.time() - t0) * 1000)
        if not resp:
            lib.litert_lm_conversation_delete(conv)
            raise RuntimeError("litert_lm_conversation_send_message failed")
        raw = lib.litert_lm_json_response_get_string(resp)
        data = json.loads(raw.decode("utf-8")) if raw else {}
        lib.litert_lm_json_response_delete(resp)

        stats = {"wallMs": wall_ms, "ttftMs": None, "prefillTokens": None, "decodeTokens": None,
                 "prefillTokPerSec": None, "decodeTokPerSec": None}
        info = lib.litert_lm_conversation_get_benchmark_info(conv)
        if info:
            stats["ttftMs"] = int(lib.litert_lm_benchmark_info_get_time_to_first_token(info) * 1000)
            npf = lib.litert_lm_benchmark_info_get_num_prefill_turns(info)
            ndc = lib.litert_lm_benchmark_info_get_num_decode_turns(info)
            if npf:
                stats["prefillTokens"] = lib.litert_lm_benchmark_info_get_prefill_token_count_at(info, npf - 1)
                stats["prefillTokPerSec"] = lib.litert_lm_benchmark_info_get_prefill_tokens_per_sec_at(info, npf - 1)
            if ndc:
                stats["decodeTokens"] = lib.litert_lm_benchmark_info_get_decode_token_count_at(info, ndc - 1)
                stats["decodeTokPerSec"] = lib.litert_lm_benchmark_info_get_decode_tokens_per_sec_at(info, ndc - 1)
            lib.litert_lm_benchmark_info_delete(info)
        lib.litert_lm_conversation_delete(conv)

        return {"response": data, "stats": stats}


# --------------------------------------------------------------------------------------------
# prompt assembly
# --------------------------------------------------------------------------------------------


def render_skill(skill_path: Path = SKILL) -> str:
    text = skill_path.read_text()
    actions = "\n".join(f"- `{a}` parameters: {p}" for a, p in ACTIONS)
    return (
        text.replace("{{DATETIME}}", NOW.strftime("%Y-%m-%d %H:%M:%S"))
        .replace("{{WEEKDAY}}", NOW.strftime("%A"))
        .replace("{{TIMEZONE}}", TIMEZONE)
        .replace("{{ACTIONS}}", actions)
        .replace("{{CALENDAR}}", calendar_table())
    )


def calendar_table(days: int = 11) -> str:
    """Same table `ActionSkill.calendar` prints: `- Tuesday 2026-09-29`, today first."""
    return "\n".join(
        f"- {(NOW.date() + timedelta(days=i)).strftime('%A')} "
        f"{(NOW.date() + timedelta(days=i)).isoformat()}"
        for i in range(days)
    )


def flatten(response: dict) -> tuple[str, str, list[dict]]:
    """`(text, thinking, toolCalls)` out of one LiteRT-LM response, in the bench's row shape."""
    text_parts: list[str] = []
    for c in response.get("content") or []:
        if isinstance(c, dict) and c.get("type") == "text":
            text_parts.append(c.get("text") or "")
        elif isinstance(c, str):
            text_parts.append(c)
    thinking_parts: list[str] = []
    for channel, payload in (response.get("channels") or {}).items():
        if channel in ("thought", "thinking", "analysis"):
            thinking_parts.append(json.dumps(payload))
    calls = []
    for call in response.get("tool_calls") or []:
        fn = call.get("function") or {}
        args = fn.get("arguments")
        if isinstance(args, str):
            try:
                args = json.loads(args)
            except json.JSONDecodeError:
                pass
        calls.append({"name": fn.get("name"), "arguments": args})
    return "".join(text_parts), "".join(thinking_parts), calls


# --------------------------------------------------------------------------------------------
# eval sets
# --------------------------------------------------------------------------------------------


def gallery_actions(calls: list[dict]) -> list[dict]:
    """App `run_intent` calls -> `bench/actions` action types (mirrors `gallery_to_actions`)."""
    out: list[dict] = []
    for call in calls:
        args = call.get("arguments")
        if not isinstance(args, dict):
            continue
        intent = args.get("intent") or ""
        params = args.get("parameters")
        if isinstance(params, str):
            try:
                params = json.loads(params)
            except json.JSONDecodeError:
                params = {}
        if not isinstance(params, dict):
            params = {}
        atype, a = None, {}
        if intent == "create_calendar_event":
            atype = "calendar_event"
            a = {k: params.get(k, "") for k in ("title", "begin_time", "end_time", "description", "location")}
        elif intent == "send_email":
            atype = "email_draft"
            a = {k: params.get(k, "") for k in ("extra_email", "extra_subject", "extra_text")}
        elif intent == "send_sms":
            atype = "sms_draft"
            a = {"phone_number": params.get("phone_number", ""), "sms_body": params.get("text", "")}
        elif intent == "schedule_notification":
            atype = "reminder"
            a = {
                "title": params.get("title", ""),
                "message": params.get("description", ""),
                "due_datetime": _iso(params.get("begin_time")),
            }
        elif intent == "set_alarm":
            atype = "alarm_timer"
            a = {"hour": params.get("hour"), "minute": params.get("minutes"), "label": params.get("message", "")}
        elif intent == "add_contact":
            atype = "contact"
            a = {k: params.get(k, "") for k in ("name", "phone_number", "email")}
        elif intent == "show_map":
            atype = "maps"
            a = {"query": params.get("query", "")}
        elif intent == "share_text":
            atype = "share"
            a = {"text": params.get("text", "")}
        else:
            continue
        a = {k: v for k, v in a.items() if v not in ("", None)}
        out.append({"type": atype, "arguments": a})
    return out


def _iso(value: object) -> str:
    """`YYYY-MM-DD HH:MM[:SS]` -> the ISO form `bench/actions` scores `due_datetime` against."""
    if not isinstance(value, str):
        return ""
    text = value.strip().replace("T", " ")
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            return datetime.strptime(text, fmt).strftime("%Y-%m-%dT%H:%M:%S")
        except ValueError:
            continue
    return ""


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", choices=sorted(MODELS), required=True)
    ap.add_argument("--set", choices=("snippets", "gallery"), required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--max-num-tokens", type=int, default=None)
    ap.add_argument("--system-form", choices=("text", "parts"), default="text",
                    help="'parts' reproduces the Android binding's Contents.of(String) serialisation")
    ap.add_argument("--no-model-patch", action="store_true",
                    help="do not patch the model-type byte (load the file's own model type)")
    ap.add_argument("--no-template-repair", action="store_true",
                    help="do not rewrite `tojson(ensure_ascii=...)` in the embedded chat template")
    ap.add_argument("--skill", type=Path, default=SKILL,
                    help="prompt asset to render; default is the live app asset")
    args = ap.parse_args()

    path, template, notes = prepare(args.model,
                                    model_patch=not args.no_model_patch,
                                    template_repair=not args.no_template_repair)
    print(f"model={args.model} path={path} notes={notes}", flush=True)
    lib = load_lib()
    skill_path = args.skill if args.skill.is_absolute() else (REPO / args.skill)
    system = render_skill(skill_path)

    rows: list[dict] = []
    t_load = time.time()
    engine = Engine(lib, path, template, args.max_num_tokens, args.system_form)
    print(f"engine ready in {engine.init_s:.1f}s (system form: {args.system_form})", flush=True)

    try:
        if args.set == "snippets":
            items = json.loads(SNIPPETS.read_text())["snippets"]
            if args.limit:
                items = items[: args.limit]
            rows: list[dict] = []
            if args.out.exists():
                try:
                    rows = json.loads(args.out.read_text()).get("snippets", [])
                except json.JSONDecodeError:
                    rows = []
            done = {r["id"] for r in rows}
            if done:
                print(f"resuming, {len(done)} snippets already done", flush=True)
            envelope = {
                "tag": f"desktop-{args.model}-{args.system_form}",
                "model": args.model,
                "modelPath": str(path),
                "runtime": "LiteRT-LM 0.17.1 macOS arm64 (CLiteRTLM_mac.xcframework)",
                "backend": "cpu",
                "numThreads": NUM_THREADS,
                "initS": round(engine.init_s, 1),
                "nowMillis": int(NOW.timestamp() * 1000),
                "now": NOW.isoformat(),
                "timezone": TIMEZONE,
                "systemPrompt": system,
                "skillPath": str(skill_path),
                "skillSha256": __import__("hashlib").sha256(skill_path.read_bytes()).hexdigest(),
                "notes": notes,
                "snippets": rows,
            }
            for i, s in enumerate(items, 1):
                if s["id"] in done:
                    continue
                prompt = s.get("prompt") or s["transcript"]
                try:
                    r = engine.run(system, prompt)
                except RuntimeError as e:
                    r = {"response": {}, "stats": {"wallMs": None, "ttftMs": None, "prefillTokens": None,
                                                   "decodeTokens": None, "prefillTokPerSec": None,
                                                   "decodeTokPerSec": None, "error": str(e)}}
                text, thinking, calls = flatten(r["response"])
                rows.append({"id": s["id"], "prompt": prompt, "text": text,
                             "thinking": thinking, "toolCalls": calls, "systemForm": args.system_form,
                             **r["stats"]})
                # rewritten per case: a segfault then costs one case, not the run
                args.out.write_text(json.dumps(envelope, indent=2) + "\n")
                print(f"  [{i}/{len(items)}] {s['id']} calls={len(calls)} {r['stats']['wallMs']}ms "
                      f"dec={r['stats']['decodeTokPerSec']}", flush=True)
        else:
            items = [json.loads(l) for l in GALLERY.read_text().splitlines() if l.strip()]
            if args.limit:
                items = items[: args.limit]
            done = set()
            if args.out.exists():
                done = {json.loads(l)["id"] for l in args.out.read_text().splitlines() if l.strip()}
                if done:
                    print(f"resuming, {len(done)} cases already done", flush=True)
            with args.out.open("a") as fh:
                for i, case in enumerate(items, 1):
                    if case["id"] in done:
                        continue
                    try:
                        r = engine.run(system, case["prompt"])
                    except RuntimeError as e:
                        r = {"response": {}, "stats": {"wallMs": None, "ttftMs": None, "prefillTokens": None,
                                                       "decodeTokens": None, "prefillTokPerSec": None,
                                                       "decodeTokPerSec": None, "error": str(e)}}
                    text, thinking, calls = flatten(r["response"])
                    actions = gallery_actions(calls)
                    fh.write(json.dumps({
                        "id": case["id"],
                        "anchor_date": NOW.date().isoformat(),
                        "skillSha256": __import__("hashlib").sha256(skill_path.read_bytes()).hexdigest(),
                        "systemForm": args.system_form,
                        "actions": actions,
                        "toolCalls": calls,
                        "text": text,
                        "thinking": thinking,
                        **r["stats"],
                    }) + "\n")
                    fh.flush()
                    print(f"  [{i}/{len(items)}] {case['id']} actions={len(actions)} "
                          f"{r['stats']['wallMs']}ms dec={r['stats']['decodeTokPerSec']}", flush=True)
    finally:
        engine.close()
    print(f"total {time.time() - t_load:.0f}s -> {args.out}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
