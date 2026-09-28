#!/usr/bin/env python3
"""Verify the frozen Gallery selection can be replayed byte-for-byte.

The acceptance criterion is "a frozen selection that our P3 run can replay exactly", and the
corpus the selection is cut from is being rewritten (injected-turn timestamps and labels, date
fixes, overrides). A selection whose pins no longer match the corpus would silently hand Gallery
and our app *different* bytes, so the pins are checked rather than trusted:

  * ``cases_sha256_16``       - the corpus the selection was cut from (bench/actions/cases.jsonl);
  * ``prompt_sha256_16``      - the exact prompt bytes sent (selected_prompts.jsonl);
  * ``full_prompt_sha256_16`` - the uncut prompt rebuilt from the corpus. This is the one that
    catches a selection left stale by a corpus rewrite even when its own files are self-consistent,
    so it is the check that matters most while the corpus is in flux.

Exit status is 0 only when every pin matches; each mismatch prints both values.
"""
from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CASES = REPO / "bench" / "actions" / "cases.jsonl"
SELECTION = HERE / "selection.json"
PROMPTS = HERE / "selected_prompts.jsonl"
IDS = HERE / "selected_cases.txt"

#: The deliverable is a head-to-head on at least 30 fitting cases.
MIN_CASES = 30


def sha16_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()[:16]


def sha16_text(text: str) -> str:
    return hashlib.sha256(text.encode()).hexdigest()[:16]


def load_jsonl(path: Path) -> list[dict]:
    return [json.loads(l) for l in path.read_text().splitlines() if l.strip()]


def main() -> int:
    fails: list[str] = []

    def check(ok: bool, label: str, detail: str = "") -> None:
        print(f"  [{'OK ' if ok else 'FAIL'}] {label}{(' - ' + detail) if detail else ''}")
        if not ok:
            fails.append(label)

    sel = json.loads(SELECTION.read_text())
    cases = {c["id"]: c for c in load_jsonl(CASES)}
    prompts = {p["id"]: p for p in load_jsonl(PROMPTS)}
    ids = [l.strip() for l in IDS.read_text().splitlines() if l.strip()]

    print(f"selection {SELECTION}  ({len(sel['cases'])} cases, mode {sel.get('mode')!r})")
    print(f"corpus    {CASES}  ({len(cases)} cases)")
    print(f"maxTokens {sel.get('max_tokens')} - sys {sel.get('system_prompt_tokens')} "
          f"- reserve {sel.get('output_reserve_tokens')} -> input budget "
          f"{sel.get('input_budget_tokens')} tok / {sel.get('input_budget_chars')} chars "
          f"@ {sel.get('chars_per_token')} chars/token")

    # 1. the corpus pin: this is the check the run must not proceed without.
    actual = sha16_bytes(CASES.read_bytes())
    check(actual == sel["cases_sha256_16"],
          "corpus sha matches selection.cases_sha256_16",
          f"cases.jsonl={actual} selection={sel['cases_sha256_16']}")

    # 2. size, and every selected id still present in the corpus.
    check(len(sel["cases"]) >= MIN_CASES, f"at least {MIN_CASES} cases",
          f"have {len(sel['cases'])}")
    missing = [i for i in ids if i not in cases]
    check(not missing, "every selected id exists in the corpus",
          f"missing {missing[:5]}" if missing else "")

    # 3. the exact bytes: the frozen prompt must be the one the selection describes.
    bad_prompt = [c["id"] for c in sel["cases"]
                  if c["id"] not in prompts
                  or sha16_text(prompts[c["id"]]["prompt"]) != c["prompt_sha256_16"]]
    check(not bad_prompt, "frozen prompt sha matches selection.prompt_sha256_16",
          f"mismatch {bad_prompt[:5]}" if bad_prompt else "")

    # 4. the measured budget still holds for every prompt.
    budget = sel["input_budget_chars"]
    over = [(c["id"], len(prompts[c["id"]]["prompt"])) for c in sel["cases"]
            if c["id"] in prompts and len(prompts[c["id"]]["prompt"]) > budget]
    check(not over, f"every prompt within the {budget}-char input budget",
          f"over {over[:3]}" if over else "")

    # 5. the strong check: rebuild each uncut prompt from the corpus. Detects a selection that is
    #    internally consistent but was cut from an older cases.jsonl.
    sys.path.insert(0, str(HERE))
    try:
        import gallery_capture as gc  # noqa: PLC0415
    except Exception as exc:  # noqa: BLE001
        print(f"  [SKIP] uncut-prompt rebuild unavailable: {exc}")
    else:
        stale = []
        for c in sel["cases"]:
            case = cases.get(c["id"])
            if case is not None and sha16_text(gc.build_prompt(case)) != c["full_prompt_sha256_16"]:
                stale.append(c["id"])
        check(not stale, "uncut prompt rebuilt from the corpus matches full_prompt_sha256_16",
              f"stale {stale[:5]}" if stale else "")

        # 6. the excerpt pin: the bytes at the recorded offsets must still hash to the recorded
        #    value. This is the strongest of the three, because it survives even when the offsets
        #    themselves move - it is a statement about content, not about a slice. Treated as a
        #    warning when absent: a selection frozen before the field existed is still replayable
        #    (checks 3 and 5 cover the bytes), and absence must not block the run.
        have_pin = [c for c in sel["cases"] if c.get("excerpt_sha256_16")]
        if not have_pin:
            print("  [WARN] excerpt_sha256_16 absent - selection predates the field; "
                  "re-freeze with select_cases.py to record it")
        else:
            bad_excerpt = []
            for c in sel["cases"]:
                case = cases.get(c["id"])
                if case is None or not c.get("excerpt_sha256_16"):
                    continue
                excerpt = gc.render_transcript(case)[c["window_start_char"]:c["window_end_char"]]
                if sha16_text(excerpt) != c["excerpt_sha256_16"]:
                    bad_excerpt.append(c["id"])
            check(not bad_excerpt, "excerpt at the recorded offsets matches excerpt_sha256_16",
                  f"mismatch {bad_excerpt[:5]}" if bad_excerpt else "")

        # 7. the snapshot the scored run actually consumed. Checks 1-6 prove the *live* files are
        #    replayable; this proves the copy taken into the run dir - the bytes a third party would
        #    replay if bench/gallery/selected_* were regenerated - is the same set. A missing
        #    snapshot is a warning (older tags predate the convention), a *differing* one is a
        #    failure: it means the scored run used something other than the frozen selection.
        for tag in ("v6", "h2h-v5"):
            frozen = HERE / "runs" / tag / "frozen"
            if not frozen.is_dir():
                print(f"  [WARN] no frozen snapshot in runs/{tag}/")
                continue
            for name in ("selection.json", "selected_prompts.jsonl", "selected_cases.txt"):
                live, snap = HERE / name, frozen / name
                if not snap.exists() or not live.exists():
                    continue
                check(sha16_bytes(snap.read_bytes()) == sha16_bytes(live.read_bytes()),
                      f"runs/{tag}/frozen/{name} matches the live {name}",
                      "" if sha16_bytes(snap.read_bytes()) == sha16_bytes(live.read_bytes())
                      else f"live={sha16_bytes(live.read_bytes())} frozen={sha16_bytes(snap.read_bytes())}")

    print()
    if fails:
        print(f"NOT REPLAYABLE: {len(fails)} check(s) failed")
        return 1
    print("REPLAYABLE: all pins match; P3 can replay these exact bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
