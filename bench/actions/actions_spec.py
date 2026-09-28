"""Shared spec for bench/actions: action types, argument shapes, date resolution.

Argument names mirror the Google AI Edge Gallery `IntentHandler` parameter shapes
(`com.google.ai.edge.gallery.intents`, Apache-2.0) so the eval set scores the exact
tool-call schema the app ports. Datetimes are ISO-8601 local naive
(``YYYY-MM-DDTHH:MM:SS``), which is already the format Gallery uses for
``CreateCalendarEventParams.begin_time``/``end_time``.

Used by generate.py (ground truth), verify.py (independent re-derivation) and
score.py (validity + accuracy). Keeping one table means all three agree on what a
well-formed call is.
"""
from __future__ import annotations

import re
from datetime import date, datetime, timedelta

# --------------------------------------------------------------------------- #
# Action types
# --------------------------------------------------------------------------- #

#: type -> {required, optional, types, datetime fields, Gallery provenance}
ACTION_SPEC: dict[str, dict] = {
    "summarize": {
        "required": [],
        "optional": ["key_points"],
        "types": {"key_points": list},
        "datetime": [],
        "gallery": "n/a: the summary is the always-on text output of the pipeline; the "
        "call itself carries no arguments, its content is graded by the summary rubric.",
    },
    "calendar_event": {
        "required": ["title", "begin_time", "end_time"],
        "optional": ["description", "location"],
        "types": {
            "title": str,
            "begin_time": str,
            "end_time": str,
            "description": str,
            "location": str,
        },
        "datetime": ["begin_time", "end_time"],
        "gallery": "CreateCalendarEventParams(title, description, begin_time, end_time) -> "
        "ACTION_INSERT on CalendarContract.Events.CONTENT_URI",
    },
    "email_draft": {
        "required": ["extra_email", "extra_subject", "extra_text"],
        "optional": [],
        "types": {"extra_email": str, "extra_subject": str, "extra_text": str},
        "datetime": [],
        "gallery": "SendEmailParams(extra_email, extra_subject, extra_text) -> ACTION_SEND "
        "mailto: (Gmail compose, never sent by the app)",
    },
    "sms_draft": {
        "required": ["phone_number", "sms_body"],
        "optional": [],
        "types": {"phone_number": str, "sms_body": str},
        "datetime": [],
        "gallery": "SendSmsParams(phone_number, sms_body) -> ACTION_SENDTO smsto:",
    },
    "reminder": {
        "required": ["title", "message", "due_datetime"],
        "optional": ["repeat_daily"],
        "types": {
            "title": str,
            "message": str,
            "due_datetime": str,
            "repeat_daily": bool,
        },
        "datetime": ["due_datetime"],
        "gallery": "ScheduleNotificationParams(title, message, hour, minute, year, month, day, "
        "repeat_daily): the ISO due_datetime is the canonical argument and the integer "
        "hour/minute/year/month/day fields are derived from it when scheduling.",
    },
    "contact": {
        "required": ["name"],
        "optional": ["phone_number", "email"],
        "types": {"name": str, "phone_number": str, "email": str},
        "datetime": [],
        "gallery": "ContactsContract insert (no Gallery intent exists; same one-tap-prefill tier)",
    },
    "alarm_timer": {
        "required": ["hour", "minute"],
        "optional": ["label", "datetime"],
        "types": {"hour": int, "minute": int, "label": str, "datetime": str},
        "datetime": ["datetime"],
        "gallery": "AlarmClock.ACTION_SET_ALARM with EXTRA_HOUR/EXTRA_MINUTES/EXTRA_SKIP_UI "
        "(silent execute tier); `datetime` carries the resolved ISO instant for audit",
    },
    "maps": {
        "required": ["query"],
        "optional": ["mode"],
        "types": {"query": str, "mode": str},
        "datetime": [],
        "gallery": "ACTION_VIEW geo:0,0?q=<query> (mode is one of drive|walk|transit|bike)",
    },
    "share": {
        "required": ["text"],
        "optional": ["subject"],
        "types": {"text": str, "subject": str},
        "datetime": [],
        "gallery": "ACTION_SEND type=text/plain",
    },
}

