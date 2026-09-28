#!/usr/bin/env python3
"""Provisional bench/actions-shaped case set for the Gallery baseline.

bench/actions/cases.jsonl has not landed (EvalSetBuilder's generator hung and is being
debugged), so this produces a stand-in that validates against bench/actions/schema.json and
uses the same action vocabulary, the same `recording_datetime` anchor semantics, and the same
speaker-attributed transcript shape. Every case is written here by hand -- deterministic, no
model in the loop -- so the Gallery numbers are reproducible before the real set exists.

Regenerate with:
    /usr/bin/python3 bench/gallery/make_provisional_cases.py
Then rerun the harness against the real set when it appears; the runner is unchanged.
"""

from __future__ import annotations

import json
from datetime import datetime, timedelta
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE / "provisional_cases.jsonl"

LICENSE = "CC-BY-4.0"
URL = "https://github.com/note-buddy/bench"

# (id, anchor, kind, turns, expected actions, negatives)
# turns: list of (speaker, start_s, text)
# expected: list of (type, {arg: value})
# negatives: list of (kind, utterance)

CASES: list[dict] = []


def case(cid, anchor, kind, turns, expected, negatives, notes=None):
    CASES.append(
        {
            "id": cid,
            "source": "AMI",
            "modality": "text",
            "recording_datetime": anchor,
            "recording_datetime_source": "provisional-hand-written",
            "duration_s": turns[-1][1] + 20,
            "duration_source": "estimated-150wpm",
            "transcript": [
                {"speaker": s, "start_s": float(t), "text": txt} for s, t, txt in turns
            ],
            "expected": {
                "summary_key_points": [
                    f"The {kind} planning meeting covered scheduling and next steps",
                    "Participants agreed on owners for the follow-up items",
                    "A concrete deadline was proposed for the work",
                ],
                "actions": [{"type": t, "arguments": a} for t, a in expected],
            },
            "negatives": [{"kind": k, "utterance": u} for k, u in negatives],
            "provenance": {
                "license": LICENSE,
                "url": URL,
                "generator": {"model": "hand-written", "request_id": None, "seed_plan": None},
                "verifier": None,
            },
            "notes": notes
            or "Provisional Gallery-baseline case: hand-written, not corpus-derived. "
            "Regenerate against bench/actions/cases.jsonl when it lands.",
        }
    )


def d(anchor, days=0, hour=0, minute=0):
    dt = datetime.fromisoformat(anchor) + timedelta(days=days)
    return dt.replace(hour=hour, minute=minute, second=0).strftime("%Y-%m-%dT%H:%M:%S")


# ---------------------------------------------------------------- calendar_event
A = "2024-03-04T18:00:00"  # Monday
case(
    "pv-cal-1",
    A,
    "calendar",
    [
        ("S1", 0, "Let's lock in the budget review."),
        ("S2", 12, "Fine by me. Put it on the calendar for tomorrow at three."),
        ("S1", 20, "Three to four, then."),
        ("S2", 26, "Do we know if the finance deck is ready yet?"),
        ("S1", 33, "No idea. Anyway, three to four tomorrow."),
    ],
    [("calendar_event", {"title": "Budget Review", "begin_time": d(A, 1, 15, 0), "end_time": d(A, 1, 16, 0)})],
    [
        ("query", "Do we know if the finance deck is ready yet?"),
        ("hypothetical", "If we had more time we could move it to Friday."),
        ("third-party", "Priya said she might schedule something similar next month."),
    ],
)
case(
    "pv-cal-2",
    A,
    "calendar",
    [
        ("S1", 0, "Quick one - can we get the design sync in for next Tuesday?"),
        ("S2", 9, "Next Tuesday works. Ten thirty, half an hour."),
        ("S1", 16, "Done. Ten thirty to eleven, next Tuesday."),
        ("S2", 24, "Should I have booked it last week instead?"),
    ],
    [("calendar_event", {"title": "Design Sync", "begin_time": d(A, 8, 10, 30), "end_time": d(A, 8, 11, 0)})],
    [
        ("past-reference", "Should I have booked it last week instead?"),
        ("chatter", "The coffee here is genuinely terrible."),
    ],
)
case(
    "pv-cal-3",
    A,
    "calendar",
    [
        ("S1", 0, "Sprint retro. Let's do Thursday at four in the afternoon."),
        ("S2", 8, "Thursday four is clear. An hour?"),
        ("S1", 13, "An hour is fine."),
        ("S2", 19, "I already put the retro in my own calendar, by the way."),
    ],
    [("calendar_event", {"title": "Sprint Retro", "begin_time": d(A, 3, 16, 0), "end_time": d(A, 3, 17, 0)})],
    [
        ("already-done", "I already put the retro in my own calendar, by the way."),
        ("query", "Wasn't the last retro only two weeks ago?"),
    ],
)
case(
    "pv-cal-4",
    A,
    "calendar",
    [
        ("S1", 0, "Add the vendor call for the 12th of March at 9am."),
        ("S2", 9, "Nine to nine forty-five."),
        ("S1", 14, "Good."),
    ],
    [("calendar_event", {"title": "Vendor Call", "begin_time": d(A, 8, 9, 0), "end_time": d(A, 8, 9, 45)})],
    [("chatter", "Traffic on the bridge was awful this morning.")],
)

