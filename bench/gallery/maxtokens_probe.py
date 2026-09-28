#!/usr/bin/env python3
"""Read/set Gallery's ``Max tokens`` slider from the model-settings dialog, then prove the value.

Why: ``LlmChatModelHelper`` passes ``ConfigKeys.MAX_TOKENS`` into ``EngineConfig(maxNumTokens=...)``,
which is a *total* sequence budget (input + output), so the value is the real input cap. The shipped
``model_allowlist.json`` default for Gemma-4-E4B-it is 4000, which is what the previous run hit
(``Input token ids are too long ... 4578 >= 4000``). ``createLlmChatConfigs`` builds a
``NumberSliderConfig(sliderMin=2000, sliderMax=maxContextLength=32000)`` for any model that declares
a context length, so the UI does allow raising it - this script does exactly that through the UI
(no root, no app-data editing) and records the value + a screenshot.

Modes (each holds .locks/note10 for its duration; the caller owns the lock):
  --set 32000     open the dialog, type the value, save, re-open and read it back
  --read          just report the current value (and whether it persisted)
  --long <secs>   launch the longest real case prompt and watch for the input-too-long error
  --ladder 32000,16000,8000
                  try each value in the UI, keep the highest that sticks and is accepted, and
                  record how many seconds that prompt took (that sets the slice length)

Everything is printed as one compact block so a single command answers the question.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gallery_capture as gc  # noqa: E402

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CASES = REPO / "bench" / "actions" / "cases.jsonl"

#: The device's own rejection text (verbatim, from the 2026-09-27 smoke run) plus the engine's
#: generic failure prefixes. Matched against the *rendered chat text* of a uiautomator dump.
RE_ERR = re.compile(
    r"Input token ids are too long|Status Code:\s*3|Failed to create engine|"
    r"Failed to modify graph|Engine is not initialized|Error:",
)
NUM = re.compile(r"\d{3,6}")


def show(nodes: list[dict], limit: int = 60) -> None:
    for n in nodes[:limit]:
        t = (n["text"] or "").strip()
        d = (n["desc"] or "").strip()
        if not t and not d:
            continue
        print(f"    {n['cls']:22s} {n['cx']:5d},{n['cy']:5d} "
              f"{'on ' if n['enabled'] else 'off'} {t[:46]!r} {d[:34]!r}")


def nodes_of(dev: gc.Dev) -> list[dict]:
    return gc.parse_nodes(dev.dump_ui())


def open_settings(dev: gc.Dev, verbose: bool = True) -> bool:
    """Chat screen -> model settings dialog. Returns True when the dialog is up."""
    dev.sh(f"am force-stop {gc.PKG}", check=False)
    time.sleep(1.0)
    gc.launch_case(dev, "hi")
    time.sleep(8.0)
    nodes = nodes_of(dev)
    if verbose:
        print("== chat screen")
        show(nodes)
    btn = next((n for n in nodes if "ettings" in (n["desc"] + n["text"])), None)
    if btn is None:
        print("!! no settings entry found on the chat screen")
        return False
    print(f"== tapping settings @ {btn['cx']},{btn['cy']} ({btn['desc']!r}{btn['text']!r})")
    dev.tap(btn["cx"], btn["cy"])
    time.sleep(3.0)
    nodes = nodes_of(dev)
    if verbose:
        print("== settings dialog")
        show(nodes, limit=80)
    return any("Max token" in (n["text"] or "") for n in nodes)


def find_max_tokens_row(nodes: list[dict]) -> tuple[dict | None, dict | None]:
    """(label node, value field node) for the Max tokens NumberSliderRow."""
    label = next((n for n in nodes if (n["text"] or "").strip().startswith("Max token")), None)
    if label is None:
        return None, None
    cands = [
        n for n in nodes
        if NUM.fullmatch((n["text"] or "").strip())
        and abs(n["cy"] - label["cy"]) < 160
        and n["cx"] > label["cx"]
    ]
    cands.sort(key=lambda n: (abs(n["cy"] - label["cy"]), -n["cx"]))
    return label, (cands[0] if cands else None)


def read_value(dev: gc.Dev) -> tuple[str, str]:
    nodes = nodes_of(dev)
    label, field = find_max_tokens_row(nodes)
    return ((label["text"].strip() if label else ""), (field["text"].strip() if field else ""))


def set_value(dev: gc.Dev, value: int) -> bool:
    nodes = nodes_of(dev)
    label, field = find_max_tokens_row(nodes)
    if label is None or field is None:
        print(f"!! Max tokens row not found (label={bool(label)} field={bool(field)})")
        show(nodes, limit=80)
        return False
    print(f"== Max tokens row label={label['text']!r} field={field['text']!r} "
          f"@ {field['cx']},{field['cy']}")
    dev.tap(field["cx"], field["cy"])
    time.sleep(1.2)
    # Replace the field contents: move to end, then delete past the old digits.
    dev.sh("input keyevent 123", check=False)          # KEYCODE_MOVE_END
    for _ in range(10):
        dev.sh("input keyevent 67", check=False)       # KEYCODE_DEL
    dev.sh(f"input text {value}", check=False)
    time.sleep(0.8)
    dev.sh("input keyevent 111", check=False)          # ESCAPE hides the IME, keeps the dialog
    time.sleep(1.2)
    got_label, got = read_value(dev)
    print(f"== after typing: {got_label!r} field={got!r}")
    # Save / Done if the dialog has one; otherwise the value is already committed to the state map.
    nodes = nodes_of(dev)
    btn = next((n for n in nodes
                if (n["text"] or "").strip() in {"Save", "Done", "OK", "Apply"}), None)
    if btn is not None:
        print(f"== tapping {btn['text']!r} @ {btn['cx']},{btn['cy']}")
        dev.tap(btn["cx"], btn["cy"])
    else:
        print("== no Save/Done button; pressing BACK to dismiss the dialog")
        dev.back()
    time.sleep(2.0)
    return True


def long_prompt_case() -> dict:
    cases = [json.loads(l) for l in CASES.read_text().splitlines() if l.strip()]
    return max(cases, key=lambda c: len(gc.build_prompt(c)))


def watch(dev: gc.Dev, prompt: str, secs: int, shot: str = "") -> str:
    """Launch a prompt and return the harness's own stop_reason vocabulary.

    Deliberately the same names the capture harness uses (``done`` / ``input_too_long`` /
    ``engine_error`` / ``agent_ran`` / ``timeout``), so a ladder result is directly comparable
    with a scored run's ``stop_reason`` column instead of needing a translation table.
    """
    print(f"== launching a {len(prompt)}-char prompt (~{len(prompt) / gc.CHARS_PER_TOKEN:.0f} tok)")
    gc.launch_case(dev, prompt)
    t0 = time.time()
    while time.time() - t0 < secs:
        time.sleep(15)
        calls = gc.extract_calls(dev.dump_ui())
        txt = calls["text"]
        el = int(time.time() - t0)
        fail = gc.classify_failure(txt)
        if fail:
            m = gc.RE_INPUT_TOO_LONG.search(txt) or gc.RE_ENGINE_ERROR.search(txt)
            snippet = txt[max(0, m.start() - 60): m.start() + 140].replace("\n", " ")
            print(f"    t={el}s {fail}: ...{snippet}...")
            verdict = fail
            break
        if calls["intents"] or calls["js_calls"] or calls["skills_loaded"]:
            # A tool call proves the long prompt was accepted and processed.
            print(f"    t={el}s agent ran: intents={calls['intents']} js={calls['js_calls']}")
            verdict = "agent_ran"
            break
        if calls["send_node"] and calls["send_enabled"] and el >= gc.MIN_COMPLETION_S and txt.strip():
            print(f"    t={el}s answered without a tool call ({len(txt)}c)")
            verdict = "done"
            break
        print(f"    t={el}s text={len(txt)}c send={calls['send_enabled']}")
    else:
        verdict = "timeout"
    if shot:
        dev.screenshot(Path(shot))
        print(f"== screenshot {shot}")
    return verdict


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--set", type=int, default=0, help="value to type into the Max tokens field")
    ap.add_argument("--read", action="store_true")
    ap.add_argument("--long", type=int, default=0,
                    help="seconds to watch a long prompt for (180 is the ladder default: 3 min x 3 rungs + cold starts stays inside one 20-min lock)")
    ap.add_argument("--ladder", default="",
                    help="comma-separated maxTokens values, highest first: try each in the UI, "
                         "keep the first that sticks AND does not raise an engine error on a real "
                         "long prompt, then print the verdict. One lock, one command.")
    ap.add_argument("--shot", default="")
    ap.add_argument("--probe-tokens", type=int, default=10000,
                    help="upper bound on the probe prompt's size in tokens (default 10000); the "
                         "probe is shortened to the candidate's own input budget when that is less")
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    gc._pin_env()
    dev = gc.Dev(gc.find_serial())
    print(f"== device {dev.serial} {dev.date()} {dev.health()}")

    if args.read or args.set:
        if not open_settings(dev, verbose=args.verbose):
            # Take the evidence shot before bailing: the dialog is on screen even when its label
            # could not be matched (this build does not expose "Max token" as node text, which is
            # why every read so far returned 5), and the screenshot is what documents item 3.
            if args.shot:
                dev.screenshot(Path(args.shot))
                print(f"== screenshot {args.shot}")
            print("== MAXTOKENS_VALUE unknown (model-settings dialog not detected)")
            return 5
        label, val = read_value(dev)
        print(f"== BEFORE {label!r} = {val!r}")
        # Machine-readable, for callers that must gate on the value (run_slices.sh checks the
        # device cap against the run's budget). The human lines above are for the log.
        print(f"== MAXTOKENS_VALUE {val or 'unknown'}")
        if args.shot:
            dev.screenshot(Path(args.shot))
        if args.set:
            if not set_value(dev, args.set):
                return 6
            # Re-open from a cold app to prove the value persisted, not just the live state.
            if not open_settings(dev, verbose=False):
                print("!! could not re-open the dialog to verify")
                return 7
            label, val = read_value(dev)
            print(f"== AFTER  {label!r} = {val!r}")
            shot = args.shot or str(HERE / "logs" / f"maxtokens_{args.set}.png")
            dev.screenshot(Path(shot))
            print(f"== screenshot {shot}")
            if val != str(args.set):
                print(f"!! value did not stick (wanted {args.set})")
                return 8

    if args.ladder:
        # The slider is only half the answer: maxNumTokens is the *total* sequence budget, so a
        # value the UI accepts can still make the engine fail to allocate. Each candidate is
        # therefore set, read back from a cold app, then exercised with a real transcript that is
        # (a) comfortably over the previous cap - otherwise the run proves nothing - and (b) small
        # enough to finish, because the point is to find the highest usable cap, not to benchmark
        # prefill. Elapsed seconds to the first tool call is recorded: that is what decides how
        # many cases fit in a 20-minute slice.
        import select_cases as sc

        case = long_prompt_case()
        full = gc.build_prompt(case)
        probe_tokens = max(args.probe_tokens, 0)
        results = []
        for raw in [v.strip() for v in args.ladder.split(",") if v.strip()]:
            want = int(raw)
            budget_tok = want - sc.SYSTEM_PROMPT_TOKENS - sc.OUTPUT_RESERVE_TOKENS
            if budget_tok <= 0:
                print(f"== {want}: not a usable cap (input budget {budget_tok})")
                continue
            take = min(budget_tok - 500, probe_tokens) if probe_tokens else budget_tok
            budget_chars = int(take * sc.CHARS_PER_TOKEN)
            if not open_settings(dev, verbose=False):
                print(f"== {want}: could not open settings")
                break
            label, val = read_value(dev)
            if not set_value(dev, want):
                print(f"== {want}: set failed (was {val!r})")
                continue
            if not open_settings(dev, verbose=False):
                print(f"== {want}: could not re-open to verify")
                continue
            _, val = read_value(dev)
            if val != str(want):
                print(f"== {want}: did not stick (reads {val!r})")
                continue
            prompt = full[:budget_chars]
            nl = prompt.rfind("\n")
            prompt = prompt[:nl] if nl > len(prompt) // 2 else prompt
            shot = str(HERE / "logs" / f"maxtokens_{want}.png")
            t0 = time.time()
            verdict = watch(dev, prompt, args.long or 300, shot)
            results.append({"value": want, "stuck": True, "prompt_chars": len(prompt),
                            "prompt_tokens_est": round(len(prompt) / sc.CHARS_PER_TOKEN),
                            "verdict": verdict, "elapsed_s": round(time.time() - t0, 1),
                            "shot": shot})
            print(f"== {want}: stuck, {len(prompt)} chars, {verdict}, "
                  f"{results[-1]['elapsed_s']}s")
            if verdict in ("done", "agent_ran"):
                break                      # accepted and processed: this is the value to keep
            # input_too_long: the prompt was too big for this value.
            # engine_error: the value makes the engine fail to allocate.
            # timeout: accepted but never finished a probe prompt this small.
            # All three mean "not this value"; the ladder is ordered highest-first, so keep going.
            continue
        (HERE / "logs" / "maxtokens_ladder.json").write_text(json.dumps(results, indent=1) + "\n")
        print("== ladder written to bench/gallery/logs/maxtokens_ladder.json")

    if args.long and not args.ladder:
        # In ladder mode each candidate already exercises a real long transcript, so the standalone
        # long-prompt watch would just be a second, redundant pass under the same lock.
        case = long_prompt_case()
        print(f"== longest case {case['id']} ({len(gc.build_prompt(case))} chars)")
        v = watch(dev, gc.build_prompt(case), args.long,
                  args.shot and str(Path(args.shot).with_name("maxtokens_longprompt.png")) or "")
        print(f"== long-prompt verdict: {v}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