ACTION_TYPES: list[str] = list(ACTION_SPEC)

#: Fields whose value must parse as an ISO-8601 local datetime.
DATETIME_FIELDS = ("begin_time", "end_time", "due_datetime", "datetime")

ISO_FMT = "%Y-%m-%dT%H:%M:%S"

#: Argument accuracy tolerance. Calendar/reminder instants must land exactly on the
#: expected minute; a wrong day/hour/minute is a wrong answer, not a rounding error.
DATE_TOLERANCE_S = 0


def parse_iso(value: str) -> datetime | None:
    if not isinstance(value, str):
        return None
    for fmt in (ISO_FMT, "%Y-%m-%dT%H:%M", "%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M:%SZ"):
        try:
            return datetime.strptime(value.strip(), fmt)
        except ValueError:
            continue
    return None


def validate_action(action: dict) -> list[str]:
    """Return a list of schema violations; empty means the call is well formed."""
    problems: list[str] = []
    if not isinstance(action, dict):
        return ["action is not an object"]
    atype = action.get("type")
    if atype not in ACTION_SPEC:
        return [f"unknown action type {atype!r}"]
    spec = ACTION_SPEC[atype]
    args = action.get("arguments")
    if args is None:
        args = {}
    if not isinstance(args, dict):
        return [f"{atype}: arguments is not an object"]
    for field in spec["required"]:
        if field not in args or args[field] in ("", None):
            problems.append(f"{atype}: missing required argument {field!r}")
    for field, value in args.items():
        if field not in spec["types"]:
            problems.append(f"{atype}: unknown argument {field!r}")
            continue
        expected = spec["types"][field]
        if expected is bool:
            ok = isinstance(value, bool)
        elif expected is int:
            ok = isinstance(value, int) and not isinstance(value, bool)
        else:
            ok = isinstance(value, expected)
        if not ok:
            problems.append(
                f"{atype}: argument {field!r} should be {expected.__name__}, got {type(value).__name__}"
            )
    for field in spec["datetime"]:
        if field in args and args[field] not in (None, "") and parse_iso(args[field]) is None:
            problems.append(f"{atype}: argument {field!r} is not ISO-8601 (got {args[field]!r})")
    if atype == "alarm_timer":
        hour, minute = args.get("hour"), args.get("minute")
        if isinstance(hour, int) and not 0 <= hour <= 23:
            problems.append(f"alarm_timer: hour {hour} out of range")
        if isinstance(minute, int) and not 0 <= minute <= 59:
            problems.append(f"alarm_timer: minute {minute} out of range")
    if atype == "calendar_event":
        begin, end = parse_iso(args.get("begin_time", "")), parse_iso(args.get("end_time", ""))
        if begin and end and end < begin:
            problems.append("calendar_event: end_time precedes begin_time")
    return problems


# --------------------------------------------------------------------------- #
# Relative-date resolution
# --------------------------------------------------------------------------- #
#
# Ground truth must be exact, so the generator is only allowed to emit the date
# forms handled here (enforced by the prompt in generate.py) and the resolver
# turns them into absolute ISO instants against the case's recording_datetime.
# Every resolution records *how* it resolved, for audit in cases.json.

_WEEKDAYS = {
    "monday": 0,
    "tuesday": 1,
    "wednesday": 2,
    "thursday": 3,
    "friday": 4,
    "saturday": 5,
    "sunday": 6,
    "mon": 0,
    "tue": 1,
    "tues": 1,
    "wed": 2,
    "thu": 3,
    "thur": 3,
    "thurs": 3,
    "fri": 4,
    "sat": 5,
    "sun": 6,
}
_MONTHS = {
    "january": 1,
    "february": 2,
    "march": 3,
    "april": 4,
    "may": 5,
    "june": 6,
    "july": 7,
    "august": 8,
    "september": 9,
    "october": 10,
    "november": 11,
    "december": 12,
    "jan": 1,
    "feb": 2,
    "mar": 3,
    "apr": 4,
    "jun": 6,
    "jul": 7,
    "aug": 8,
    "sep": 9,
    "sept": 9,
    "oct": 10,
    "nov": 11,
    "dec": 12,
}