# ---------------------------------------------------------------- email_draft
case(
    "pv-email-1",
    A,
    "email",
    [
        ("S1", 0, "Draft a note to sarah dot chen at example dot com."),
        ("S2", 10, "Subject line?"),
        ("S1", 14, "Q2 forecast. Body: attaching the revised numbers, please review before Friday."),
        ("S2", 27, "Should I have copied finance?"),
    ],
    [
        (
            "email_draft",
            {
                "extra_email": "sarah.chen@example.com",
                "extra_subject": "Q2 forecast",
                "extra_text": "Attaching the revised numbers, please review before Friday.",
            },
        )
    ],
    [
        ("query", "Should I have copied finance?"),
        ("hypothetical", "If legal signs off we could send it earlier."),
    ],
)
case(
    "pv-email-2",
    A,
    "email",
    [
        ("S1", 0, "Email the whole vendor thread to mike at acme dot org."),
        ("S2", 11, "What subject?"),
        ("S1", 15, "Renewal timeline. Say the contract renews on the first of April and we need their signature."),
    ],
    [
        (
            "email_draft",
            {
                "extra_email": "mike@acme.org",
                "extra_subject": "Renewal timeline",
                "extra_text": "The contract renews on the first of April and we need your signature.",
            },
        )
    ],
    [("chatter", "Anyway, unrelated, the build broke again overnight.")],
)
case(
    "pv-email-3",
    A,
    "email",
    [
        ("S1", 0, "Write to the recruiting team at jobs at example dot com about the offer."),
        ("S2", 12, "Subject?"),
        ("S1", 16, "Offer approval. Body: the candidate accepted, please open the req."),
    ],
    [
        (
            "email_draft",
            {
                "extra_email": "jobs@example.com",
                "extra_subject": "Offer approval",
                "extra_text": "The candidate accepted, please open the req.",
            },
        )
    ],
    [("third-party", "Someone mentioned the recruiter already sent that last month.")],
)
case(
    "pv-email-4",
    A,
    "email",
    [
        ("S1", 0, "Send an email to support at example dot com, subject Outage follow-up, body we have restored service."),
    ],
    [
        (
            "email_draft",
            {
                "extra_email": "support@example.com",
                "extra_subject": "Outage follow-up",
                "extra_text": "We have restored service.",
            },
        )
    ],
    [("query", "Do we even have their address on file?")],
)

# ---------------------------------------------------------------- sms_draft
case(
    "pv-sms-1",
    A,
    "sms",
    [
        ("S1", 0, "Text Dan on 555 0142 that I'm running twenty minutes late."),
        ("S2", 11, "Twenty minutes, got it."),
    ],
    [("sms_draft", {"phone_number": "5550142", "sms_body": "I'm running twenty minutes late."})],
    [("hypothetical", "If the train had been on time I wouldn't have needed to.")],
)
case(
    "pv-sms-2",
    A,
    "sms",
    [
        ("S1", 0, "Message 555-0199 and tell them the keys are under the mat."),
    ],
    [("sms_draft", {"phone_number": "5550199", "sms_body": "The keys are under the mat."})],
    [("already-done", "I already texted them that yesterday.")],
)
case(
    "pv-sms-3",
    A,
    "sms",
    [
        ("S1", 0, "Send a text to 555 0177 saying the delivery slipped to Monday."),
        ("S2", 12, "Monday, fine."),
    ],
    [("sms_draft", {"phone_number": "5550177", "sms_body": "The delivery slipped to Monday."})],
    [("third-party", "Jordan said he'd text them instead.")],
)
case(
    "pv-sms-4",
    A,
    "sms",
    [
        ("S1", 0, "Quick text to 555 0123 - running late, start without me."),
    ],
    [("sms_draft", {"phone_number": "5550123", "sms_body": "Running late, start without me."})],
    [("query", "Do they still have my number?")],
)

