#!/usr/bin/env python3
"""Generate the bench/actions eval set (120 text + 30 audio cases).

Text cases: an excerpt of MeetingBank / AMI / QMSum with action requests and
distractors injected by the generator model (`wbuddy/deepseek-v4.1-flash`). The
model returns *relative* date phrases plus the utterance that carries them; the
deterministic resolver in ``actions_spec.resolve_datetime`` turns those phrases
into absolute ISO instants against the case's fixed ``recording_datetime``. Every
case records which phrase resolved how, so a reviewer can check the arithmetic by
hand. The model never sees or computes an absolute date.

Audio cases: SLURP test clips (real human speech, real intent labels) spliced into
a window of real AMI / MeetingBank audio at recorded offsets. Ground truth comes
from the SLURP annotation slots resolved against the anchor plus the splice offset.

  uv run --with pyarrow bench/actions/generate.py --text 120 --audio 30
"""
from __future__ import annotations

import argparse
import copy
import json
import random
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import actions_spec as spec  # noqa: E402
import llm  # noqa: E402
import sources  # noqa: E402

HERE = Path(__file__).resolve().parent
DATA = HERE / "data"
EXTRACTED = DATA / "extracted"
CLIPS_DIR = EXTRACTED / "slurp_clips"
AUDIO_DIR = EXTRACTED / "audio"

SEED = 20260927
#: Transcript characters handed to a model in one call. The longest case (3 h at
#: 150 wpm) is ~130k characters, so this is a guard rail, not a working limit.
MAX_TRANSCRIPT_CHARS = 200_000

#: Case-count plan. ``buckets`` are excerpt-length targets in minutes; each bucket
#: is filled from the sources that can actually supply that length.
BUCKETS = [(10, 30), (30, 60), (60, 120), (120, 180)]

#: Total injected action slots. 9 types x 16-17 slots gives every action type well
#: above the plan's coverage floor, and 150 slots over 120 cases means 90 cases
#: carry one request and 30 carry two.
TOTAL_ACTION_SLOTS = 150

AUDIO_CASE_MIN_S = 480
AUDIO_CASE_MAX_S = 1500
AUDIO_SPLICE_MARGIN_S = 45
#: Generator re-rolls for a plan whose injections failed validation. Each attempt
#: is a fresh model sample (the cache tag carries the attempt), so a case that is
#: merely unlucky rather than impossible gets another draw.
TEXT_ATTEMPTS = 3

SMS_NUMBERS = [
    "+1-415-555-0143", "+1-415-555-0198", "+1-206-555-0117", "+1-206-555-0164",
    "+1-312-555-0172", "+1-617-555-0139", "+1-503-555-0185", "+1-408-555-0126",
]
EMAILS = [
    "sarah.chen@northwind.example", "d.okafor@northwind.example",
    "m.rossi@harborlight.example", "j.tanaka@harborlight.example",
    "p.novak@civicworks.example", "l.mbeki@civicworks.example",
    "a.fischer@blueriver.example", "r.delgado@blueriver.example",
]

ACTION_TYPES_FOR_INJECTION = [
    "calendar_event", "email_draft", "sms_draft", "reminder",
    "contact", "alarm_timer", "maps", "share",
]

# --------------------------------------------------------------------------- #
# Planning
# --------------------------------------------------------------------------- #


@dataclass
class CasePlan:
    case_id: str
    modality: str
    source: str
    excerpt: sources.Excerpt
    action_types: list[str]
    n_negatives: int
    recording_datetime: str
    recording_datetime_source: str
    duration_s: float
    duration_source: str
    audio: dict | None = None
    plan_note: str | None = None
    #: Bumped when a failed plan is re-rolled. The LLM response cache is keyed on
    #: the request body plus this tag, so attempt 0 always replays the first draw
    #: and attempt N forces a genuinely fresh sample.
    attempt: int = 0


def _bucket_of(minutes: float) -> tuple[int, int] | None:
    for low, high in BUCKETS:
        if low <= minutes < high:
            return low, high
    return None


def _synthetic_anchor(rng: random.Random) -> tuple[str, str]:
    """QMSum publishes no date; assign one from a fixed deterministic sequence."""
    base = datetime(2024, 3, 4, 9, 0)  # a Monday
    anchor = base + timedelta(days=rng.randrange(0, 120), minutes=rng.randrange(0, 8) * 60)
    return anchor.strftime(spec.ISO_FMT), "synthetic-fixed-sequence"