_TIME_HINT = {
    "morning": (9, 0),
    "afternoon": (14, 0),
    "evening": (19, 0),
    "night": (20, 0),
    "tonight": (20, 0),
}

#: Spelled-out hours. SLURP annotates clock times as words ("ten am", "six thirty
#: am"), and spoken requests in the transcripts do the same.
_WORD_HOURS = {
    "one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7,
    "eight": 8, "nine": 9, "ten": 10, "eleven": 11, "twelve": 12,
}
_WORD_MINUTES = {
    "oh five": 5, "ten": 10, "fifteen": 15, "twenty": 20, "twenty five": 25,
    "thirty": 30, "thirty five": 35, "forty": 40, "forty five": 45, "fifty": 50,
    "fifty five": 55,
}
_WORD_HOURS_RE = "|".join(_WORD_HOURS)
_WORD_MINUTES_RE = "|".join(sorted(_WORD_MINUTES, key=len, reverse=True))

#: Durations the resolver understands as "anchor + N".
_WORD_NUMBERS = {
    "a": 1, "an": 1, "one": 1, "two": 2, "three": 3, "four": 4, "five": 5,
    "six": 6, "seven": 7, "eight": 8, "nine": 9, "ten": 10, "fifteen": 15,
    "twenty": 20, "thirty": 30, "forty": 40, "forty five": 45, "sixty": 60,
}

#: Date forms the generator is allowed to use; kept in sync with resolve().
DATE_FORMS_DOC = (
    "today | tomorrow | yesterday | tonight | next week | in N days | in N weeks | "
    "in N hours | next <weekday> | this <weekday> | on <weekday> | <weekday> | "
    "<month> <day> | the <day>th | end of month | YYYY-MM-DD, optionally followed by "
    "'at <time>' where <time> is '3pm' | '3:30pm' | '15:00' | '3 o'clock' | 'noon' | "
    "'midnight' | 'morning' | 'afternoon' | 'evening' | 'night'"
)