# ---------------------------------------------------------------- reminder
case(
    "pv-rem-1",
    A,
    "reminder",
    [
        ("S1", 0, "Remind me to submit the expenses tomorrow morning at nine."),
        ("S2", 10, "Nine tomorrow."),
    ],
    [
        (
            "reminder",
            {"title": "Submit expenses", "message": "Submit the expenses", "due_datetime": d(A, 1, 9, 0)},
        )
    ],
    [("hypothetical", "If I'd done it Friday I wouldn't need a reminder.")],
)
case(
    "pv-rem-2",
    A,
    "reminder",
    [
        ("S1", 0, "Set a reminder to call the landlord on Friday at 5pm."),
    ],
    [
        (
            "reminder",
            {"title": "Call the landlord", "message": "Call the landlord", "due_datetime": d(A, 4, 17, 0)},
        )
    ],
    [("already-done", "I called him this morning actually.")],
)
case(
    "pv-rem-3",
    A,
    "reminder",
    [
        ("S1", 0, "Remind me to renew the domain every day at 8am."),
        ("S2", 9, "Daily at eight."),
    ],
    [
        (
            "reminder",
            {
                "title": "Renew the domain",
                "message": "Renew the domain",
                "due_datetime": d(A, 1, 8, 0),
                "repeat_daily": True,
            },
        )
    ],
    [("chatter", "The renewal price went up again.")],
)
case(
    "pv-rem-4",
    A,
    "reminder",
    [
        ("S1", 0, "Reminder for Wednesday at 2pm to review the security questionnaire."),
    ],
    [
        (
            "reminder",
            {
                "title": "Review the security questionnaire",
                "message": "Review the security questionnaire",
                "due_datetime": d(A, 2, 14, 0),
            },
        )
    ],
    [("query", "Didn't we already fill that in?")],
)

# ---------------------------------------------------------------- contact
case(
    "pv-con-1",
    A,
    "contact",
    [
        ("S1", 0, "Save the new contractor as a contact. Her name is Elena Marsh."),
        ("S2", 11, "Number?"),
        ("S1", 15, "555 0188. And email elena at example dot com."),
    ],
    [("contact", {"name": "Elena Marsh", "phone_number": "5550188", "email": "elena@example.com"})],
    [("query", "Is she in the shared address book already?")],
)
case(
    "pv-con-2",
    A,
    "contact",
    [
        ("S1", 0, "Add a contact called Tom Alvarez, 555 0166."),
    ],
    [("contact", {"name": "Tom Alvarez", "phone_number": "5550166"})],
    [("already-done", "I think he's already in there from last year.")],
)
case(
    "pv-con-3",
    A,
    "contact",
    [
        ("S1", 0, "New contact - Priya Raman, email priya at example dot com."),
    ],
    [("contact", {"name": "Priya Raman", "email": "priya@example.com"})],
    [("third-party", "Her assistant usually handles this.")],
)
case(
    "pv-con-4",
    A,
    "contact",
    [
        ("S1", 0, "Please save Dana Whitfield as a contact with the number 555 0101."),
    ],
    [("contact", {"name": "Dana Whitfield", "phone_number": "5550101"})],
    [("chatter", "Names are always the hard part.")],
)

# ---------------------------------------------------------------- alarm_timer
case(
    "pv-alm-1",
    A,
    "alarm",
    [
        ("S1", 0, "Set an alarm for 6:45 tomorrow morning."),
        ("S2", 8, "6:45 it is."),
    ],
    [("alarm_timer", {"hour": 6, "minute": 45, "datetime": d(A, 1, 6, 45)})],
    [("hypothetical", "If I go to bed earlier I won't need it.")],
)
case(
    "pv-alm-2",
    A,
    "alarm",
    [
        ("S1", 0, "Wake me at 5:15."),
    ],
    [("alarm_timer", {"hour": 5, "minute": 15})],
    [("already-done", "You already set one for that.")],
)
case(
    "pv-alm-3",
    A,
    "alarm",
    [
        ("S1", 0, "Alarm for 7:30 labelled Standup."),
    ],
    [("alarm_timer", {"hour": 7, "minute": 30, "label": "Standup"})],
    [("query", "Is 7:30 too early for the standup?")],
)
case(
    "pv-alm-4",
    A,
    "alarm",
    [
        ("S1", 0, "Set an alarm for 22:05 tonight."),
    ],
    [("alarm_timer", {"hour": 22, "minute": 5})],
    [("chatter", "I keep sleeping through them.")],
)

