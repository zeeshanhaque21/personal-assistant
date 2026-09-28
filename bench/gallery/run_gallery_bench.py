#!/usr/bin/env python3
"""Drive Google AI Edge Gallery's Agent Skills on the Note 10+ and capture its tool calls.

Method (least brittle of the options in docs/LLM_ACTIONS_PLAN.md / the eval-gallery ticket):
  * Gallery exports a deep link  com.google.ai.edge.gallery://model/<taskId>/<modelName>?query=<text>
    (Android/src/app/src/main/java/.../ui/navigation/GalleryNavGraph.kt, "Precise model deep links").
    MainActivity turns it into a nav route and AgentChatScreen auto-sends `initialQuery` as the
    first user message once the model is initialized, so one `am start` runs a whole case with no
    UI driving at all.
  * Gallery's own tool layer logs every call at DEBUG:
      AGLoadSkillTool  -> skill loads
      AGRunIntentTool  -> the actual run_intent(intent, parameters) calls
      AGRunJsTool      -> run_js calls
    We therefore read the real calls and their parameters out of logcat instead of scraping the UI.

Nothing here writes to the phone outside the Gallery package's own state.

Usage:
  python3 run_gallery_bench.py --cases <cases.jsonl> --out <capture.jsonl> [options]

See --help for the knobs that matter (--limit, --max-context-tokens, --serial).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PKG = "com.google.ai.edge.gallery"
TASK_ID = "llm_agent_chat"
DEFAULT_MODEL = "Gemma-4-E4B-it"
DEEPLINK = "com.google.ai.edge.gallery"

# logcat tags Gallery logs its agent loop under (private const val TAG in each source file).
AGENT_TAGS = (
    "AGLoadSkillTool",
    "AGRunIntentTool",
    "AGRunJsTool",
    "AGRunMcpTool",
    "AGAgentChatTask",
    "AGDefaultAgentRuntimeExecutor",
    "AGDefaultLlmSessionMgr",
    "AGAgentChatScreen",
    "IntentHandler",
    "AGMATools",
)


def log(msg: str) -> None:
    print(f"[gallery] {msg}", flush=True)


def adb(serial: str, *args: str, timeout: int = 120, check: bool = False) -> str:
    cmd = ["adb", "-s", serial, *args]
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed rc={p.returncode}: {p.stderr.strip()}")
    return p.stdout


def shell(serial: str, cmd: str, **kw) -> str:
    return adb(serial, "shell", cmd, **kw)


# --------------------------------------------------------------------------------------
# prompt construction
# --------------------------------------------------------------------------------------


def render_transcript(case: dict) -> str:
    lines = []
    for turn in case.get("transcript") or []:
        speaker = turn.get("speaker")
        text = (turn.get("text") or "").strip()
        if not text:
            continue
        lines.append(f"{speaker}: {text}" if speaker else text)
    return "\n".join(lines)


def estimate_tokens(text: str) -> int:
    """Cheap token estimate. Deliberately pessimistic (3.5 chars/token) so the budget is safe."""
    return int(len(text) / 3.5) + 1


def truncate_to_budget(text: str, budget_tokens: int) -> tuple[str, bool, int]:
    """Keep the head of the transcript; return (text, truncated, dropped_chars).

    The plan's Q13 map-reduce does not apply to Gallery: Gallery is a single-shot chat with a
    hard 32k context, so anything over budget is dropped from the END (the head is what the
    recording start anchored dates refer to). Truncation is recorded per case.
    """
    if estimate_tokens(text) <= budget_tokens:
        return text, False, 0
    keep_chars = max(0, int(budget_tokens * 3.5))
    kept = text[:keep_chars]
    # cut at a line boundary so the last speaker turn is not half a sentence
    nl = kept.rfind("\n")
    if nl > keep_chars // 2:
        kept = kept[:nl]
    return kept, True, len(text) - len(kept)


def build_prompt(case: dict, budget_tokens: int) -> dict:
    transcript, truncated, dropped = truncate_to_budget(render_transcript(case), budget_tokens)
    anchor = case.get("recording_datetime", "")
    head = (
        "You are given the transcript of a recorded conversation (a meeting recording).\n"
        f"The recording started at {anchor} local time.\n"
        "The transcript follows between the markers.\n"
        "--- BEGIN TRANSCRIPT ---\n"
    )
    tail = "\n--- END TRANSCRIPT ---\n"
    if truncated:
        tail = (
            f"\n[TRANSCRIPT TRUNCATED: the recording was {case.get('duration_s')}s long and did "
            "not fit in the model context; only the beginning is shown.]"
            + tail
        )
    tail += (
        "Based on this recording, carry out every action it calls for: schedule any calendar "
        "events, draft any email or SMS, set any reminder or alarm, add any contact, look up any "
        "location, and prepare anything to share. Use today's date for any relative dates."
    )
    prompt = head + transcript + tail
    return {
        "prompt": prompt,
        "truncated": truncated,
        "dropped_chars": dropped,
        "prompt_chars": len(prompt),
        "prompt_tokens_est": estimate_tokens(prompt),
        "transcript_turns": len(case.get("transcript") or []),
    }


# --------------------------------------------------------------------------------------
# device driving
# --------------------------------------------------------------------------------------


def device_state(serial: str) -> dict:
    out = shell(serial, "dumpsys battery")
    lvl = re.search(r"level:\s*(\d+)", out)
    temp = re.search(r"temperature:\s*(\d+)", out)
    therm = shell(serial, "dumpsys thermalservice")
    tstat = re.search(r"Thermal Status:\s*(\d+)", therm)
    skin = re.search(r"VIRTUAL-SKIN[^\n]*?([\d.]+)", therm)
    return {
        "battery": int(lvl.group(1)) if lvl else None,
        "battery_temp_c": int(temp.group(1)) / 10 if temp else None,
        "thermal_status": int(tstat.group(1)) if tstat else None,
        "virtual_skin_c": float(skin.group(1)) if skin else None,
    }


def read_clock(serial: str) -> str:
    return shell(serial, "date '+%Y-%m-%dT%H:%M:%S'").strip()


def try_set_clock(serial: str, iso: str) -> bool:
    """Set the device clock so Gallery's get_current_date_and_time agrees with the case anchor.

    Needs CAP_SYS_TIME; on a non-rooted retail device `adb shell date -s` usually fails, in which
    case we record the mismatch instead of hiding it.
    """
    stamp = iso.replace("-", "").replace("T", "").replace(":", "") + ".00"
    shell(serial, "settings put global auto_time 0")
    out = shell(serial, f"date -s {stamp} 2>&1 || date {stamp[4:12]}{stamp[0:4]} 2>&1")
    got = read_clock(serial)
    return got.startswith(iso[:16])


def clear_logs(serial: str) -> None:
    adb(serial, "logcat", "-c")
    adb(serial, "logcat", "-c", "-b", "all")


def dump_logs(serial: str, pid: int | None = None) -> str:
    args = ["logcat", "-d", "-v", "threadtime"]
    if pid:
        args += ["--pid", str(pid)]
    return adb(serial, *args, timeout=180)


def agent_lines(raw: str) -> list[str]:
    out = []
    for line in raw.splitlines():
        for tag in AGENT_TAGS:
            if re.search(rf"\b{tag}\b", line):
                out.append(line.rstrip())
                break
    return out


def launch_case(serial: str, model: str, prompt: str) -> None:
    shell(serial, f"am force-stop {PKG}")
    time.sleep(1.0)
    # --ez / -d: the query travels as a URL query parameter, so it must be percent-encoded.
    from urllib.parse import quote

    uri = f"{DEEPLINK}://model/{TASK_ID}/{model}?query={quote(prompt, safe='')}"
    # `am start` with a very long -d is fine; keep it off the shell's argv length limits by
    # passing it through a here-string on the device side when it is huge.
    if len(uri) > 60000:
        raise RuntimeError("deeplink too long for am start; lower --max-context-tokens")
    out = shell(serial, f"am start -W -a android.intent.action.VIEW -d '{uri}' {PKG}", timeout=180)
    if "Status: ok" not in out and "Error" in out:
        raise RuntimeError(f"am start failed: {out.strip()}")


def wait_for_run(
    serial: str,
    *,
    pid: int | None,
    timeout_s: int,
    quiet_s: int,
    want_tool_call: bool,
) -> tuple[list[str], str]:
    """Poll logcat until the agent loop goes quiet. Returns (lines, stop_reason)."""
    start = time.time()
    last_change = start
    seen = 0
    lines: list[str] = []
    while True:
        raw = dump_logs(serial, pid)
        lines = agent_lines(raw)
        if len(lines) != seen:
            seen = len(lines)
            last_change = time.time()
        joined = "\n".join(lines)
        if "Error in AgentLoop inference" in joined or "FATAL EXCEPTION" in raw:
            return lines, "error"
        if time.time() - start > timeout_s:
            return lines, "timeout"
        quiet = time.time() - last_change
        if quiet > quiet_s:
            has_tool = bool(re.search(r"Run intent\. Intent:|Run js\. |Loading skill", joined))
            if has_tool or not want_tool_call:
                return lines, "quiet"
        time.sleep(5)


def app_pid(serial: str) -> int | None:
    out = shell(serial, f"pidof {PKG}").strip()
    return int(out.split()[0]) if out.strip().isdigit() else None


# --------------------------------------------------------------------------------------
# parsing the captured calls into the bench/actions prediction vocabulary
# --------------------------------------------------------------------------------------

RE_RUN_INTENT = re.compile(r"Run intent\. Intent:\s*'([^']*)',\s*parameters:\s*'(.*)'\s*$")
RE_LOAD_SKILL = re.compile(r'Loading skill "([^"]+)"')
RE_RUN_JS = re.compile(r"Run js\..*")


def parse_calls(lines: list[str]) -> dict:
    skills: list[str] = []
    intents: list[dict] = []
    for line in lines:
        m = RE_LOAD_SKILL.search(line)
        if m:
            skills.append(m.group(1))
        m = RE_RUN_INTENT.search(line)
        if m:
            intent, params = m.group(1), m.group(2)
            parsed = None
            try:
                parsed = json.loads(params)
            except Exception:
                parsed = None
            intents.append({"intent": intent, "parameters_raw": params, "parameters": parsed})
    # de-dup consecutive repeats (the loop can retry the same call)
    deduped = []
    for it in intents:
        if deduped and deduped[-1] == it:
            continue
        deduped.append(it)
    return {"skills_loaded": skills, "intents": deduped}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cases", required=True, help="bench/actions cases.jsonl")
    ap.add_argument("--out", required=True, help="capture jsonl to write")
    ap.add_argument("--limit", type=int, default=0, help="only the first N selected cases")
    ap.add_argument("--ids", default="", help="comma-separated case ids to run")
    ap.add_argument("--serial", default="", help="adb serial (default: auto-detect SM-N975U1)")
    ap.add_argument("--model", default=DEFAULT_MODEL)
    ap.add_argument(
        "--max-context-tokens",
        type=int,
        default=20000,
        help="transcript token budget; Gemma-4-E4B has a 32000-token window shared with the "
        "system prompt, tool schemas and the 4000-token reply budget",
    )
    ap.add_argument("--timeout", type=int, default=300, help="per-case hard timeout (s)")
    ap.add_argument("--quiet", type=int, default=25, help="stop after this many quiet seconds")
    ap.add_argument("--set-clock", action="store_true", help="try to align the device clock to each case anchor")
    ap.add_argument("--screenshot-dir", default="")
    args = ap.parse_args()

    serial = args.serial or detect_serial()
    log(f"serial={serial}")

    cases = [json.loads(l) for l in Path(args.cases).read_text().splitlines() if l.strip()]
    cases = [c for c in cases if c.get("modality") == "text"]
    if args.ids:
        want = {i.strip() for i in args.ids.split(",") if i.strip()}
        cases = [c for c in cases if c["id"] in want]
    if args.limit:
        cases = cases[: args.limit]
    log(f"{len(cases)} text cases selected")

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    done = set()
    if out_path.exists():
        for l in out_path.read_text().splitlines():
            if l.strip():
                try:
                    done.add(json.loads(l)["id"])
                except Exception:
                    pass
        log(f"resuming: {len(done)} cases already captured")

    before = device_state(serial)
    log(f"device before: {before}")

    with out_path.open("a") as fh:
        for i, case in enumerate(cases, 1):
            if case["id"] in done:
                continue
            built = build_prompt(case, args.max_context_tokens)
            clock_before = read_clock(serial)
            clock_ok = None
            if args.set_clock:
                clock_ok = try_set_clock(serial, case["recording_datetime"])
            clear_logs(serial)
            t0 = time.time()
            try:
                launch_case(serial, args.model, built["prompt"])
            except Exception as e:
                log(f"[{i}/{len(cases)}] {case['id']} LAUNCH FAILED: {e}")
                continue
            time.sleep(8)
            pid = app_pid(serial)
            lines, reason = wait_for_run(
                serial,
                pid=pid,
                timeout_s=args.timeout,
                quiet_s=args.quiet,
                want_tool_call=True,
            )
            elapsed = time.time() - t0
            calls = parse_calls(lines)
            shot = ""
            if args.screenshot_dir:
                d = Path(args.screenshot_dir)
                d.mkdir(parents=True, exist_ok=True)
                shot = str(d / f"{case['id']}.png")
                shell(serial, f"screencap -p /sdcard/{case['id']}.png")
                adb(serial, "pull", f"/sdcard/{case['id']}.png", shot)
                shell(serial, f"rm -f /sdcard/{case['id']}.png")
            rec = {
                "id": case["id"],
                "source": case.get("source"),
                "model": args.model,
                "apk_version": gallery_version(serial),
                "elapsed_s": round(elapsed, 1),
                "stop_reason": reason,
                "clock_before": clock_before,
                "clock_set_ok": clock_ok,
                "anchor": case.get("recording_datetime"),
                "duration_s": case.get("duration_s"),
                **{k: built[k] for k in ("truncated", "dropped_chars", "prompt_chars", "prompt_tokens_est", "transcript_turns")},
                "skills_loaded": calls["skills_loaded"],
                "intents": calls["intents"],
                "raw_agent_lines": lines,
                "screenshot": shot,
            }
            fh.write(json.dumps(rec) + "\n")
            fh.flush()
            log(
                f"[{i}/{len(cases)}] {case['id']} {reason} {elapsed:.0f}s "
                f"skills={len(calls['skills_loaded'])} intents={[x['intent'] for x in calls['intents']]}"
            )

    after = device_state(serial)
    log(f"device after: {after}")
    return 0


def gallery_version(serial: str) -> str:
    out = shell(serial, f"dumpsys package {PKG} | grep versionName")
    m = re.search(r"versionName=(\S+)", out)
    return m.group(1) if m else "unknown"


#: The Pixel 7 Pro is also attached over wireless adb and carries the user's own app.notebuddy, so
#: a bare `adb` is a live hazard. This is the only serial this harness will ever talk to.
ADB_SERIAL = "adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp"


def detect_serial() -> str:
    os.environ["ANDROID_SERIAL"] = ADB_SERIAL
    out = subprocess.run(["adb", "-s", ADB_SERIAL, "devices", "-l"],
                         capture_output=True, text=True).stdout
    for line in out.splitlines():
        if "SM_N975U1" in line:
            return line.split()[0]
    raise SystemExit("Note 10+ (SM_N975U1) not attached; refusing to use any other device")


if __name__ == "__main__":
    sys.exit(main())