def _extract_time(text: str) -> tuple[int, int, bool] | None:
    """Return (hour, minute, explicit) or None."""
    m = re.search(r"\b(\d{1,2}):(\d{2})\s*(am|pm)?\b", text)
    if m:
        hour, minute, mer = int(m.group(1)), int(m.group(2)), m.group(3)
        if mer == "pm" and hour < 12:
            hour += 12
        elif mer == "am" and hour == 12:
            hour = 0
        if 0 <= hour <= 23 and 0 <= minute <= 59:
            return hour, minute, True
    m = re.search(r"\b(\d{1,2})\s*(am|pm)\b", text)
    if m:
        hour, mer = int(m.group(1)), m.group(2)
        if mer == "pm" and hour < 12:
            hour += 12
        if mer == "am" and hour == 12:
            hour = 0
        if 0 <= hour <= 23:
            return hour, 0, True
    m = re.search(r"\b(\d{1,2})\s*o'?\s?clock\b", text)
    if m:
        hour = int(m.group(1))
        if 0 <= hour <= 23:
            return hour, 0, True
    m = re.search(r"\b(?:at|by|around|from)\s+(\d{1,2})\b(?!\s*(?:st|nd|rd|th|:|am|pm|%))", text)
    if m:
        hour = int(m.group(1))
        # Bare "at 3" in spoken requests is nearly always 3 pm in these corpora; the
        # generator prompt forbids the ambiguous 12-hour bare form for alarm times.
        if 1 <= hour <= 7:
            hour += 12
        if 0 <= hour <= 23:
            return hour, 0, True
    # Spelled-out clock times: "ten am", "six thirty am", "half past nine".
    m = re.search(rf"\b({_WORD_HOURS_RE})\s*({_WORD_MINUTES_RE})?\s*(am|pm)\b", text)
    if m:
        hour = _WORD_HOURS[m.group(1)]
        minute = _WORD_MINUTES.get(m.group(2) or "", 0)
        mer = m.group(3)
        if mer == "pm" and hour < 12:
            hour += 12
        elif mer == "am" and hour == 12:
            hour = 0
        return hour, minute, True
    # "six in the morning", "eight at night".
    m = re.search(rf"\b({_WORD_HOURS_RE})\s+(?:in\s+the\s+|at\s+|in\s+)?(morning|afternoon|evening|night)\b", text)
    if m:
        hour, part = _WORD_HOURS[m.group(1)], m.group(2)
        if part in ("afternoon", "evening") and hour < 12:
            hour += 12
        elif part == "night" and hour < 12:
            hour = 12 if hour == 12 else hour + 12
        elif part == "morning" and hour == 12:
            hour = 0
        return hour % 24, 0, True
    m = re.search(rf"\b({_WORD_HOURS_RE})\s+({_WORD_MINUTES_RE})\b", text)
    if m:
        return _WORD_HOURS[m.group(1)], _WORD_MINUTES[m.group(2)], True
    m = re.search(rf"\bhalf past ({_WORD_HOURS_RE})\b", text)
    if m:
        return _WORD_HOURS[m.group(1)], 30, True
    m = re.search(rf"\bquarter (?:past|after) ({_WORD_HOURS_RE})\b", text)
    if m:
        return _WORD_HOURS[m.group(1)], 15, True
    m = re.search(rf"\bquarter (?:to|before) ({_WORD_HOURS_RE})\b", text)
    if m:
        return (_WORD_HOURS[m.group(1)] - 1) % 24, 45, True
    if re.search(r"\bnoon\b", text):
        return 12, 0, True
    if re.search(r"\bmidnight\b", text):
        return 0, 0, True
    # "this afternoon at five" -> 17:00. A bare hour governed by a part-of-day word
    # must not fall through to the part-of-day default (which would give 14:00 and
    # silently ignore the spoken hour).
    m = re.search(
        rf"\b(?:in\s+the\s+|this\s+)?(morning|afternoon|evening|night)\b[^.?!]{{0,24}}?"
        rf"\b(?:at|around|by|about)\s+({_WORD_HOURS_RE}|\d{{1,2}})\b(?!\s*(?:st|nd|rd|th|:|am|pm))",
        text,
    )
    if m:
        part, raw = m.group(1), m.group(2)
        hour = _WORD_HOURS[raw] if raw in _WORD_HOURS else int(raw)
        if part in ("afternoon", "evening") and hour < 12:
            hour += 12
        elif part == "night" and hour < 12:
            hour += 12
        return hour % 24, 0, True
    for word, (hour, minute) in _TIME_HINT.items():
        if re.search(rf"\b{word}\b", text):
            return hour, minute, False
    return None


def _extract_date(text: str, anchor: datetime) -> tuple[date, str] | None:
    m = re.search(r"\b(\d{4})-(\d{2})-(\d{2})\b", text)
    if m:
        try:
            return date(int(m.group(1)), int(m.group(2)), int(m.group(3))), "explicit-iso"
        except ValueError:
            return None
    if re.search(r"\btomorrow\b", text):
        return (anchor + timedelta(days=1)).date(), "tomorrow"
    if re.search(r"\byesterday\b", text):
        return (anchor - timedelta(days=1)).date(), "yesterday"
    if re.search(r"\b(today|tonight)\b", text):
        return anchor.date(), "today"
    m = re.search(r"\bin\s+(\d+)\s*(day|days|week|weeks)\b", text)
    if m:
        n, unit = int(m.group(1)), m.group(2)
        if unit.startswith("day"):
            return (anchor + timedelta(days=n)).date(), f"in {n} days"
        return (anchor + timedelta(weeks=n)).date(), f"in {n} weeks"
    if re.search(r"\bnext\s+week\b", text):
        return (anchor + timedelta(days=7)).date(), "next week"
    if re.search(r"\bend\s+of\s+(the\s+)?month\b", text):
        nxt = (anchor.replace(day=28) + timedelta(days=4)).replace(day=1)
        return (nxt - timedelta(days=1)).date(), "end of month"
    m = re.search(
        r"\b(next|this|coming|on)?\s*(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|tues|wed|thu|thur|thurs|fri|sat|sun)\b",
        text,
    )
    if m:
        target = _WEEKDAYS[m.group(2)]
        delta = (target - anchor.weekday()) % 7
        if delta == 0:
            delta = 7
        if (m.group(1) or "") == "next":
            # "next <weekday>" is the occurrence in the *following* calendar week, not
            # the nearest upcoming one: said on a Tuesday, "next Wednesday" is +8 days.
            # "this <weekday>", "coming <weekday>" and a bare weekday stay nearest-upcoming.
            week_start = anchor.date() - timedelta(days=anchor.weekday())
            if anchor.date() + timedelta(days=delta) < week_start + timedelta(days=7):
                delta += 7
        return (anchor + timedelta(days=delta)).date(), f"{m.group(1) or ''} {m.group(2)}".strip()
    m = re.search(
        r"\b(january|february|march|april|may|june|july|august|september|october|november|december|"
        r"jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec)\.?\s+(\d{1,2})\b",
        text,
    )
    if m:
        month, day = _MONTHS[m.group(1)], int(m.group(2))
        year = anchor.year + (1 if (month, day) < (anchor.month, anchor.day) else 0)
        return date(year, month, day), f"{m.group(1)} {day}"
    m = re.search(r"\b(\d{1,2})\s*(?:st|nd|rd|th)\b", text)
    if m:
        day = int(m.group(1))
        if 1 <= day <= 31:
            year, month = anchor.year, anchor.month
            if day < anchor.day:
                month += 1
                if month == 13:
                    month, year = 1, year + 1
            try:
                return date(year, month, day), f"the {day}th"
            except ValueError:
                return None
    return None