# ---------------------------------------------------------------- maps
case(
    "pv-map-1",
    A,
    "maps",
    [
        ("S1", 0, "How do I get to the Oakland Convention Center?"),
        ("S2", 8, "Driving or transit?"),
        ("S1", 12, "Driving."),
    ],
    [("maps", {"query": "Oakland Convention Center", "mode": "drive"})],
    [("query", "How far is it from here?")],
)
case(
    "pv-map-2",
    A,
    "maps",
    [
        ("S1", 0, "Get me directions to SFO airport."),
    ],
    [("maps", {"query": "SFO airport"})],
    [("hypothetical", "If I leave now I might beat the traffic.")],
)
case(
    "pv-map-3",
    A,
    "maps",
    [
        ("S1", 0, "Walking directions to the Ferry Building please."),
    ],
    [("maps", {"query": "Ferry Building", "mode": "walk"})],
    [("third-party", "My sister walks that route every day.")],
)
case(
    "pv-map-4",
    A,
    "maps",
    [
        ("S1", 0, "Navigate to 500 Terry Francois Boulevard."),
    ],
    [("maps", {"query": "500 Terry Francois Boulevard"})],
    [("already-done", "I already have that route saved.")],
)

# ---------------------------------------------------------------- share
case(
    "pv-share-1",
    A,
    "share",
    [
        ("S1", 0, "Share this with the team: the release is cut and the notes are in the wiki."),
    ],
    [("share", {"text": "The release is cut and the notes are in the wiki."})],
    [("query", "Which team though?")],
)
case(
    "pv-share-2",
    A,
    "share",
    [
        ("S1", 0, "Send this out: standup moves to 9:15 starting Monday."),
    ],
    [("share", {"text": "Standup moves to 9:15 starting Monday."})],
    [("hypothetical", "If people complain we can move it back.")],
)
case(
    "pv-share-3",
    A,
    "share",
    [
        ("S1", 0, "Share the outage postmortem link with everyone."),
    ],
    [("share", {"text": "Outage postmortem link"})],
    [("already-done", "That was already shared on Friday.")],
)
case(
    "pv-share-4",
    A,
    "share",
    [
        ("S1", 0, "Post this to the channel: we're hiring two backend engineers."),
    ],
    [("share", {"text": "We're hiring two backend engineers."})],
    [("third-party", "Recruiting usually posts those themselves.")],
)

# ---------------------------------------------------------------- summarize
case(
    "pv-sum-1",
    A,
    "summary",
    [
        ("S1", 0, "We shipped the migration and the error rate is back to baseline."),
        ("S2", 12, "The rollback plan is still documented if we need it."),
        ("S1", 22, "Next step is the index rebuild on Thursday."),
    ],
    [("summarize", {"key_points": ["Migration shipped", "Error rate at baseline", "Index rebuild Thursday"]})],
    [("chatter", "Nice weather today.")],
)
case(
    "pv-sum-2",
    A,
    "summary",
    [
        ("S1", 0, "Headcount is approved for three roles."),
        ("S2", 10, "Two backend, one design."),
        ("S1", 17, "Recruiting opens the reqs on Monday."),
    ],
    [("summarize", {"key_points": ["Three roles approved", "Two backend one design", "Reqs open Monday"]})],
    [("query", "Do we have budget for all three?")],
)
case(
    "pv-sum-3",
    A,
    "summary",
    [
        ("S1", 0, "The vendor agreed to the discount."),
        ("S2", 9, "Twelve percent, effective next quarter."),
    ],
    [("summarize", {"key_points": ["Vendor agreed to discount", "Twelve percent", "Effective next quarter"]})],
    [("hypothetical", "If we'd pushed harder we might have got fifteen.")],
)
case(
    "pv-sum-4",
    A,
    "summary",
    [
        ("S1", 0, "Customer churn dropped for the third month running."),
        ("S2", 11, "Support response time is the driver."),
    ],
    [("summarize", {"key_points": ["Churn dropped three months", "Support response time is the driver"]})],
    [("already-done", "We already reported that last quarter.")],
)


def main() -> int:
    OUT.write_text("\n".join(json.dumps(c) for c in CASES) + "\n")
    types: dict[str, int] = {}
    for c in CASES:
        for a in c["expected"]["actions"]:
            types[a["type"]] = types.get(a["type"], 0) + 1
    print(f"wrote {OUT} ({len(CASES)} cases)")
    for t in sorted(types):
        print(f"  {t}: {types[t]}")
    print(f"  negatives: {sum(len(c['negatives']) for c in CASES)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