def plan_text_cases(count: int) -> list[CasePlan]:
    rng = random.Random(SEED)
    ami = sources.ami_excerpts()
    mb = [e for e in sources.meetingbank_excerpts() if _bucket_of(e.duration_s / 60)]
    qm = sources.qmsum_excerpts()

    # AMI is only 9 real meetings; split each into windows so the 10-30 and 30-60
    # buckets get real-timed excerpts instead of one case per meeting.
    ami_short = sources.ami_windows(ami, target_s=22 * 60, count=40, min_s=10 * 60)
    ami_med = sources.ami_windows(ami, target_s=45 * 60, count=14, min_s=30 * 60)
    ami_long = [e for e in ami if 60 <= e.duration_s / 60 < 120]

    pools: dict[str, dict[tuple[int, int], list]] = {
        "AMI": {
            (10, 30): ami_short,
            (30, 60): ami_med,
            (60, 120): ami_long,
        },
        "MeetingBank": {b: [e for e in mb if _bucket_of(e.duration_s / 60) == b] for b in BUCKETS},
        "QMSum": {b: [e for e in qm if _bucket_of(e.duration_s / 60) == b] for b in BUCKETS},
    }

    # Source mix per bucket, sized to what each corpus can supply.
    allocation = {
        (10, 30): [("AMI", 14), ("MeetingBank", 12), ("QMSum", 10)],
        (30, 60): [("AMI", 10), ("MeetingBank", 14), ("QMSum", 10)],
        (60, 120): [("AMI", 4), ("MeetingBank", 14), ("QMSum", 10)],
        (120, 180): [("MeetingBank", 22)],
    }

    # Action slots: cycle the 8 injected types so every type appears ~19 times.
    slots: list[str] = []
    while len(slots) < TOTAL_ACTION_SLOTS:
        cycle = ACTION_TYPES_FOR_INJECTION[:]
        rng.shuffle(cycle)
        slots.extend(cycle)
    slots = slots[:TOTAL_ACTION_SLOTS]

    # 90 single-request cases and 30 two-request cases.
    per_case: list[list[str]] = []
    cursor = 0
    for i in range(count):
        take = 2 if i % 4 == 3 and cursor + 2 <= len(slots) else 1
        per_case.append(slots[cursor : cursor + take])
        cursor += take
    while cursor < len(slots):  # top up if the pattern under-consumed
        per_case[-1].append(slots[cursor])
        cursor += 1

    plans: list[CasePlan] = []
    index = 0
    for bucket in BUCKETS:
        for source, howmany in allocation[bucket]:
            pool = pools[source][bucket]
            for _ in range(howmany):
                if index >= count:
                    break
                excerpt = pool[rng.randrange(len(pool))]
                if source == "QMSum":
                    anchor, anchor_source = _synthetic_anchor(rng)
                else:
                    anchor, anchor_source = excerpt.recording_datetime, (
                        "ami-meetings-xml" if source == "AMI" else "meetingbank-uid-date+18:00"
                    )
                prefix = {"AMI": "ami", "MeetingBank": "mb", "QMSum": "qm"}[source]
                plans.append(
                    CasePlan(
                        case_id=f"{prefix}-{index + 1:03d}",
                        modality="text",
                        source=source,
                        excerpt=excerpt,
                        action_types=per_case[index],
                        n_negatives=1 if rng.random() < 0.30 else (2 if rng.random() < 0.20 else 0),
                        recording_datetime=anchor,
                        recording_datetime_source=anchor_source,
                        duration_s=round(excerpt.duration_s, 1),
                        duration_source=excerpt.duration_source,
                        plan_note=excerpt.note,
                    )
                )
                index += 1
            if index >= count:
                break
        if index >= count:
            break

    # Guarantee every injected action type is covered even if the random shuffle
    # left a type short.
    seen: dict[str, int] = {}
    for plan in plans:
        for atype in plan.action_types:
            seen[atype] = seen.get(atype, 0) + 1
    for atype in ACTION_TYPES_FOR_INJECTION:
        while seen.get(atype, 0) < 12:
            plan = plans[rng.randrange(len(plans))]
            plan.action_types.append(atype)
            seen[atype] = seen.get(atype, 0) + 1
    return plans


def _bed_key(source: str, uid: str, audio_path: str) -> str:
    """Stable identifier for a source bed, matching ``case["audio"]["source_bed"]``.

    MeetingBank beds are identified by MP3 filename; AMI beds by excerpt uid (the
    audio file is a derived ``ami_<uid>.wav``, so the filename is not stable).
    """
    return uid if source == "SLURP+AMI" else Path(audio_path).name


def plan_audio_cases(count: int, existing_windows: set[tuple[str, float]] | None = None) -> list[CasePlan]:
    """Plan ``count`` audio cases over the AMI + MeetingBank beds.

    ``existing_windows`` holds the ``(bed filename, window start)`` pairs already
    present in the output file. Case ids are positional, so a re-run must not
    renumber the cases it already wrote: a bed whose window is already on disk
    gets a ``b`` suffix instead of shadowing the existing id.
    """
    existing_windows = existing_windows or set()
    rng = random.Random(SEED + 1)
    ami = sources.ami_excerpts()
    beds: list[tuple[str, sources.Excerpt]] = []
    for ex in ami:
        if ex.audio_path:
            beds.append(("SLURP+AMI", ex))
    mb_audio = _meetingbank_audio_index()
    for uid, (audio_path, meeting_start) in sorted(mb_audio.items()):
        beds.append((
            "SLURP+MeetingBank",
            sources.Excerpt(
                source="MeetingBank", uid=uid, recording_datetime=meeting_start,
                duration_s=0.0, duration_source="audio-timestamps", turns=[],
                license="CC-BY-NC-SA-4.0",
                url=f"https://huggingface.co/datasets/huuuyeah/MeetingBank_Audio ({uid})",
                audio_path=audio_path,
            ),
        ))

    # Interleave so both corpora are spread across the whole audio subset rather
    # than AMI filling the first nine cases.
    ordered: list[tuple[str, sources.Excerpt]] = []
    ai = mi = 0
    ami_beds = [b for b in beds if b[0] == "SLURP+AMI"]
    mb_beds = [b for b in beds if b[0] == "SLURP+MeetingBank"]
    while len(ordered) < count and (ai < len(ami_beds) or mi < len(mb_beds)):
        if mi < len(mb_beds):
            ordered.append(mb_beds[mi])
            mi += 1
        if ai < len(ami_beds) and len(ordered) < count:
            ordered.append(ami_beds[ai])
            ai += 1
        if ai >= len(ami_beds) and mi >= len(mb_beds):
            break

    # The corpora hold 9 AMI beds + 20 MeetingBank MP3s, so a 30-case request runs
    # out of distinct beds one short. Reuse a bed rather than shrink the subset: the
    # case window is a random slice of the file, so a repeat draws different audio
    # and different splices. Appending (never reordering) keeps the RNG stream of
    # the existing plans byte-identical.
    reuse_i = 0
    while len(ordered) < count and mb_beds:
        ordered.append(mb_beds[reuse_i % len(mb_beds)])
        reuse_i += 1

    plans: list[CasePlan] = []
    for i, (source, bed) in enumerate(ordered):
        if source == "SLURP+MeetingBank":
            # The MP3 dump ships no transcript timeline, so the window is a slice of
            # the file; the anchor keeps the real recording date from the filename.
            duration = _mp3_duration(bed.audio_path)
            span = min(AUDIO_CASE_MAX_S, max(AUDIO_CASE_MIN_S, duration - 120))
            window_start = rng.uniform(0, max(0.0, duration - span - 30))
        else:
            span = min(AUDIO_CASE_MAX_S, max(AUDIO_CASE_MIN_S, bed.duration_s - 90))
            window_start = rng.uniform(0, max(0.0, bed.duration_s - span - 30))
            span = min(span, bed.duration_s - window_start)
        case_id = f"audio-{i + 1:03d}"
        if (_bed_key(source, bed.uid, bed.audio_path), round(window_start, 2)) in existing_windows:
            case_id = f"audio-{i + 1:03d}b"
        plans.append(
            CasePlan(
                case_id=case_id,
                modality="audio",
                source=source,
                excerpt=bed,
                action_types=[],
                n_negatives=0,
                recording_datetime=bed.recording_datetime,
                recording_datetime_source="ami-meetings-xml"
                if source == "SLURP+AMI"
                else "meetingbank-audio-filename-date+18:00",
                duration_s=0.0,
                duration_source="audio-timestamps",
                audio={"path": bed.audio_path, "window_start_s": round(window_start, 2)},
            )
        )
    return plans