_WORD_NUMBERS_RE = "|".join(sorted(_WORD_NUMBERS, key=len, reverse=True))

#: Bare durations ("in an hour", "half an hour", "thirty minutes") resolve to
#: anchor + N. A past-looking quantifier ("last ten minutes") is not actionable.
_DURATION_RE = re.compile(
    rf"\b(?:in\s+)?(?:(\d+)|({_WORD_NUMBERS_RE}))\s*(minutes?|mins?|hours?|hrs?)\b"
)
_HALF_HOUR_RE = re.compile(r"\bhalf an hour\b|\ban hour and a half\b")
_PAST_QUANTIFIER_RE = re.compile(r"\b(last|past|previous|ago|earlier|spent|took|been)\b")


def resolve_duration(phrase: str, anchor: datetime) -> dict | None:
    """Resolve a bare duration phrase to ``anchor + N`` (used by alarm/timer)."""
    text = (phrase or "").lower().strip()
    if not text or _PAST_QUANTIFIER_RE.search(text):
        return None
    minutes: int | None = None
    if _HALF_HOUR_RE.search(text):
        minutes = 30 if "half an hour" in text else 90
    else:
        m = _DURATION_RE.search(text)
        if m:
            count = int(m.group(1)) if m.group(1) else _WORD_NUMBERS[m.group(2)]
            unit = m.group(3)
            minutes = count * (60 if unit.startswith(("hour", "hr")) else 1)
    if minutes is None:
        return None
    return {
        "datetime": (anchor + timedelta(minutes=minutes)).strftime(ISO_FMT),
        "date_source": f"anchor+{minutes}min",
        "time_source": "duration",
        "rolled_days": 0,
    }


def resolve_datetime(phrase: str, anchor: datetime) -> dict | None:
    """Resolve a relative date phrase against ``anchor``.

    Returns ``{"datetime": iso, "date_source": ..., "time_source": ...,
    "rolled_days": int}`` or ``None`` when the phrase carries no date/time at all.
    """
    if not phrase:
        return None
    text = phrase.lower().strip()
    found_date = _extract_date(text, anchor)
    found_time = _extract_time(text)
    # "in five hours" / "in 2 hours" is a clock offset from the anchor, not a
    # date: "in 2 hours" at 21:00 is 23:00, not 09:00 the next day.
    hours = re.search(rf"\bin\s+({_WORD_HOURS_RE}|\d{{1,2}})\s*hours?\b", text)
    if hours:
        if found_date:
            return None  # a spoken date plus an hour offset is contradictory
        raw = hours.group(1)
        n = _WORD_HOURS[raw] if raw in _WORD_HOURS else int(raw)
        resolved = anchor + timedelta(hours=n)
        return {
            "datetime": resolved.strftime(ISO_FMT),
            "date_source": f"in {n} hours",
            "time_source": "offset",
            "rolled_days": (resolved.date() - anchor.date()).days,
        }
    if not found_date and not found_time:
        return None
    if found_date:
        day, date_source = found_date
    else:
        day, date_source = anchor.date(), "anchor-date"
    if found_time:
        hour, minute, explicit = found_time
        time_source = "explicit" if explicit else "part-of-day"
    else:
        hour, minute, time_source = 9, 0, "default-09:00"
    resolved = datetime(day.year, day.month, day.day, hour, minute)
    rolled = 0
    if not found_date and resolved < anchor:
        # "at 8am" said during an afternoon meeting means tomorrow.
        resolved += timedelta(days=1)
        rolled = 1
        date_source = "rolled-forward"
    return {
        "datetime": resolved.strftime(ISO_FMT),
        "date_source": date_source,
        "time_source": time_source,
        "rolled_days": rolled,
    }


