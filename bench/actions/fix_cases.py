#!/usr/bin/env python3
"""Repair pass: bench/actions/cases.generated.jsonl (pristine generator output) -> cases.jsonl.

Reading from the generator output makes every run reproducible from source. Order:
  overrides  bench/actions/overrides.json (Adjudicator keep/fix/drop), plus MANUAL below.
  dates      re-resolve dated actions from the full spoken utterance with the fixed
             resolver ('next <weekday>' = following week; SLURP date slot kept when a
             time is spoken). time_source/date_source are always refreshed, so a spoken
             time is never mistaken for the 09:00 default.
  remind     a calendar_event whose utterance says 'remind me' becomes a reminder.
  unspoken   arguments whose value was never said become optional_args: the 09:00
             default time, the generator's begin+1h end_time, invented email addresses,
             'About X' / unspoken email and share subjects, unspoken maps mode.
  dup        byte-identical duplicate expected actions are dropped.
  leak       injected turns must look like their neighbours: no speaker where the source
             has none, a timestamp strictly between its neighbours where the source has
             them, and no raw AMI speaker ids ('EN2001a_E, ...') in the text.

Audio WAVs are not touched: splice loudness only affects the audio STT path.
Usage: /usr/bin/python3 bench/actions/fix_cases.py [--dry-run]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from collections import Counter
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import actions_spec as S  # noqa: E402

SOURCE = HERE / "cases.generated.jsonl"
CASES = HERE / "cases.jsonl"
OVERRIDES = HERE / "overrides.json"
CHANGES = HERE / "CHANGES.md"
DT_KEYS = ("begin_time", "datetime", "due_datetime")
# Spoken times the resolver cannot pin down: am/pm never said, or a recurring weekday.
AMBIGUOUS_TIME = {"audio-016": "'at three' without am/pm", "audio-024": "'on sundays' is recurring"}
_HOUR_WORD = r"(\d{1,2}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)"
CLOCK_TIME = re.compile(rf"\b{_HOUR_WORD}\s*o'?clock\b|\bat\s+{_HOUR_WORD}\b(?!:)", re.I)
DAY_PART = re.compile(r"\b(a\.?m\.?|p\.?m\.?|noon|midnight|morning|afternoon|evening|tonight|night)\b|\b\d{1,2}:\d{2}\b", re.I)
END_WORDS = re.compile(r"\b(until|till|lasting|ending|finish(es|ing)?|through)\b", re.I)
DICTATED = re.compile(r"\b(saying|that says|tell (him|her|them) that|telling)\b|\breply [a-z]+ to\b", re.I)
# 'post a tweet as follows: <body>' / 'saying <body>': the body is dictated. Otherwise share text
# is what the speaker named ('share the budget notes'), which a model can copy word for word.
SHARE_DICTATED = re.compile(r"\b(as follows|saying|that says)\b[:,]?\s+(?P<body>.+)$", re.I)
AMI_SPEAKER_ID = re.compile(r"\b[A-Z]{2}\d{4}[a-z]_[A-Z],?\s*")
REMIND_ME = re.compile(r"\bremind (me|it|us)\b|\breminder\b|\bnotif(y|ied|ication)\b", re.I)
MODE_WORDS = {"drive": r"\bdriv", "walk": r"\bwalk", "transit": r"\b(bus|train|transit|tube)\b",
              "bicycle": r"\b(bike|cycl)"}


def _drop_action(case: dict, type_: str) -> None:
    case["expected"]["actions"] = [a for a in case["expected"]["actions"] if a["type"] != type_]


def _email_to_contact(case: dict, type_: str) -> None:
    for a in case["expected"]["actions"]:
        if a["type"] == "email_draft":
            email = a["arguments"].get("extra_email")
            a["type"], a["arguments"] = "contact", {"name": "julie smith", "email": email}
            a["optional_args"] = ["email"]


def _calendar_to_alarm(case: dict, type_: str) -> None:
    for a in case["expected"]["actions"]:
        if a["type"] == "calendar_event":
            begin = datetime.fromisoformat(a["arguments"]["begin_time"])
            a["type"] = "alarm_timer"
            a["arguments"] = {"hour": begin.hour, "minute": begin.minute, "datetime": a["arguments"]["begin_time"]}
            a.pop("optional_args", None)


# Critic-found mislabels the adjudicator did not cover: (fn, arg, reason).
MANUAL = {
    "ami-044": (_drop_action, "contact", "the mobile number is the speaker's own, not Dave's"),
    "audio-026": (_email_to_contact, None, "'add a new email for julie smith' edits a contact"),
    "audio-015": (_calendar_to_alarm, None, "'wake me at six am thursday' asks for an alarm"),
    "qm-067": (_drop_action, "contact", "'Kirsty, could you give me a call' is addressed to Kirsty, not the assistant"),
}


def _optional(action: dict, *names: str) -> bool:
    opt = action.setdefault("optional_args", [])
    added = [n for n in names if n in action.get("arguments", {}) and n not in opt]
    opt.extend(added)
    if not opt:
        del action["optional_args"]
    return bool(added)


def _said(value, action: dict, case: dict, strict: bool = False) -> bool:
    """True if a string argument value occurs in what was spoken.

    Loose (default): every word of the value appears somewhere. Strict: the value itself
    appears, or it is short (<= 3 words) and all its words do; a long text whose words
    merely co-occur ('tweet' in 'post a tweet...') was not dictated."""
    if not isinstance(value, str) or not value:
        return True
    spoken = ((action.get("evidence") or {}).get("utterance") or "").lower()
    if not spoken:
        spoken = " ".join(t["text"] for t in case["transcript"]).lower()
    words = re.findall(r"[a-z0-9]+", value.lower())
    if value.lower() in spoken:
        return True
    if strict and (len(words) > 3 or len(words) == 1):
        return False
    return bool(words) and all(w in spoken for w in words)


def apply_overrides(case: dict, overrides: dict) -> str | None:
    o = overrides.get(case["id"])
    if o and o["verdict"] == "drop":
        return "drop"
    if o and o["verdict"] == "fix":
        summarize = [a for a in case["expected"]["actions"] if a["type"] == "summarize"]
        fixed = [json.loads(json.dumps(a)) for a in o["expected_actions"] if a["type"] != "summarize"]
        for a in fixed:  # unspoken args come back null, "" or absent: keep required ones, never score them
            required = S.ACTION_SPEC[a["type"]]["required"]
            blank = [k for k in required if a["arguments"].get(k) in (None, "")]
            a["arguments"] = {k: v for k, v in a["arguments"].items() if v not in (None, "")}
            said = ((a.get("evidence") or {}).get("utterance") or "").strip()
            a["arguments"].update({k: said for k in blank})  # schema needs a value; unscored below
            opt = (set(a.get("optional_args") or []) & set(a["arguments"])) | set(blank)
            a.pop("optional_args", None)
            if opt:
                a["optional_args"] = sorted(opt)
        case["expected"]["actions"] = summarize + fixed
    if case["id"] in MANUAL:
        fn, arg, _ = MANUAL[case["id"]]
        fn(case, arg)
    return "fix" if (o and o["verdict"] == "fix") or case["id"] in MANUAL else None


def fix_dates(case: dict) -> bool:
    anchor = datetime.fromisoformat(case["recording_datetime"])
    changed = False
    for a in case["expected"]["actions"]:
        ev = a.get("evidence") or {}
        args = a.get("arguments") or {}
        key = next((k for k in DT_KEYS if k in args), None)
        if not ev.get("date_phrase") or not key:
            continue
        # Resolve only the start: cut the utterance before its end ('... at 2pm, lasting until 3:30pm').
        utt = ev.get("utterance") or ""
        end_phrase = ev.get("end_date_phrase") or ""
        end_time = end_phrase.split(" at ")[-1] if " at " in end_phrase else ""
        cut = utt.lower().rfind(end_time.lower()) if end_time and end_time.lower() in utt.lower() else -1
        m = END_WORDS.search(utt)
        if m and (cut < 0 or m.start() < cut):
            cut = m.start()
        start_part = utt[:cut] if cut > 0 else utt
        r = S.resolve_datetime(start_part, anchor) or S.resolve_datetime(utt, anchor)
        if r and "end_time" in args and r["datetime"] == args["end_time"]:
            continue  # the resolver read the end time as the start: keep gold
        if r is None or S.is_absolute_date_source(ev.get("date_source")):
            continue  # unresolvable (e.g. 'in thirty minutes') or absolute: keep gold
        ev["date_source"], ev["time_source"] = r["date_source"], r["time_source"]
        old = args[key]
        if r["datetime"] == old:
            continue
        new = datetime.fromisoformat(r["datetime"])
        if "end_time" in args:
            dur = datetime.fromisoformat(args["end_time"]) - datetime.fromisoformat(old)
            args["end_time"] = (new + dur).isoformat(timespec="seconds")
        args[key] = r["datetime"]
        if "hour" in args:
            args["hour"], args["minute"] = new.hour, new.minute
        changed = True
    return changed


def fix_remind(case: dict) -> bool:
    changed = False
    for a in case["expected"]["actions"]:
        utt = (a.get("evidence") or {}).get("utterance") or ""
        if a["type"] == "calendar_event" and REMIND_ME.search(utt):
            args = a["arguments"]
            a["type"] = "reminder"
            a["arguments"] = {"title": args["title"], "message": args["title"], "due_datetime": args["begin_time"]}
            if "optional_args" in a:
                opt = ["due_datetime" if n == "begin_time" else n
                       for n in a.pop("optional_args") if n in ("title", "begin_time")]
                if opt:
                    a["optional_args"] = opt
            changed = True
    return changed


def fix_unspoken(case: dict) -> bool:
    changed = False
    for a in case["expected"]["actions"]:
        ev, args, t = a.get("evidence") or {}, a.get("arguments") or {}, a["type"]
        default_time = ev.get("time_source") in (None, "default-09:00")
        utt = ev.get("utterance") or ""
        no_day_part = bool(CLOCK_TIME.search(utt)) and not DAY_PART.search(utt)  # '3 o'clock': am or pm?
        if (ev.get("date_phrase") or t == "alarm_timer") and (default_time or no_day_part or case["id"] in AMBIGUOUS_TIME):
            changed |= _optional(a, *DT_KEYS, "end_time", "hour", "minute")
        # The generator wrote end phrases like 'tomorrow at 4pm' that nobody said.
        if "end_time" in args and not (ev.get("end_date_phrase") and _said(ev["end_date_phrase"], a, case)):
            changed |= _optional(a, "end_time")
        if t == "email_draft":
            addr = args.get("extra_email")
            text = " ".join(x["text"] for x in case["transcript"]).lower()
            if isinstance(addr, str) and addr.lower() not in text and not _said(addr, a, case):
                changed |= _optional(a, "extra_email")
            subj = args.get("extra_subject") or ""
            if subj.startswith("About ") or not _said(subj, a, case):
                changed |= _optional(a, "extra_subject")
            # A body nobody dictated is the generator's invention: never score it.
            if not DICTATED.search(utt):
                changed |= _optional(a, "extra_text")
        # Labels are paraphrased by any model; score only a label said word for word.
        if t == "alarm_timer" and args.get("label") and args["label"].lower() not in utt.lower():
            changed |= _optional(a, "label")
        if t == "share":
            if not re.search(r"\bsubject\b", utt, re.I):
                changed |= _optional(a, "subject")
            m = SHARE_DICTATED.search(utt)
            if m and len(m.group("body").split()) >= 3:  # dictated body: that is the text
                body = m.group("body").strip(" .,!?\"'")
                if args.get("text") != body:
                    args["text"], changed = body, True
                if "text" in (a.get("optional_args") or []):
                    a["optional_args"].remove("text")
                    if not a["optional_args"]:
                        del a["optional_args"]
                    changed = True
            elif case["id"].startswith("audio-") or not _said(args.get("text"), a, case, strict=True):
                # SLURP clips are the command itself ('send a complaint tweet'); nothing dictated.
                changed |= _optional(a, "text")
        if t == "maps" and "mode" in args:
            utt = (ev.get("utterance") or "").lower()
            if not re.search(MODE_WORDS.get(args["mode"], r"$^"), utt):
                changed |= _optional(a, "mode")
    return changed


def fix_dups(case: dict) -> bool:
    seen, out = set(), []
    for a in case["expected"]["actions"]:
        key = json.dumps([a["type"], a.get("arguments")], sort_keys=True)
        if key not in seen:
            seen.add(key)
            out.append(a)
    changed = len(out) != len(case["expected"]["actions"])
    case["expected"]["actions"] = out
    return changed


def fix_leak(case: dict) -> bool:
    turns = case["transcript"]
    orig = [t for t in turns if not t.get("injected")]
    if not orig or not any(t.get("injected") for t in turns):
        return False
    no_speaker = all(t["speaker"] is None for t in orig)
    timed = all(t["start_s"] is not None for t in orig)
    changed = False
    for i, t in enumerate(turns):
        if not t.get("injected"):
            continue
        text = AMI_SPEAKER_ID.sub("", t["text"])
        if text != t["text"]:
            t["text"], changed = text, True
        if no_speaker and t["speaker"] is not None:
            t["speaker"], changed = None, True
        if timed and t["start_s"] is None:
            prev = next((turns[j]["start_s"] for j in range(i - 1, -1, -1) if turns[j]["start_s"] is not None), None)
            nxt = next((turns[j]["start_s"] for j in range(i + 1, len(turns)) if turns[j]["start_s"] is not None), None)
            lo = prev if prev is not None else 0.0
            hi = nxt if nxt is not None else lo + 10.0
            t["start_s"] = round(lo + (hi - lo) / 2, 2)  # strictly between neighbours
            t["end_s"] = round(t["start_s"] + max(1.0, len(t["text"].split()) * 0.35), 2)
            changed = True
    for a in case["expected"]["actions"]:
        ev = a.get("evidence") or {}
        if ev.get("utterance"):
            ev["utterance"] = AMI_SPEAKER_ID.sub("", ev["utterance"])
    for n in case.get("negatives") or []:
        if n.get("utterance"):
            n["utterance"] = AMI_SPEAKER_ID.sub("", n["utterance"])
    return changed


def _check_order(cases: list) -> int:
    bad = 0
    for c in cases:
        starts = [t["start_s"] for t in c["transcript"]]
        if all(s is not None for s in starts):
            T = c["transcript"]
            bad += sum(1 for k, t in enumerate(T) if t.get("injected") and (
                (k > 0 and t["start_s"] < T[k - 1]["start_s"]) or (k + 1 < len(T) and t["start_s"] > T[k + 1]["start_s"])))
    return bad


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()
    tue = datetime(2026, 9, 29, 10, 0)
    assert S.resolve_datetime("next wednesday at 2pm", tue)["datetime"] == "2026-10-07T14:00:00"
    assert S.resolve_datetime("this wednesday at 2pm", tue)["datetime"] == "2026-09-30T14:00:00"

    src = SOURCE.read_bytes()
    before = {json.loads(l)["id"]: l for l in src.decode().splitlines() if l.strip()}
    overrides = json.loads(OVERRIDES.read_text()) if OVERRIDES.exists() else {}
    counts, out = Counter(), []
    for line in before.values():
        c = json.loads(line)
        verdict = apply_overrides(c, overrides)
        if verdict == "drop":
            counts["override_drop"] += 1
            continue
        if verdict:
            counts["override_fix"] += 1
        for name, fn in (("dates", fix_dates), ("remind", fix_remind), ("unspoken", fix_unspoken),
                         ("dup", fix_dups), ("leak", fix_leak)):
            if fn(c):
                counts[name] += 1
        out.append(c)

    order_bad = _check_order(out)
    assert order_bad == 0, f"{order_bad} injected turns out of timestamp order"
    lines = [json.dumps(c, ensure_ascii=False) for c in out]
    data = "".join(l + "\n" for l in lines).encode()
    changed = sorted(i for i in before if i not in {c["id"] for c in out}
                     or before[i] != next(l for c, l in zip(out, lines) if c["id"] == i))
    old_sha, new_sha = (hashlib.sha256(b).hexdigest()[:16] for b in (src, data))
    print(f"cases {len(out)}  changed {len(changed)}  {dict(counts)}  order_violations {order_bad}")
    print(f"sha source {old_sha} -> {new_sha}")
    if args.dry_run:
        return 0
    CASES.write_bytes(data)
    CHANGES.write_text(
        "# cases.jsonl changes\n\n"
        f"fix_cases.py: cases.generated.jsonl {old_sha} -> cases.jsonl {new_sha}; {len(out)} cases.\n\n"
        f"Per-fix changed-case counts: {dict(counts)}\n\n"
        "Manual fixes: " + "; ".join(f"{k}: {v[2]}" for k, v in MANUAL.items()) + "\n\n"
        f"Changed case ids ({len(changed)}): {', '.join(changed)}\n"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