#: MP3 filename -> 2-digit date fields. ``council_010421_2022101V.mp3`` is
#: MMDDYY then an item id; ``briefing_031317V.mp3`` is MMDDYY then a marker.
_MB_AUDIO_RE = re.compile(r"^[A-Za-z]+_(\d{2})(\d{2})(\d{2})")

#: The MeetingBank audio dump ships one ZIP per city; the MP3s are extracted to
#: ``data/raw/mp3/`` on first use (1.36 GB, gitignored with the rest of ``data/``).
MB_MP3_DIR = DATA / "raw" / "mp3"


def _ensure_mp3(name: str) -> Path | None:
    """Extract one MP3 from the Seattle ZIP if it is not on disk yet."""
    target = MB_MP3_DIR / name
    if target.exists():
        return target
    import zipfile

    zip_path = DATA / "raw" / "Seattle-mp3-1.zip"
    if not zip_path.exists():
        return None
    MB_MP3_DIR.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path) as zf:
        member = next((i for i in zf.infolist() if Path(i.filename).name == name), None)
        if member is None:
            return None
        with zf.open(member) as src, target.open("wb") as dst:
            while True:
                block = src.read(1 << 20)
                if not block:
                    break
                dst.write(block)
    return target


def _mp3_duration(rel_path: str) -> float:
    path = _ensure_mp3(Path(rel_path).name)
    if path is None:
        return 0.0
    return sources.wav_seconds(path)


def _meetingbank_audio_index() -> dict[str, tuple[str, str]]:
    """MP3 filename -> (relative path, recording start ISO) for the Seattle dump."""
    import zipfile

    zip_path = DATA / "raw" / "Seattle-mp3-1.zip"
    if not zip_path.exists():
        return {}
    index: dict[str, tuple[str, str]] = {}
    with zipfile.ZipFile(zip_path) as zf:
        for info in zf.infolist():
            name = Path(info.filename).name
            if not name.endswith(".mp3"):
                continue
            m = _MB_AUDIO_RE.match(name)
            if not m:
                continue
            month, day, year = (int(x) for x in m.groups())
            try:
                when = datetime(2000 + year, month, day, *sources.MEETINGBANK_START)
            except ValueError:
                continue
            index[name] = (f"data/raw/mp3/{name}", when.strftime(spec.ISO_FMT))
    return index


# --------------------------------------------------------------------------- #
# Text case generation
# --------------------------------------------------------------------------- #

GENERATOR_SYSTEM = """You build evaluation cases for a meeting-assistant that turns recordings into phone actions.

You are given a real meeting transcript excerpt and must inject realistic requests that a
participant could make, plus distractors that must NOT become actions.

HARD RULES
1. You may only use these date/time forms in injected utterances: {date_forms}
2. Never write an absolute date, a year, or an ISO timestamp. Relative phrases only.
3. Every argument value you return must be stated in the utterance you attach it to:
   a calendar title's words, an email address, a phone number, a place name, a contact
   name must all appear literally in that utterance. A listener who heard only that
   utterance must be able to fill in the argument.
4. Requests must fit the meeting's topic and speakers. Use the real speaker labels shown
   in the transcript.
5. Distractors are action-shaped but must not be requests: questions about the past,
   hypotheticals, what a third party already did, or idle chatter. They must not contain
   a request to schedule, send, remind, call, navigate or share.
6. Output JSON only."""

GENERATOR_USER = """RECORDING START (local time): {anchor}

TRANSCRIPT ({n_turns} turns, {minutes:.0f} minutes, source {source}, id {uid}):
{transcript}

TASK
1. Write {n_points} summary key points: short factual claims a correct summary must contain
   (decisions, numbers, owners, deadlines). No meta-commentary, no "the transcript".
2. Inject exactly {n_actions} request utterance(s), one per required action type, in this
   order: {action_types}
   For each, choose an insertion point (after_turn = index of the transcript turn it
   follows, 0..{n_turns}), pick a speaker label that is plausible for that turn, and write
   the spoken utterance. Then give the action's arguments.
   For every datetime argument, return the phrase, not a timestamp:
     calendar_event -> begin_phrase, optional end_phrase (default: one hour later)
     reminder       -> due_phrase
     alarm_timer    -> time_phrase (a clock time the alarm fires; the label is optional)
3. Write {n_negatives} distractor utterance(s) with kind in
   [query, hypothetical, third-party, already-done, past-reference, chatter].

ARGUMENT CONTRACTS (argument names are fixed)
{contracts}

Return JSON:
{{"summary_key_points": ["..."],
  "injections": [
    {{"after_turn": 12, "speaker": "ES2002a_A", "utterance": "...",
      "action": {{"type": "calendar_event", "arguments": {{"title": "...", "begin_phrase": "next Tuesday at 3pm", "end_phrase": "next Tuesday at 4pm", "location": "..."}}}}}}
  ],
  "negatives": [{{"after_turn": 30, "speaker": "ES2002a_B", "utterance": "...", "kind": "query"}}]}}"""