# --------------------------------------------------------------------------- #
# SLURP mapping
# --------------------------------------------------------------------------- #

#: SLURP intent (index order per the qmeeus/slurp class_label names) -> action type.
SLURP_INTENT_TO_ACTION: dict[str, str] = {
    "calendar_set": "calendar_event",
    "sendemail": "email_draft",
    "email_sendemail": "email_draft",
    "alarm_set": "alarm_timer",
    "addcontact": "contact",
    "email_addcontact": "contact",
    "lists_createoradd": "reminder",
    "createoradd": "reminder",
    "transport_query": "maps",
    "recommendation_locations": "maps",
    "locations": "maps",
    "social_post": "share",
}

#: SLURP intents used as distractors: action-shaped speech that is a question or
#: chatter, never a request to act.
SLURP_DISTRACTOR_INTENTS: tuple[str, ...] = (
    "calendar_query",
    "alarm_query",
    "email_query",
    "lists_query",
    "transport_traffic",
    "datetime_query",
    "music_query",
    "general_greet",
    "general_quirky",
)

#: SLURP annotation entity slot -> our argument name, per action type.
SLURP_SLOT_MAP: dict[str, dict[str, str]] = {
    "calendar_event": {"event_name": "title", "date": "_date", "time": "_time"},
    "email_draft": {"contact": "extra_email", "subject": "extra_subject"},
    "reminder": {"list_name": "title", "item": "message", "date": "_date", "time": "_time"},
    "contact": {"contact": "name", "phone_number": "phone_number"},
    "maps": {"place_name": "query"},
    "share": {"content_type": "subject"},
    "alarm_timer": {"time": "_time", "date": "_date"},
}

#: Filler words stripped from SLURP `_date`/`_time` slot values before resolution.
#: "next"/"the" are kept: they are part of the spoken phrase the resolver understands
#: ("next week", "the 15th") and dropping them would change the ground truth.
SLURP_SLOT_FILLER = (
    "to",
    "for",
    "on",
    "at",
    "by",
    "in the",
)


def parse_slurp_annotation(annotation: str) -> dict[str, str]:
    """``'event reminder [event_name : mona] [date : tuesday]'`` -> {slot: value}."""
    out: dict[str, str] = {}
    for slot, value in re.findall(r"\[([a-z_]+)\s*:\s*([^\]]*)\]", annotation or ""):
        value = value.strip()
        if value and value.lower() != "none":
            out[slot] = value
    return out


def clean_slot_value(value: str) -> str:
    v = value.strip().lower()
    for filler in SLURP_SLOT_FILLER:
        v = re.sub(rf"^{re.escape(filler)}\s+", "", v)
    return v.strip()


#: Date-source tags that pin an absolute calendar day rather than a distance from the
#: anchor: an ISO date, "the 15th" (day-of-month) or "March 12th" (month + day).
#: ``score.py --anchor-date`` must leave these where they are.
_ABSOLUTE_SOURCE_RE = re.compile(r"^(?:explicit-iso|the \d{1,2}th|\d{1,2}th|[a-z]+ \d{1,2})$")


def is_absolute_date_source(source: str | None) -> bool:
    """True when a resolved date came from an absolute day, not a relative phrase."""
    return bool(source) and bool(_ABSOLUTE_SOURCE_RE.match(str(source).strip().lower()))