CONTRACTS: dict[str, str] = {
    "calendar_event": "calendar_event: title (string), begin_phrase, end_phrase, location (optional)",
    "email_draft": "email_draft: extra_email (a full email address, written out in the utterance), "
    "extra_subject (string), extra_text (the body, 1-3 sentences)",
    "sms_draft": "sms_draft: phone_number (digits spoken or read out in the utterance), sms_body",
    "reminder": "reminder: title, message, due_phrase, repeat_daily (true only if the utterance says every day)",
    "contact": "contact: name, plus phone_number or email if the utterance gives one",
    "alarm_timer": "alarm_timer: time_phrase, label (optional)",
    "maps": "maps: query (the place or destination name, as spoken), mode (drive|walk|transit|bike, optional)",
    "share": "share: text (the message to share), subject (optional)",
}


def _excerpt_transcript(excerpt: sources.Excerpt) -> tuple[str, int]:
    lines: list[str] = []
    for i, turn in enumerate(excerpt.turns):
        speaker = turn["speaker"] or "Speaker"
        text = turn["text"]
        if turn["start_s"] is not None:
            mm, ss = divmod(int(turn["start_s"]), 60)
            lines.append(f"[{i}] {speaker} ({mm:02d}:{ss:02d}): {text}")
        else:
            lines.append(f"[{i}] {speaker}: {text}")
    return "\n".join(lines), len(excerpt.turns)


def _word_overlap(needle: str, haystack: str) -> float:
    words = [w for w in re.findall(r"[a-z0-9']+", needle.lower()) if len(w) > 2]
    if not words:
        return 1.0
    hay = haystack.lower()
    return sum(1 for w in words if w in hay) / len(words)


def build_text_case(plan: CasePlan) -> tuple[dict | None, str]:
    """One generator call + deterministic resolution. Returns (case, status)."""
    anchor = datetime.strptime(plan.recording_datetime, spec.ISO_FMT)
    transcript, n_turns = _excerpt_transcript(plan.excerpt)
    truncated = len(transcript) > MAX_TRANSCRIPT_CHARS
    if truncated:
        transcript = transcript[:MAX_TRANSCRIPT_CHARS]
    contracts = "\n".join(CONTRACTS[t] for t in plan.action_types)
    messages = [
        {"role": "system", "content": GENERATOR_SYSTEM.format(date_forms=spec.DATE_FORMS_DOC)},
        {
            "role": "user",
            "content": GENERATOR_USER.format(
                anchor=plan.recording_datetime,
                transcript=transcript,
                n_turns=n_turns,
                minutes=plan.duration_s / 60,
                source=plan.source,
                uid=plan.excerpt.uid,
                n_points=min(6, max(3, len(plan.action_types) + 3)),
                n_actions=len(plan.action_types),
                action_types=", ".join(plan.action_types),
                n_negatives=plan.n_negatives,
                contracts=contracts,
            ),
        },
    ]
    try:
        payload, response = llm.complete_json(
            "generator", messages, temperature=0.5, max_tokens=4096,
            cache_tag=f"{plan.case_id}:{plan.recording_datetime}:{plan.attempt}",
        )
    except Exception as exc:  # noqa: BLE001
        return None, f"generator failed: {type(exc).__name__}: {exc}"
    if not isinstance(payload, dict):
        return None, "generator returned non-object"

    points = [str(p).strip() for p in (payload.get("summary_key_points") or []) if str(p).strip()]
    if len(points) < 3:
        return None, f"only {len(points)} summary key points"

    turns = [dict(t) for t in plan.excerpt.turns]
    if truncated:
        keep = len(turns)
        chars = 0
        for i, turn in enumerate(turns):
            chars += len(turn["text"]) + 20
            if chars > MAX_TRANSCRIPT_CHARS:
                keep = i
                break
        turns = turns[:keep]

    actions: list[dict] = []
    drops: list[str] = []
    for injection in payload.get("injections") or []:
        action, problem = _resolve_injection(injection, anchor, turns)
        if action is None:
            drops.append(problem)
            continue
        atype = action["type"]
        if plan.action_types and atype not in plan.action_types:
            drops.append(f"{atype} was not requested")
            continue
        actions.append(action)
        after = max(0, min(int(injection.get("after_turn") or 0), len(turns)))
        turns.insert(
            after,
            {
                "speaker": injection.get("speaker") or None,
                "start_s": None,
                "end_s": None,
                "text": str(injection.get("utterance", "")).strip(),
                "injected": True,
            },
        )
    if len(actions) < len(plan.action_types):
        return None, f"only {len(actions)}/{len(plan.action_types)} injections usable: {drops}"

    negatives: list[dict] = []
    for negative in (payload.get("negatives") or [])[: plan.n_negatives or 0]:
        text = str(negative.get("utterance", "")).strip()
        if len(text.split()) < 4:
            continue
        after = max(0, min(int(negative.get("after_turn") or 0), len(turns)))
        turns.insert(
            after,
            {
                "speaker": negative.get("speaker") or None,
                "start_s": None,
                "end_s": None,
                "text": text,
                "injected": True,
            },
        )
        negatives.append(
            {
                "utterance": text,
                "kind": negative.get("kind") or "chatter",
                "speaker": negative.get("speaker") or None,
                "start_s": None,
                "slurp_id": None,
            }
        )

    # summarize is always expected: the pipeline always produces a summary.
    actions.insert(
        0,
        {
            "type": "summarize",
            "arguments": {"key_points": points},
            "evidence": {"utterance": "(always-on pipeline output)", "speaker": None, "start_s": None},
        },
    )
    case = {
        "id": plan.case_id,
        "source": plan.source,
        "modality": "text",
        "recording_datetime": plan.recording_datetime,
        "recording_datetime_source": plan.recording_datetime_source,
        "duration_s": plan.duration_s,
        "duration_source": plan.duration_source,
        "transcript": turns,
        "audio": None,
        "expected": {"summary_key_points": points[:8], "actions": actions},
        "negatives": negatives,
        "provenance": {
            "license": plan.excerpt.license,
            "url": plan.excerpt.url,
            "generator": {
                "model": response.get("route") or "wbuddy/deepseek-v4.1-flash",
                "request_id": response.get("id"),
                "seed_plan": f"seed={SEED} slots={','.join(plan.action_types)}",
            },
            "verifier": None,
            "splice_source": None,
        },
        "notes": _case_notes(plan, truncated, drops),
    }
    return case, "ok"


def _resolve_injection(
    injection: dict, anchor: datetime, turns: list[dict]
) -> tuple[dict | None, str]:
    action = injection.get("action") or {}
    atype = action.get("type")
    if atype not in spec.ACTION_SPEC or atype == "summarize":
        return None, f"bad action type {atype!r}"
    utterance = str(injection.get("utterance", "")).strip()
    if len(utterance.split()) < 5:
        return None, "utterance too short"
    raw = dict(action.get("arguments") or {})
    args: dict = {}
    evidence: dict = {"utterance": utterance, "speaker": injection.get("speaker") or None, "start_s": None}

    def resolve(field_name: str, phrase_field: str, default_minutes: int | None = None, prefix: str = "") -> bool:
        phrase = str(raw.get(phrase_field, "") or "").strip()
        if not phrase and default_minutes is None:
            return False
        if not phrase:
            resolved = (anchor + timedelta(minutes=default_minutes or 0)).strftime(spec.ISO_FMT)
            args[field_name] = resolved
            evidence[f"{prefix}date_phrase"] = None
            evidence[f"{prefix}date_source"] = "anchor+default"
            return True
        if _word_overlap(phrase, utterance) < 0.5 and phrase.lower() not in utterance.lower():
            return False
        resolved = spec.resolve_datetime(phrase, anchor)
        if resolved is None:
            return False
        args[field_name] = resolved["datetime"]
        # Each resolved field gets its own evidence keys: begin and end used to
        # share one dict, so the end phrase silently overwrote the begin phrase.
        evidence[f"{prefix}date_phrase"] = phrase
        evidence[f"{prefix}date_source"] = resolved["date_source"]
        evidence[f"{prefix}time_source"] = resolved["time_source"]
        return True

    def set_end_from_begin() -> None:
        """End the event an hour after it starts.

        Called only when no end phrase was spoken, and re-derived whenever the
        begin instant is corrected, so the interval can never end before it
        begins.
        """
        begin = spec.parse_iso(args["begin_time"])
        if begin is None:
            return
        args["end_time"] = (begin + timedelta(hours=1)).strftime(spec.ISO_FMT)
        evidence["end_default"] = "begin+1h"

    if atype == "calendar_event":
        title = str(raw.get("title", "")).strip()
        if not title or _word_overlap(title, utterance) < 0.6:
            return None, "calendar title not stated in the utterance"
        args["title"] = title
        if not resolve("begin_time", "begin_phrase"):
            return None, "calendar begin phrase unusable"
        end_phrase = str(raw.get("end_phrase", "") or "").strip()
        if end_phrase:
            if not resolve("end_time", "end_phrase", prefix="end_"):
                return None, "calendar end phrase unusable"
        else:
            set_end_from_begin()
        for optional in ("location", "description"):
            value = str(raw.get(optional, "") or "").strip()
            if value and (optional == "location" or _word_overlap(value, utterance) >= 0.5):
                args[optional] = value
    elif atype == "email_draft":
        address = str(raw.get("extra_email", "")).strip()
        if "@" not in address or address.lower() not in utterance.lower():
            return None, "email address not stated verbatim"
        args["extra_email"] = address
        args["extra_subject"] = str(raw.get("extra_subject", "")).strip() or "Follow-up from the meeting"
        args["extra_text"] = str(raw.get("extra_text", "")).strip() or utterance
    elif atype == "sms_draft":
        number = str(raw.get("phone_number", "")).strip()
        digits = re.sub(r"\D", "", number)
        if len(digits) < 7 or digits not in re.sub(r"\D", "", utterance):
            return None, "phone number not stated in the utterance"
        args["phone_number"] = number
        args["sms_body"] = str(raw.get("sms_body", "")).strip() or utterance
    elif atype == "reminder":
        title = str(raw.get("title", "")).strip()
        if not title or _word_overlap(title, utterance) < 0.6:
            return None, "reminder title not stated in the utterance"
        args["title"] = title
        args["message"] = str(raw.get("message", "")).strip() or title
        if not resolve("due_datetime", "due_phrase"):
            return None, "reminder due phrase unusable"
        if raw.get("repeat_daily"):
            args["repeat_daily"] = True
    elif atype == "contact":
        name = str(raw.get("name", "")).strip()
        if not name or _word_overlap(name, utterance) < 0.5:
            return None, "contact name not stated in the utterance"
        args["name"] = name
        for optional in ("phone_number", "email"):
            value = str(raw.get(optional, "") or "").strip()
            if value and value.lower() in utterance.lower():
                args[optional] = value
    elif atype == "alarm_timer":
        if not resolve("datetime", "time_phrase"):
            return None, "alarm time phrase unusable"
        moment = spec.parse_iso(args["datetime"])
        args["hour"], args["minute"] = moment.hour, moment.minute
        label = str(raw.get("label", "") or "").strip()
        if label:
            args["label"] = label
    elif atype == "maps":
        query = str(raw.get("query", "")).strip()
        if not query or _word_overlap(query, utterance) < 0.5:
            return None, "maps query not stated in the utterance"
        args["query"] = query
        mode = str(raw.get("mode", "") or "").strip().lower()
        if mode in ("drive", "walk", "transit", "bike"):
            args["mode"] = mode
    elif atype == "share":
        text = str(raw.get("text", "")).strip()
        if not text:
            return None, "empty share text"
        args["text"] = text
        subject = str(raw.get("subject", "") or "").strip()
        if subject:
            args["subject"] = subject

    action_out = {"type": atype, "arguments": args, "evidence": evidence}
    problems = spec.validate_action(action_out)
    if problems:
        return None, f"{atype}: {problems[0]}"
    return action_out, "ok"


def _case_notes(plan: CasePlan, truncated: bool, drops: list[str]) -> str | None:
    bits: list[str] = []
    if plan.plan_note:
        bits.append(plan.plan_note)
    if plan.duration_source == "estimated-150wpm":
        bits.append("duration estimated from word count at 150 wpm (corpus publishes no timing)")
    if truncated:
        bits.append(f"transcript truncated to {MAX_TRANSCRIPT_CHARS} characters")
    if drops:
        bits.append("dropped injections: " + "; ".join(drops))
    return "; ".join(bits) or None


# --------------------------------------------------------------------------- #
# Audio case generation
# --------------------------------------------------------------------------- #


def _slurp_action(clip: dict, anchor: datetime) -> tuple[dict | None, str]:
    """SLURP label slots -> one action, resolved against the anchor instant."""
    atype = spec.SLURP_INTENT_TO_ACTION.get(clip["intent"])
    if not atype:
        return None, "intent has no action mapping"
    slots = spec.parse_slurp_annotation(clip["annotation"])
    sentence = clip["sentence"]
    args: dict = {}
    evidence = {
        "utterance": sentence,
        "speaker": None,
        "start_s": None,
        "slurp_id": clip["slurp_id"],
    }

    def slot(*names: str) -> str:
        for name in names:
            if name in slots:
                value = spec.clean_slot_value(slots[name])
                if value:
                    return value
        return ""

    def resolve(phrase: str) -> dict | None:
        return spec.resolve_datetime(phrase, anchor) if phrase else None

    def date_phrase() -> str:
        return f"{slot('date')} {slot('time')}".strip()

    if atype == "calendar_event":
        title = slot("event_name")
        if not title:
            return None, "no event_name slot"
        begin = resolve(date_phrase())
        if begin is None:
            return None, f"no resolvable date/time in {date_phrase()!r}"
        args = {
            "title": title.title(),
            "begin_time": begin["datetime"],
            "end_time": (spec.parse_iso(begin["datetime"]) + timedelta(hours=1)).strftime(spec.ISO_FMT),
        }
        evidence.update(date_phrase=date_phrase(), date_source=begin["date_source"])
        # SLURP annotates one instant, never an end; the interval is derived so a
        # reviewer can see it was not spoken.
        evidence["end_default"] = "begin+1h"
    elif atype == "email_draft":
        contact = slot("person", "contact", "email_address", "relation")
        if not contact:
            return None, "no person/contact slot"
        address = slot("email_address") or contact
        args = {
            "extra_email": address
            if "@" in address
            else f"{re.sub(r'[^a-z0-9]+', '.', address)}@example.com",
            "extra_subject": slot("subject", "event_name") or f"About {contact}",
            "extra_text": sentence,
        }
    elif atype == "reminder":
        title = slot("list_name", "event_name", "item") or "Reminder"
        due = resolve(date_phrase())
        if due is None:
            return None, f"no resolvable date/time in {date_phrase()!r}"
        args = {"title": title.title(), "message": sentence, "due_datetime": due["datetime"]}
        evidence.update(date_phrase=date_phrase(), date_source=due["date_source"])
    elif atype == "contact":
        name = slot("person", "contact", "business_name", "email_address")
        if not name:
            return None, "no person/contact slot"
        args = {"name": name.title()}
        if "@" in name:
            args["email"] = name
        else:
            address = slot("email_address")
            if address and "@" in address:
                args["email"] = address
        phone = slot("phone_number")
        if phone:
            args["phone_number"] = phone
    elif atype == "alarm_timer":
        phrase = slot("time") or slot("date")
        if not phrase:
            return None, "no time slot"
        moment = resolve(phrase)
        source = moment["date_source"] if moment else None
        if moment is None:
            # "wake me up in thirty minutes" / "get me up in half an hour" is a
            # duration, not a clock time: the alarm fires at anchor + N.
            moment = spec.resolve_duration(phrase, anchor)
            source = moment["date_source"] if moment else None
        if moment is None:
            return None, f"no resolvable clock time or duration in {phrase!r}"
        parsed = spec.parse_iso(moment["datetime"])
        args = {"hour": parsed.hour, "minute": parsed.minute, "datetime": moment["datetime"]}
        evidence.update(date_phrase=phrase, date_source=source)
    elif atype == "maps":
        query = slot("place_name", "business_name", "business_type")
        if not query:
            return None, "no place/business slot"
        args = {"query": query.title()}
    elif atype == "share":
        subject = slot("content_type", "media_type", "business_name") or "Update"
        args = {"text": sentence, "subject": subject}
    else:
        return None, f"{atype} has no SLURP argument mapping"

    action = {"type": atype, "arguments": args, "evidence": evidence}
    problems = spec.validate_action(action)
    if problems:
        return None, problems[0]
    return action, "ok"


def _ensure_clip_files() -> None:
    CLIPS_DIR.mkdir(parents=True, exist_ok=True)


def build_audio_case(plan: CasePlan, rng: random.Random) -> tuple[dict | None, str]:
    import numpy as np

    bed = plan.audio or {}
    bed_path = HERE / bed["path"]
    if not bed_path.exists():
        bed_path = DATA / "raw" / Path(bed["path"]).name
    if not bed_path.exists():
        return None, f"bed audio missing: {bed['path']}"

    window_start = float(bed["window_start_s"])
    if plan.source == "SLURP+AMI":
        span = plan.excerpt.duration_s - window_start - 30
        span = min(AUDIO_CASE_MAX_S, max(AUDIO_CASE_MIN_S, span))
    else:
        span = float(rng.uniform(600, 1500))
    span = round(span, 2)

    audio, sample_rate = _decode_pcm(bed_path, window_start, span)
    if not audio.size:
        return None, "empty bed window"

    clips = _load_clip_pool()
    if len(clips) < 40:
        return None, f"only {len(clips)} usable SLURP clips"

    # The model only ever learns ``recording_datetime`` (the case start), so every
    # spliced request is resolved against that same instant. Validating each
    # candidate here is what makes the ground truth exact: a clip whose slots the
    # resolver cannot turn into a well-formed action is simply not a candidate.
    anchor = datetime.strptime(plan.recording_datetime, spec.ISO_FMT)
    action_pool: list[dict] = []
    for clip in clips:
        if clip["role"] != "action":
            continue
        action, _problem = _slurp_action(clip, anchor)
        if action is not None:
            action_pool.append({**clip, "_action": action})
    distractor_pool = [c for c in clips if c["role"] == "distractor"]
    if len(action_pool) < 2:
        return None, f"only {len(action_pool)} resolvable action clips at {plan.recording_datetime}"

    want_actions = min(rng.randint(2, 3), len(action_pool))
    want_distractors = rng.randint(1, 2)
    taken_offsets: list[float] = []
    taken_ids: set[str] = set()
    picked_actions = _place_clips(
        rng, action_pool, want_actions, span, sample_rate, audio.size, taken_offsets, taken_ids
    )
    picked_distractors = _place_clips(
        rng, distractor_pool, want_distractors, span, sample_rate, audio.size, taken_offsets, taken_ids
    )
    if len(picked_actions) < 2:
        return None, "fewer than two action clips could be placed"
    picked = picked_actions + picked_distractors

    splices: list[dict] = []
    expected_actions: list[dict] = []
    negatives: list[dict] = []
    for clip in sorted(picked, key=lambda c: c["offset_s"]):
        pcm, _rate = sources.wav_pcm(clip["wav"])
        samples = np.frombuffer(pcm, dtype="<i2")
        start = int(clip["offset_s"] * sample_rate)
        end = min(audio.size, start + samples.size)
        if end - start < samples.size:
            samples = samples[: end - start]
        audio[start:end] = samples
        splices.append(
            {
                "slurp_id": clip["slurp_id"],
                "offset_s": clip["offset_s"],
                "duration_s": clip["duration_s"],
                "sentence": clip["sentence"],
                "intent": clip["intent"],
                "role": clip["role"],
            }
        )
        if clip["role"] == "action":
            action = copy.deepcopy(clip["_action"])
            action["evidence"]["start_s"] = clip["offset_s"]
            expected_actions.append(action)
        else:
            negatives.append(
                {
                    "utterance": clip["sentence"],
                    "kind": "slurp-distractor",
                    "speaker": None,
                    "start_s": clip["offset_s"],
                    "slurp_id": clip["slurp_id"],
                }
            )

    AUDIO_DIR.mkdir(parents=True, exist_ok=True)
    out_path = AUDIO_DIR / f"{plan.case_id}.wav"
    _write_wav(out_path, audio, sample_rate)

    case = {
        "id": plan.case_id,
        "source": plan.source,
        "modality": "audio",
        "recording_datetime": plan.recording_datetime,
        "recording_datetime_source": plan.recording_datetime_source,
        "duration_s": round(audio.size / sample_rate, 2),
        "duration_source": "audio-timestamps",
        "transcript": [],
        "audio": {
            "path": str(out_path.relative_to(HERE)),
            "sample_rate": sample_rate,
            "source_bed": plan.excerpt.uid,
            "bed_offset_s": window_start,
            "splices": splices,
        },
        "expected": {
            "summary_key_points": [],
            "actions": expected_actions,
        },
        "negatives": negatives,
        "provenance": {
            "license": f"bed: {plan.excerpt.license}; SLURP clips: CC-BY-4.0",
            "url": plan.excerpt.url,
            "generator": {
                "model": "deterministic-splice",
                "request_id": None,
                "seed_plan": f"seed={SEED + 1}",
            },
            "verifier": None,
            "splice_source": "SLURP test split (yhfang/slurp_dataset_audio_subset + qmeeus/slurp labels)",
        },
        "notes": (
            "end-to-end audio case: the model sees only the audio. Ground truth is the SLURP "
            "intent label resolved against the case's recording_datetime (the moment the model is "
            "told the recording started); the splice offset is recorded in audio.splices for "
            "auditing but does not shift the date anchor. Summary key points are empty and "
            "unscored for audio cases - the spliced request is the graded part."
        ),
    }
    return case, "ok"


def _decode_pcm(path: Path, start_s: float, span_s: float):
    import numpy as np

    proc = subprocess.run(
        [
            "ffmpeg", "-v", "error", "-ss", f"{start_s:.2f}", "-t", f"{span_s:.2f}",
            "-i", str(path), "-ac", "1", "-ar", "16000", "-f", "s16le", "-",
        ],
        capture_output=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(proc.stderr.decode()[:300])
    return np.frombuffer(proc.stdout, dtype="<i2").copy(), 16000


def _write_wav(path: Path, samples, sample_rate: int) -> None:
    import wave

    with wave.open(str(path), "wb") as fh:
        fh.setnchannels(1)
        fh.setsampwidth(2)
        fh.setframerate(sample_rate)
        fh.writeframes(samples.astype("<i2").tobytes())


_CLIP_POOL: list[dict] | None = None


def _load_clip_pool() -> list[dict]:
    """Decode the candidate SLURP clips to 16 kHz WAV once and cache on disk."""
    global _CLIP_POOL
    if _CLIP_POOL is not None:
        return _CLIP_POOL
    _ensure_clip_files()
    clips = sources.slurp_clips(
        intents=set(spec.SLURP_INTENT_TO_ACTION) | set(spec.SLURP_DISTRACTOR_INTENTS),
        min_duration_s=0.4,
        max_duration_s=12.0,
    )
    pool: list[dict] = []
    for clip in clips:
        atype = spec.SLURP_INTENT_TO_ACTION.get(clip["intent"])
        is_action = atype is not None
        if not is_action and clip["intent"] not in spec.SLURP_DISTRACTOR_INTENTS:
            continue
        wav_path = CLIPS_DIR / f"{clip['slurp_id']}.wav"
        if not wav_path.exists():
            try:
                wav_path.write_bytes(sources.decode_flac_to_wav(clip["bytes"]))
            except Exception:  # noqa: BLE001
                continue
        pool.append(
            {
                "slurp_id": clip["slurp_id"],
                "sentence": clip["sentence"],
                "annotation": clip["annotation"],
                "intent": clip["intent"],
                "duration_s": clip["duration_s"],
                "role": "action" if is_action else "distractor",
                "wav": wav_path.read_bytes(),
            }
        )
    _CLIP_POOL = pool
    return pool


def _place_clips(
    rng: random.Random,
    pool: list[dict],
    count: int,
    span: float,
    sample_rate: int,
    bed_samples: int,
    taken_offsets: list[float],
    taken_ids: set[str],
) -> list[dict]:
    """Pick ``count`` distinct clips and give each a non-overlapping offset.

    ``taken_offsets``/``taken_ids`` are shared across the action and distractor
    draws so two splices never land on top of each other or reuse one clip.
    """
    if count <= 0 or not pool:
        return []
    low = AUDIO_SPLICE_MARGIN_S
    high = max(low + 30, span - AUDIO_SPLICE_MARGIN_S)
    available = [c for c in pool if c["slurp_id"] not in taken_ids]
    rng.shuffle(available)
    picked: list[dict] = []
    for clip in available:
        if len(picked) == count:
            break
        for _ in range(40):
            offset = rng.uniform(low, high)
            if any(abs(offset - o) <= 25 for o in taken_offsets):
                continue
            start = int(offset * sample_rate)
            if start + int(clip["duration_s"] * sample_rate) > bed_samples:
                continue
            picked.append({**clip, "offset_s": round(offset, 2)})
            taken_offsets.append(offset)
            taken_ids.add(clip["slurp_id"])
            break
    return picked


# --------------------------------------------------------------------------- #
# Driver
# --------------------------------------------------------------------------- #


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--text", type=int, default=120)
    ap.add_argument("--audio", type=int, default=30)
    ap.add_argument("--out", type=Path, default=HERE / "cases.jsonl")
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--only", choices=["text", "audio"], default=None)
    args = ap.parse_args()

    started = time.time()
    existing: list[dict] = []
    if args.out.exists():
        existing = [json.loads(line) for line in args.out.read_text().splitlines() if line.strip()]
    have_text = {c["id"] for c in existing if c["modality"] == "text"}
    have_audio = {c["id"] for c in existing if c["modality"] == "audio"}

    text_plans = plan_text_cases(args.text) if args.only != "audio" else []
    # A bed is identified by its window, not its id: a repeated bed is a legitimate
    # new case, but the same window is the same audio and must not be regenerated.
    have_audio_windows = {
        (str(c["audio"].get("source_bed") or ""),
         round(float(c["audio"].get("bed_offset_s") or 0.0), 2))
        for c in existing
        if c["modality"] == "audio" and c.get("audio")
    }
    audio_plans = plan_audio_cases(args.audio, have_audio_windows) if args.only != "text" else []
    # Drop the plans already on disk: the ``b`` suffix exists only so a genuinely
    # new window can be added without renumbering, never to re-add an old one.
    audio_plans = [
        p
        for p in audio_plans
        if (_bed_key(p.source, p.excerpt.uid, p.excerpt.audio_path or ""),
            round(float((p.audio or {}).get("window_start_s") or 0.0), 2)) not in have_audio_windows
    ]
    # Deterministic plan order: case ids are assigned positionally by the planner,
    # and the retry pass must re-visit the same plans in the same sequence.
    text_plans.sort(key=lambda p: p.case_id)
    print(f"planned {len(text_plans)} text + {len(audio_plans)} audio cases", flush=True)

    cases: list[dict] = list(existing)
    failures: list[str] = []

    if text_plans:
        todo = [p for p in text_plans if p.case_id not in have_text]
        for attempt in range(TEXT_ATTEMPTS):
            if not todo:
                break
            if attempt:
                for plan in todo:
                    plan.attempt = attempt
                print(f"retrying {len(todo)} text plans (attempt {attempt})", flush=True)
            with ThreadPoolExecutor(max_workers=args.workers) as pool:
                results = list(pool.map(build_text_case, todo))
            retry: list[CasePlan] = []
            for plan, (case, status) in zip(todo, results):
                if case is None:
                    retry.append(plan)
                else:
                    cases.append(case)
            todo = retry
        failures.extend(f"{p.case_id}: exhausted {TEXT_ATTEMPTS} generator attempts" for p in todo)
        text_ok = sum(1 for c in cases if c["modality"] == "text")
        print(f"text: {text_ok} ok, {len(todo)} failed ({time.time() - started:.0f}s)", flush=True)

    if audio_plans:
        rng = random.Random(SEED + 7)
        for plan in audio_plans:
            case, status = build_audio_case(plan, rng)
            if case is None:
                failures.append(f"{plan.case_id}: {status}")
            else:
                cases.append(case)
            print(f"  {plan.case_id}: {status}", flush=True)

    cases.sort(key=lambda c: (c["modality"] != "text", c["id"]))
    deduped: dict[str, dict] = {}
    for case in cases:
        deduped[case["id"]] = case
    cases = list(deduped.values())
    args.out.write_text("".join(json.dumps(c) + "\n" for c in cases))
    print(f"wrote {len(cases)} cases to {args.out} ({time.time() - started:.0f}s)", flush=True)
    if failures:
        (HERE / "generate_failures.txt").write_text("\n".join(failures) + "\n")
        print(f"{len(failures)} failures -> generate_failures.txt", flush=True)
    else:
        # A clean run must not leave a previous run's failure list behind to be
        # mistaken for the current state.
        (HERE / "generate_failures.txt").unlink(missing_ok=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
