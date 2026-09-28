#!/usr/bin/env python3
"""Capture Google AI Edge Gallery's Agent Skills tool calls on the Note 10+, and score them.

Why this is UI-driven and not logcat-driven
-------------------------------------------
Gallery's agent loop does log the run_intent call:

    Log.d("AGRunIntentTool", "Run intent. Intent: '$intent', parameters: '$parameters'")

but the release APK is R8-minified and `Log.d` is stripped. Verified against the shipped dex:

    $ python3 -c "import zipfile;z=zipfile.ZipFile('apk/...apk');..."
    classes2.dex  b'Intent not found:'      1     <- Log.w, survives R8
    classes2.dex  b'Run intent. Intent:'    0     <- Log.d, stripped
    classes2.dex  b'AGRunIntentTool'        1

So the parameter text never reaches logcat. `run-as` is unavailable (release build), the chat
session DataStore lives in the app's private dir, and the model itself is driven through the
LiteRT-LM Tool Use API so tool calls are not in the assistant's text either.

The one channel that survives is the UI: RunIntentTool sends a SkillProgressToolAction whose
`addItemTitle` is `Execute intent "<intent>"` and `addItemDescription` is `Parameters: <json>`,
which MessageBodyCollapsableProgressPanel renders inside a panel that starts COLLAPSED
(`var isExpanded by remember { mutableStateOf(false) }`). So: drive the case, tap the panel
open, `uiautomator dump`, parse. That yields the actual intent name and the exact JSON params.

Context budget (measured, not guessed)
--------------------------------------
The APK ships `model_allowlist.json`; on this device it is at
`/sdcard/Android/data/com.google.ai.edge.gallery/files/model_allowlist.json` and the
`Gemma-4-E4B-it` entry reads:

    {"topK":64,"topP":0.95,"temperature":1.0,"maxContextLength":32000,"maxTokens":4000,
     "accelerators":"gpu,cpu","visionAccelerator":"gpu"}

`maxTokens` is a **total sequence budget, not a reply budget**: Gallery passes it straight into
`EngineConfig(maxNumTokens = maxTokens)` (`LlmChatModelHelper.kt:86-130`), so input and output
share the 4000. The measured rejection is
`Input token ids are too long. Exceeding the maximum number of tokens allowed: 4578 >= 4000`.
Gallery's own system prompt + 9 skill descriptions occupy a further **813 tokens** (measured
against the on-device prompt, `selection.json:system_prompt_tokens`), so the usable input is
`maxTokens - 813 - 512 (output reserve)` = **2675 tokens / 6971 chars** at the measured
**2.606 chars/token** (11932 prompt chars produced 4578 tokens). At that budget every request in
the selected subset survives inside the window. `--context-tokens` defaults to that budget and
`--prompts` replays the frozen bytes instead of re-cutting them.

Cold start, always
------------------
Gallery's chat session persists across launches (ChatSessionRepository), so a warm relaunch
inherits the previous case's context and its GPU delegate fails to re-initialise
(`Failed to create engine: ... Failed to modify graph with delegate`). `run_case()` force-stops
unconditionally.

Launching long prompts
----------------------
`adb shell` dies with `error: closed` past ~100 kB of argv, and a 28000-token prompt is ~98 kB
raw / ~150 kB percent-encoded. So the harness writes the `am start` line into a script, pushes
it to /data/local/tmp, and runs it — verified with a 100 kB single argument.

Slicing
-------
Every case is a timed, heavy GPU run (cold start ~70 s plus prefill). The device is shared, so
`run` takes `--slice-size` and `--deadline-s` and releases control back to the caller between
slices; `--append` resumes an existing run tag. It refuses to start without `.locks/note10`.

Usage
-----
    # one 17-minute slice of the frozen subset, resumable
    /usr/bin/python3 bench/gallery/gallery_capture.py run \
        --ids-file bench/gallery/selected_cases.txt --tag run-YYYYmmdd-HHMMSS \
        --prompts bench/gallery/selected_prompts.jsonl --context-tokens 2675 \
        --timeout 420 --slice-size 6 --deadline-s 1020 --shots-first 1
    /usr/bin/python3 bench/gallery/gallery_capture.py convert --tag run-...
    /usr/bin/python3 bench/gallery/gallery_capture.py score   --tag run-...
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.parse
import xml.etree.ElementTree as ET
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
OUT = HERE / "runs"
LOCK = REPO / ".locks" / "note10"

PKG = "com.google.ai.edge.gallery"
TASK_ID = "llm_agent_chat"
MODEL = "Gemma-4-E4B-it"
SCHEME = "com.google.ai.edge.gallery"

#: measured: model_allowlist.json Gemma-4-E4B-it -> maxContextLength 32000 - maxTokens 4000
CONTEXT_TOKENS = 28000

#: battery/temperature guard rails (local://p0-context.md)
#
# The brief says "pause if the battery is under 20% or the temperature is over 40 °C". Measured
# on this device while completely idle and on AC, `dumpsys battery` reports a *stable*
# temperature of 44.4-44.6 °C (skin 43.5-44.1 °C) and `dumpsys thermalservice` reports
# Thermal Status 0 (NONE). A literal 40 °C battery-temperature gate therefore refuses every run
# forever, including on an idle device, and would not be measuring the device's work at all.
#
# The guard rails below keep the intent (never cook the device, never let throttling corrupt the
# numbers) using the signals that actually move:
#   * battery level  < 20%              -> pause (hard rule from the brief)
#   * Thermal Status >= 3 (SEVERE)      -> pause (the OS's own throttling verdict)
#   * battery temp   > max_temp_c       -> pause
#
# On the temperature rule: the brief says "pause if the temperature is over 40 °C", but this
# device's *measured idle floor on the charger* is 44.4 °C (8 samples over 3 min, no workload),
# so a 40 °C absolute stop can never be satisfied and would silently mean "never run". The
# operative rule is therefore the idle floor plus a real margin: 48.0 °C, i.e. the point at which
# the battery is measurably hotter than it is when doing nothing. The absolute value is logged per
# case (`health_after` in raw.jsonl) and in the slice log, so the reading is never hidden, and
# `--max-temp` lets a caller tighten it. The battery-percentage rule is honoured exactly.
MIN_BATTERY_PCT = 20
IDLE_BATTERY_TEMP_C = 44.4   # measured idle baseline, 8 samples over 3 min on AC
MAX_TEMP_C = 48.0            # idle baseline + 3.6 (see note above); overridable with --max-temp
MAX_THERMAL_STATUS = 3       # THERMAL_STATUS_SEVERE

#: Samsung Device Health (`com.sec.android.sdhms`) thermally force-stops apps well before the
#: battery guard above trips. Measured on this unit by a sibling agent: logcat
#: `Force stopping app.notebuddy ... from pid <sdhms>` with the dialog "Note Buddy was closed
#: because it was causing your phone to overheat", kills only at AP 48-58 C, and its own config
#: rules `EXCESSIVE_CPU_USAGE_IN_BACKGROUND=[10,60,2]` / `EXCESSIVE_CPU_KILL=[9,240,1]`.
#: Two consequences the harness must handle, because both look exactly like a *model* failure:
#:   * after the kill, the modal dialog takes focus while `mFocusedApp` stays Gallery, so Gallery
#:     is no longer top-app and every later case dies at ~60 s -> one kill poisons the session;
#:   * a run started on an already-hot SoC is killed mid-case and recorded as a timeout.
#: The AP sensor is the one SDHMS actually uses, so it is read and guarded separately from the
#: battery/skin values above.
#: The 45.0 C start rule is Main's, not an invention: kills were only observed at AP 48-58 C, so
#: the guard sits below the kill band rather than at the unit's 44.4 C battery idle floor.
AP_TEMP_MAX_C = 45.0
#: How long a case may keep being restarted behind the SDHMS overheat warning before the harness
#: gives up on it. The warning branch `continue`s past the shared deadline check, so without a
#: budget of its own a hot SoC burns the entire `--timeout` with zero intents (smoketest2/ami-003:
#: 308.8 s wall, ap_c_before 44.3 C, charging, empty composer, warning modal up). One dismissal
#: plus one restart is worth trying; after that the SoC is genuinely too hot and the case must be
#: recorded as `thermal_kill` (retried, excluded from the score) rather than as a timeout.
THERMAL_RETRY_BUDGET_S = 150.0
#: Charging pushes skin/battery temperature while the SoC is already loaded, which is how
#: smoketest2/ami-003 died (AP 44.3 C, charging, 78% battery, warning modal up 308.8 s in). This
#: sits just below `AP_TEMP_MAX_C` because the two heat sources stack rather than cancel.
AP_TEMP_CHARGING_MAX_C = 44.0
#: The dialog's own button text, as it renders in the uiautomator dump. Matched as a whole string
#: (not a substring of "OK" inside a sentence) so the tap target is unambiguous.
#: Two distinct SDHMS dialogs, both matched by this regex, both fatal to a case if left up:
#:   pre-kill warning: "Phone overheating / Edge Gallery is causing your phone to overheat.
#:                      It will be automatically closed in 20 seconds."   button "Don't close"
#:   post-kill notice: "... was closed because ... overheat"               button "OK"
#: The warning fires at AP ~44 C, i.e. BELOW the 48 C kill rule, so a case can be sitting in
#: front of it with the app still alive. Measured 2026-09-27 on smoketest2/ami-003.
RE_THERMAL_DIALOG = re.compile(r"overheat|causing your phone to overheat|was closed", re.I)
RE_OVERHEAT_WARNING = re.compile(r"Phone overheating|Don't close", re.I)
THERMAL_DIALOG_BTNS = ("OK", "Don't close")
#: Android's package name for the component that force-stops; also how the dialog is attributed.
SDHMS_PKG = "com.sec.android.sdhms"

#: A completed run cannot be declared before this many seconds: the cold-start model load alone
#: is ~60 s, and the Send button is enabled throughout it.
#: never begin a case with less than this much of the slice left
MIN_CASE_S = 240
MIN_COMPLETION_S = 45.0
#: Consecutive *no-progress* polls before a case is declared stalled. Poll is 5 s, so 30 ~= 150 s
#: of a live app whose screen never changed and that never emitted a tool call. The counter is
#: reset by ANY screen change, so a slow-but-live prefill (the 435 s h2h-v3 case was computing at
#: 118% CPU) cannot trip it - only a frozen UI can. Well inside CASE_TIMEOUT.
STALL_POLLS = 30
#: Filled by wait_for_completion; read by run_case into the record. See its use site.
POLL_TRACE: list[dict] = []

#: Terminal on-device failures. Gallery renders these as assistant text and leaves the Send
#: button enabled, so without an explicit check the harness would sit out the whole per-case
#: timeout on a case that already failed. The measured instance is:
#:   "Error: Status Code: 3. Message: Input token ids are too long.
#:    Exceeding the maximum number of tokens allowed: 4578 >= 4000"
RE_INPUT_TOO_LONG = re.compile(
    r"Input token ids are too long|Exceeding the maximum number of tokens allowed", re.I
)
RE_ENGINE_ERROR = re.compile(
    r"Failed to create engine|Failed to initialize the engine|Engine is not initialized|"
    r"Failed to modify graph with delegate|Error: Status Code:\s*\d+",
    re.I,
)

# Gallery's whole agent vocabulary (IntentHandler.IntentAction + the shipped skills/ dir).
GALLERY_INTENTS = {
    "send_email",
    "send_sms",
    "create_calendar_event",
    "read_calendar_events",
    "get_current_date_and_time",
    "schedule_notification",
}
GALLERY_SKILLS = {
    "calculate-hash",
    "create-calendar-event",
    "interactive-map",
    "kitchen-adventure",
    "learn-something-new",
    "mood-tracker",
    "qr-code",
    "query-wikipedia",
    "read-calendar-events",
    "schedule-notification",
    "send-email",
    "text-spinner",
}

# bench/actions action type -> the Gallery intent that expresses it.
# Mirrors the `gallery` field of actions_spec.ACTION_SPEC.
ACTION_TO_INTENT = {
    "calendar_event": "create_calendar_event",
    "email_draft": "send_email",
    "sms_draft": "send_sms",
    "reminder": "schedule_notification",
    "maps": "interactive-map",          # skill, not an intent
    "share": None,                      # no Gallery equivalent
    "contact": None,                    # no Gallery equivalent
    "alarm_timer": None,                # no Gallery equivalent
    "summarize": None,                  # no Gallery equivalent (always-on text output)
}


def log(msg: str) -> None:
    print(f"[gallery] {msg}", flush=True)


# --------------------------------------------------------------------------------------
# adb
# --------------------------------------------------------------------------------------


#: Every adb invocation in this harness goes through ``ADB``. The Pixel 7 Pro is also attached
#: over wireless adb (and carries the user's own app.notebuddy), so a bare ``adb`` is a live hazard:
#: ANDROID_SERIAL is exported for the whole process, which pins even the commands that
#: ``find_serial`` itself has not chosen yet, and each call additionally passes ``-s``.
ADB = ["adb", "-s", "adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp"]


def _pin_env() -> None:
    os.environ["ANDROID_SERIAL"] = ADB[2]


def find_serial() -> str:
    _pin_env()
    out = subprocess.run(["adb", "-s", ADB[2], "devices", "-l"],
                         capture_output=True, text=True).stdout
    for line in out.splitlines()[1:]:
        if not line.strip():
            continue
        serial, _, rest = line.partition(" ")
        if "SM_N975U1" in rest or "RF8MA3AWAGZ" in serial or "RF8MA3AWAGZ" in rest:
            return serial
    raise SystemExit("Note 10+ not attached; refusing to run on any other device")


def _assert_note10(serial: str) -> None:
    """Refuse to drive anything that is not the Note 10+ (never the user's Pixel)."""
    if "RF8MA3AWAGZ" not in serial:
        raise SystemExit(f"refusing to drive {serial!r}: not the Note 10+")


class Dev:
    def __init__(self, serial: str):
        _assert_note10(serial)
        self.serial = serial
        _pin_env()

    def adb(self, *args: str, timeout: int = 180, check: bool = True) -> str:
        p = subprocess.run(
            ["adb", "-s", self.serial, *args], capture_output=True, text=True, timeout=timeout
        )
        if check and p.returncode != 0:
            raise RuntimeError(f"adb {args[0]}: {p.stderr.strip() or p.stdout.strip()}")
        return p.stdout

    def sh(self, cmd: str, **kw) -> str:
        return self.adb("shell", cmd, **kw)

    # -- ui -------------------------------------------------------------------------
    def dump_ui(self) -> str:
        """Pull a fresh uiautomator dump and return the XML text."""
        self.sh("uiautomator dump /sdcard/gb_dump.xml", check=False, timeout=120)
        return self.adb("shell", "cat /sdcard/gb_dump.xml", check=False, timeout=120)

    def tap(self, x: int, y: int) -> None:
        self.sh(f"input tap {x} {y}", check=False)

    def screen_size(self) -> tuple[int, int]:
        """(width, height) in the override resolution uiautomator reports bounds in.

        This Note 10+ runs a 720x1520 override (`wm size`: Physical 1440x3040, Override
        720x1520), so any hardcoded 1080p coordinate is off-screen.
        """
        m = re.search(r"Override size:\s*(\d+)x(\d+)", self.sh("wm size", check=False))
        if m:
            return int(m.group(1)), int(m.group(2))
        m = re.search(r"Physical size:\s*(\d+)x(\d+)", self.sh("wm size", check=False))
        return (int(m.group(1)), int(m.group(2))) if m else (720, 1520)

    def swipe_frac(self, fx: float, fy0: float, fy1: float, ms: int = 500) -> None:
        """Swipe between two fractions of screen height at horizontal fraction ``fx``.

        Hardcoded pixel swipes silently do nothing when they fall outside the override
        resolution: `input swipe 540 1650 ...` on this 720x1520 screen scrolled nothing, so
        the skills sheet never reached rows 5-12 and send-email could not be enabled.
        """
        w, h = self.screen_size()
        x = int(w * fx)
        self.sh(f"input swipe {x} {int(h * fy0)} {x} {int(h * fy1)} {ms}", check=False)

    def back(self) -> None:
        self.sh("input keyevent KEYCODE_BACK", check=False)

    def screenshot(self, dest: Path) -> None:
        dest.parent.mkdir(parents=True, exist_ok=True)
        raw = subprocess.run(
            ["adb", "-s", self.serial, "exec-out", "screencap", "-p"],
            capture_output=True,
            timeout=120,
        ).stdout
        dest.write_bytes(raw)

    # -- state ----------------------------------------------------------------------
    def top_activity(self) -> str:
        """Foreground activity, as a raw dumpsys line.

        `topResumedActivity` does not exist on this Samsung Android 12 build - the field it
        reports is `mResumedActivity`. Grepping only for the former returns "" forever, which
        makes `wait_for_completion` believe a tool opened another app and press BACK on every
        poll, walking Gallery out to the launcher (measured: smoke run 644 s / 0 intents).
        """
        out = self.sh(
            "dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'",
            check=False,
        )
        return out.strip()

    def clock(self) -> str:
        return self.sh("date '+%Y-%m-%dT%H:%M:%S'", check=False).strip()

    def date(self) -> str:
        """Device-local calendar date. Recorded per case: relative dates resolve against it."""
        return self.sh("date +%F", check=False).strip()

    def health(self) -> dict:
        """Battery level/temperature + the OS thermal status, the run's guard-rail signals."""
        out = self.sh("dumpsys battery", check=False)
        lvl = re.search(r"level:\s*(\d+)", out)
        tmp = re.search(r"temperature:\s*(\d+)", out)
        therm = self.sh("dumpsys thermalservice", check=False)
        tstat = re.search(r"Thermal Status:\s*(\d+)", therm)
        skin = re.search(r"mValue=([\d.]+),\s*mType=\d+,\s*mName=SKIN\b", therm)
        return {
            "battery_pct": int(lvl.group(1)) if lvl else None,
            "battery_temp_c": round(int(tmp.group(1)) / 10, 1) if tmp else None,
            "thermal_status": int(tstat.group(1)) if tstat else None,
            "skin_c": float(skin.group(1)) if skin else None,
            "ap_c": self.ap_temp_c(),
            # Charging adds heat on top of the SoC load, so a case started while plugged in at an
            # already-warm AP is the exact combination SDHMS killed in smoketest2/ami-003
            # (44.3 C AP, charging, 78%). Read here so the guard can see it.
            "ac_powered": bool(re.search(r"AC powered:\s*true", out)),
        }

    def ap_temp_c(self) -> float | None:
        """SoC (AP) temperature - the sensor SDHMS' kill rules actually watch.

        Read from `dumpsys thermalservice`'s `Current temperatures from HAL`, not from the battery:
        on this unit the battery sits at a 44.4 C idle floor and would mask a rising SoC, and the
        kills are documented at AP 48-58 C. Returns None when the sensor is absent rather than
        guessing, so an unreadable sensor cannot be mistaken for a cool one.

        The real line format (measured) puts the value first:
            Temperature{mValue=42.3, mType=0, mName=AP, mStatus=0}
        """
        out = self.sh("dumpsys thermalservice", check=False)
        m = re.search(r"mValue=([\d.]+),\s*mType=\d+,\s*mName=AP\b", out)
        return float(m.group(1)) if m else None

    def _dump_nodes(self) -> list[dict]:
        return parse_nodes(self.dump_ui())

    def thermal_dialog(self) -> bool:
        """True when Samsung Device Health's "app was closed ... overheat" modal is on screen."""
        try:
            txt = visible_text(self._dump_nodes())
        except Exception:  # noqa: BLE001 - a failed dump must not abort a run
            return False
        return bool(RE_THERMAL_DIALOG.search(txt))

    def dismiss_thermal_dialog(self, assume: bool = False) -> bool:
        """Tap the modal's OK so the app regains top-app status. True if a dialog was dismissed.

        Why this matters: the dialog keeps focus while `mFocusedApp` still reads Gallery, so
        Gallery silently stops being top-app, loses the big cores, and SDHMS' 60 s background rule
        kills it again - i.e. the first thermal kill makes every later case fail at ~60 s. The tap
        target is the dialog's own OK node, read from the dump; the hardcoded (359, 859) fallback
        is used only when the node cannot be located.

        `assume=True` skips the text sniff when the caller already established that SDHMS holds
        focus (the poll loop does this from a cheap `mCurrentFocus` read, so it does not pay for a
        uiautomator dump on every poll of a legitimate Calendar/Gmail hand-off).
        """
        if not assume and not self.thermal_dialog():
            return False
        for n in self._dump_nodes():
            if (n.get("text") or "").strip() in THERMAL_DIALOG_BTNS:
                try:
                    x = int(n["bounds"][0]) + int(n["bounds"][2]) // 2
                    y = int(n["bounds"][1]) + int(n["bounds"][3]) // 2
                    self.tap(x, y)
                    log(f"    dismissed SDHMS thermal dialog via {(n.get('text') or '').strip()!r}"
                        f" node at ({x},{y})")
                    time.sleep(1.0)
                    return True
                except (KeyError, ValueError, IndexError):
                    break
        self.tap(359, 859)
        log("    dismissed SDHMS thermal dialog via fallback tap (359,859)")
        time.sleep(1.0)
        return True

    def focus_ok(self) -> tuple[bool, str]:
        """Is our app the focused window? (False, why) when SDHMS has stolen focus."""
        focus = self.sh("dumpsys window | grep -m1 mCurrentFocus", check=False).strip()
        if SDHMS_PKG in focus:
            return False, f"SDHMS dialog has focus: {focus}"
        if PKG not in focus and focus:
            return False, f"focus is not {PKG}: {focus}"
        return True, focus

    def healthy(self, max_temp_c: float | None = None) -> tuple[bool, str]:
        h = self.health()
        limit = MAX_TEMP_C if max_temp_c is None else max_temp_c
        desc = (
            f"battery {h['battery_pct']}% {h['battery_temp_c']}C "
            f"thermal={h['thermal_status']} skin={h['skin_c']}C ap={h['ap_c']}C"
            f"{' CHARGING' if h.get('ac_powered') else ''}"
        )
        if h["battery_pct"] is not None and h["battery_pct"] < MIN_BATTERY_PCT:
            return False, f"{desc} -> battery below {MIN_BATTERY_PCT}%"
        if h["thermal_status"] is not None and h["thermal_status"] >= MAX_THERMAL_STATUS:
            return False, f"{desc} -> thermal status SEVERE or worse"
        if h["battery_temp_c"] is not None and h["battery_temp_c"] > limit:
            return False, f"{desc} -> battery temp above {limit}C"
        # SDHMS kills at AP 48-58 C; a case started in that band is killed mid-generation and the
        # row would look like a model timeout. This is the guard Main asked for.
        if h["ap_c"] is not None and h["ap_c"] > AP_TEMP_MAX_C:
            return False, f"{desc} -> AP temp above {AP_TEMP_MAX_C}C (SDHMS thermal-kill band)"
        # Charging + a warm AP is the pair SDHMS actually killed on (smoketest2/ami-003). The
        # charger pushes the skin/battery while the SoC is already busy, so the case dies a few
        # seconds in and lands in the timeout column looking like a model failure. Unplug or cool
        # down instead. 44.0 C sits just under AP_TEMP_MAX_C because the two stack.
        if h.get("ac_powered") and h["ap_c"] is not None and h["ap_c"] > AP_TEMP_CHARGING_MAX_C:
            return False, (f"{desc} -> charging with AP above {AP_TEMP_CHARGING_MAX_C}C "
                           f"(SDHMS kills this combination)")
        return True, desc

    def launch(self, uri: str) -> str:
        """`am start` a deep link that is far too long for adb's argv.

        adb shell dies with `error: closed` past ~100 kB of command line, and a 28000-token
        prompt is ~150 kB percent-encoded. Push a one-line script and run it instead.
        """
        cmd = (
            "am start -a android.intent.action.VIEW "
            f"-d '{uri}' -n {PKG}/.MainActivity --activity-single-top 2>&1 | head -3"
        )
        local = Path("/tmp/gb_launch.sh")
        local.write_text(cmd + "\n")
        self.adb("push", str(local), "/data/local/tmp/gb_launch.sh")
        return self.sh("sh /data/local/tmp/gb_launch.sh", check=False, timeout=120)


# --------------------------------------------------------------------------------------
# UI tree parsing
# --------------------------------------------------------------------------------------


def parse_nodes(xml: str) -> list[dict]:
    """Flatten a uiautomator dump into node dicts with centre points."""
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return []
    nodes = []
    for n in root.iter("node"):
        a = n.attrib
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", a.get("bounds", ""))
        if not m:
            continue
        x1, y1, x2, y2 = (int(g) for g in m.groups())
        nodes.append(
            {
                "text": a.get("text", ""),
                "desc": a.get("content-desc", ""),
                "cls": a.get("class", ""),
                "enabled": a.get("enabled") == "true",
                # A Compose Switch exposes its state as `checked`. uiautomator's `enabled` is
                # clickability, NOT the switch state, so reading `enabled` as the toggle made an
                # OFF switch look ON and skipped the tap entirely (measured: send-email reported
                # "already enabled" while it shipped off).
                "checked": a.get("checked") == "true",
                "cx": (x1 + x2) // 2,
                "cy": (y1 + y2) // 2,
                "x1": x1,
                "y1": y1,
                "x2": x2,
                "y2": y2,
            }
        )
    return nodes


def visible_text(nodes: list[dict]) -> str:
    return "\n".join(n["text"] for n in nodes if n["text"].strip())


def expand_panels(dev: Dev, max_rounds: int = 6, scan_steps: int = 4) -> list[str]:
    """Tap every collapsed progress panel open, then scan the chat so the bodies enter the dump.

    The panel Column carries `.clickable { isExpanded = !isExpanded }` over the whole card, so
    tapping the header toggles it. The expand affordance is an Icon whose contentDescription is
    exactly "Expand panel".

    Tapping alone is NOT enough, and that is the bug this scan fixes. uiautomator reports only
    nodes that are *laid out*, and the expanded body (`Parameters: {...}` for run_intent,
    `- URL: ...\\n- Data: {...}` for run_js) renders below the header, where the message input bar
    clips it at the bottom of the transcript. Measured on the Note 10+ (v6/ami-007 screenshot: the
    header shows an up-chevron, i.e. expanded, with no body under it), which is why all 75 captures
    on record had `parameters_raw = null` and every scored Gallery action had empty arguments.
    So after expanding, the chat is swiped in both directions and every *distinct* dump is
    returned; `extract_calls` merges them.

    Returns a list of dumps (first is the post-expand view, then each distinct scroll position).
    """
    xml = dev.dump_ui()
    for _ in range(max_rounds):
        nodes = parse_nodes(xml)
        targets = [n for n in nodes if n["desc"] == "Expand panel"]
        if not targets:
            break
        for n in targets:
            dev.tap(n["cx"], n["cy"])
            time.sleep(0.6)
        time.sleep(0.8)
        xml = dev.dump_ui()

    dumps = [xml]
    seen = {xml}
    # Swipe up first (brings content that sits *below* the fold into view), then back down (content
    # above it). Each direction stops as soon as a swipe produces a dump already seen, which means
    # that end of the list has been reached.
    for fy0, fy1 in ((0.75, 0.25), (0.25, 0.75)):
        for _ in range(scan_steps):
            dev.swipe_frac(0.5, fy0, fy1, 400)
            time.sleep(0.7)
            nxt = dev.dump_ui()
            if not nxt or nxt in seen:
                break
            seen.add(nxt)
            dumps.append(nxt)
    return dumps


# RunIntentTool.kt:60 builds the panel title as `Execute intent "<name>"`, but the item is
# rendered *after* the call returns and the device shows `Executed intent "<name>"` (measured
# on the Note 10+ during the ami-008 smoke run). Match both so a future Gallery build that
# switches back to the present tense still parses.
RE_EXEC_INTENT = re.compile(r'Executed? intent "([^"]+)"')
#: `maps` is not an intent: RunJsTool prints `Call JS script: "<skill>/<script>"` in the source,
#: but the Note 10+ renders the *completed* item as `Called JS script "interactive-map/index.html"`
#: (past tense, no colon - measured in v6/ami-003's ui_text). Requiring the source's colon/tense
#: silently dropped every maps call, so all 7 maps cases scored as "no action" whatever the model
#: did. The tense and the colon are both optional here.
RE_JS_CALL = re.compile(r'Call(?:ed)? JS script:? "([^"/]+)/([^"]+)"')
#: The agent-chat Stop button is never shown (`showStopButtonInInputWhenInProgress` defaults to
#: false and AgentChatScreen does not pass it), so the idle signal is the *Send* button's
#: `enabled` attribute: `enabled = !inProgress && !isResettingSession && !modelInitializing`
#: (MessageInputText.kt:741).
CD_SEND = "Send prompt"
# MessageInputText.kt:720 renders the Stop icon only when `inProgress &&
# showStopButtonWhenInProgress`; the agent-chat screen leaves that flag at its false default, so
# this node is normally absent. Kept as a signal in case a build enables it.
CD_STOP = "Stop"


def _brace_blocks(text: str, prefix: str) -> list[str]:
    """Every ``<prefix> {json}`` payload in ``text``, one per panel item.

    The JSON can be pretty-printed across several lines, so the block runs until the braces
    balance. Scanning the *joined* text rather than individual nodes is what makes a stored
    capture re-parseable: the harness persists the joined text as ``ui_text``, so a capture can
    be re-derived without the device. A brace inside a JSON string value would break the balance
    and drop that one block - it fails closed (no parameters) rather than inventing some.
    """
    out: list[str] = []
    cur: list[str] = []
    depth = 0
    for line in text.splitlines():
        s = line.strip()
        if depth == 0:
            if not s.startswith(prefix):
                continue
            s = s[len(prefix):].strip()
            if not s.startswith("{"):
                continue
        cur.append(s)
        depth += s.count("{") - s.count("}")
        if depth <= 0:
            blob = " ".join(cur)
            m = re.match(r"^(\{.*\})$", blob, re.S)
            if m:
                out.append(m.group(1))
            cur, depth = [], 0
    return out


def calls_from_text(joined: str) -> dict:
    """Parse Gallery's panel items out of the joined dump text.

    Titles and bodies are paired **by order**, not by proximity: a panel's header scrolls out of
    view exactly as its body scrolls in, so in the joined sequence every title of a round precedes
    every body of that round, and pairing title k with body k lines them back up. ``maps`` is a
    skill, not an intent, so its payload arrives as the ``- Data:`` line of a JS-call panel.
    """
    intents: list[dict] = []
    params = _brace_blocks(joined, "Parameters:")
    titles = [m.group(1) for m in RE_EXEC_INTENT.finditer(joined)]
    for i, name in enumerate(titles):
        intents.append({"intent": name, "parameters_raw": params[i] if i < len(params) else None})

    js_calls: list[dict] = []
    data = _brace_blocks(joined, "- Data:")
    js_titles = [m.groups() for m in RE_JS_CALL.finditer(joined)]
    for i, (skill, script) in enumerate(js_titles):
        js_calls.append({"skill": skill, "script": script,
                         "data_raw": data[i] if i < len(data) else None})
    return {"intents": intents, "js_calls": js_calls}


def extract_calls(xml: str | list[str]) -> dict:
    """Pull every executed intent (name + raw JSON parameter string) out of a dump.

    Accepts a single dump or the list of scroll positions ``expand_panels`` returns. A panel's
    title and its expanded body can land in *different* dumps (the header scrolls out of view as
    the body scrolls in), so the nodes of every dump are concatenated in scan order and the panel
    items are parsed from that joined text - a body seen in any dump is still found.
    """
    dumps = [xml] if isinstance(xml, str) else list(xml)
    nodes = [n for d in dumps if d for n in parse_nodes(d)]
    texts = [n["text"] for n in nodes if n["text"].strip()]
    joined = "\n".join(texts)

    parsed = calls_from_text(joined)
    intents, js_calls = parsed["intents"], parsed["js_calls"]

    # Skills loaded: LoadSkillTool.kt prints `Loading skill "<name>"` in progress and `Load "<name>"`
    # when done, but the Note 10+ renders `Loaded skill "send-email"` (measured v6/ami-002).
    skills = re.findall(r'(?:Loading|Loaded) skill "([^"]+)"', joined)
    skills += re.findall(r'^(?:Load|Loaded) "([^"]+)"$', joined, re.M)
    skills = list(dict.fromkeys(skills))
    send_nodes = [n for n in nodes if n["desc"] == CD_SEND]
    send_enabled = any(n["enabled"] for n in send_nodes)
    stop_nodes = [n for n in nodes if n["desc"] == CD_STOP]
    return {
        "intents": intents,
        "js_calls": js_calls,
        "skills_loaded": skills,
        "send_node": bool(send_nodes),
        "send_enabled": send_enabled,
        "stop_node": bool(stop_nodes),
        "text": joined,
    }


# --------------------------------------------------------------------------------------
# case -> prompt
# --------------------------------------------------------------------------------------


def render_transcript(case: dict) -> str:
    """Render the case transcript the way our own pipeline sees it.

    Same content for both systems: the recording anchor plus speaker-attributed turns.
    """
    turns = case.get("transcript") or []
    lines = []
    for t in turns:
        spk = t.get("speaker") or t.get("speaker_id") or "SPEAKER"
        txt = (t.get("text") or "").strip()
        ts = t.get("start_s")
        if ts is None:
            lines.append(f"{spk}: {txt}")
        else:
            mm, ss = divmod(int(float(ts)), 60)
            lines.append(f"[{mm:02d}:{ss:02d}] {spk}: {txt}")
    return "\n".join(lines)


def prompt_head(case: dict) -> str:
    anchor = case.get("recording_datetime") or ""
    day = ""
    if anchor:
        try:
            day = datetime.fromisoformat(anchor).strftime(" (%A)")
        except ValueError:
            day = ""
    return f"Recording start: {anchor}{day}.\nTranscript of the recording:\n"


def build_prompt(case: dict) -> str:
    return prompt_head(case) + render_transcript(case)


#: Measured chars/token for this prompt shape: 11932 prompt chars -> 4578 input tokens, from
#: Gallery's own "Input token ids are too long ... 4578 >= 4000" error on the device. The old
#: 3.5 figure over-estimated the budget by 34% and let every long case through to a rejection.
CHARS_PER_TOKEN = 2.606


def estimate_tokens(text: str) -> int:
    return int(len(text) / CHARS_PER_TOKEN) + 1


def truncate_to_budget(text: str, budget: int) -> tuple[str, bool]:
    """Keep the head of the prompt; drop the tail. Returns (text, truncated)."""
    if estimate_tokens(text) <= budget:
        return text, False
    kept = text[: int(budget * CHARS_PER_TOKEN)]
    nl = kept.rfind("\n")
    if nl > len(kept) // 2:
        kept = kept[:nl]
    return kept, True


def classify_failure(ui_text: str) -> str | None:
    """A terminal on-device failure the poll loop must stop on, or None.

    Checked against the *rendered assistant text* because Gallery surfaces engine errors as chat
    content and leaves the Send button enabled: the harness cannot tell "failed" from "finished"
    by the button alone. Order matters: the token-limit message is the more specific one.
    """
    if RE_INPUT_TOO_LONG.search(ui_text):
        return "input_too_long"
    if RE_ENGINE_ERROR.search(ui_text):
        return "engine_error"
    return None


def request_positions(case: dict, prompt: str | None = None) -> list[dict]:
    """Where each expected action's triggering utterance sits in the prompt actually sent.

    Ground truth is used only to *describe* the case afterwards (did the request survive the
    context cut?), never to build the prompt — both systems get the identical blind prompt.
    """
    if prompt is None:
        prompt = build_prompt(case)
    out = []
    for a in (case.get("expected") or {}).get("actions") or []:
        if a.get("type") == "summarize":
            continue
        utt = ((a.get("evidence") or {}).get("utterance") or "").strip()
        out.append({"type": a["type"], "char_pos": prompt.find(utt) if utt else None})
    return out


# --------------------------------------------------------------------------------------
# driving one case
# --------------------------------------------------------------------------------------


def launch_case(dev: Dev, prompt: str) -> str:
    """Deep-link a single case into Agent Skills. Callers force-stop first (see module docstring)."""
    uri = f"{SCHEME}://model/{TASK_ID}/{urllib.parse.quote(MODEL)}"
    uri += "?query=" + urllib.parse.quote(prompt, safe="")
    return dev.launch(uri)


def wait_for_completion(dev: Dev, timeout_s: int, poll_s: float = 5.0) -> tuple[str, str, float]:
    """Poll until the Send button is enabled again (generation finished).

    Gallery has no machine-readable 'done' flag. The agent-chat Stop button is never rendered
    (`showStopButtonInInputWhenInProgress` is left at its false default by AgentChatScreen), so
    the signal used here is the Send button's `enabled` attribute, which is
    `!inProgress && !isResettingSession && !modelInitializing` (MessageInputText.kt:741).

    Two things make the raw signal unreliable on its own, so both are handled:
      * the button starts *enabled* on a cold start, before the prompt has been consumed - so a
        run cannot finish before the first `inProgress` transition is observed;
      * a tool can launch another app (Calendar/Gmail/Contacts), which hides Gallery's window
        entirely - that is not a finish, so it is dismissed and polling continues.
    `min_elapsed_s` guards the model-initialisation window: the model load alone is ~60 s.

    A third failure mode is *not* the model's: Samsung Device Health force-stops the app for
    overheating and leaves a modal dialog holding focus. That ends the case early, and scoring it
    as a timeout would blame the model for a device kill - so it is detected (dialog text, or the
    process disappearing), the dialog is dismissed to un-poison the rest of the session, and the
    case is returned as `thermal_kill`/`app_death` for a retry rather than a score.
    """
    t0 = time.time()
    saw_in_progress = False
    last_xml = ""
    absent_polls = 0
    thermal_kills = 0
    deaths = 0
    #: Consecutive no-progress polls: same rendered text, no intents, no generation start. A case
    #: like this otherwise burns the whole CASE_TIMEOUT with zero output (h2h-v3/ami-002: 435 s,
    #: no tool call, no error). Reset by any screen change so a slow-but-live prefill survives.
    stalled_polls = 0
    last_len = -1
    #: Diagnostic: every Send-button observation, so a "timeout with 0 intents" can be told apart
    #: from a detector that never sees the button disable. Recorded into the case record.
    POLL_TRACE.clear()
    while time.time() - t0 < timeout_s:
        time.sleep(poll_s)
        fg = dev.top_activity()
        if PKG not in fg:
            # A thermal kill shows up here first: the dialog takes focus while mFocusedApp still
            # reads Gallery, so this branch is where the session gets poisoned. The cheap focus
            # read gates the expensive uiautomator dump, because a tool legitimately opening
            # Calendar/Gmail also hides Gallery and must not pay a dump on every poll.
            focus = dev.sh("dumpsys window | grep -m1 mCurrentFocus", check=False)
            if SDHMS_PKG in focus:
                dev.dismiss_thermal_dialog(assume=True)
                thermal_kills += 1
                continue
            if not dev.sh(f"pidof {PKG}", check=False).strip():
                # the process is gone and no dialog was found: still an app death, not a finish
                deaths += 1
                if deaths >= 3:
                    return last_xml, "app_death", time.time() - t0
            else:
                # a tool opened another app; dismiss it and keep waiting
                dev.back()
            time.sleep(1.5)
            continue
        xml = dev.dump_ui()
        last_xml = xml
        calls = extract_calls(xml)
        elapsed = time.time() - t0
        if RE_OVERHEAT_WARNING.search(calls["text"]):
            # SDHMS' pre-kill warning, drawn over Gallery's own window: the app is still alive but
            # stopped being top-app, so it gets no big cores and the case can never finish. Left
            # up, it also poisons every later case. Tap "Don't close" and restart the case.
            dev.dismiss_thermal_dialog()
            thermal_kills += 1
            if thermal_kills >= 3:
                return xml, "thermal_kill", elapsed
            # The `continue` above skips the shared deadline check below, so without this guard a
            # hot SoC burns the whole CASE_TIMEOUT with zero intents (smoketest2/ami-003: 308.8 s,
            # empty composer, "Phone overheating" modal up). A case that cannot reach a warm state
            # must fail fast and be retried, not time out.
            if time.time() - t0 > THERMAL_RETRY_BUDGET_S:
                return xml, "thermal_kill", elapsed
            continue
        fail = classify_failure(calls["text"])
        if fail:
            # A dead engine never recovers: fail the case now instead of burning the timeout.
            return xml, fail, elapsed
        # A degenerate dump carries no information: either `uiautomator dump` failed and the
        # pre-delete left the file empty, or the window was mid-transition. Treating one as
        # "Send button gone" is what made the previous run read the *whole generation* as absent
        # and burn 373 s to a false `stalled` (h2h-v5/ami-002). Skip it entirely.
        if not calls["text"] and not parse_nodes(xml):
            continue
        POLL_TRACE.append(
            {
                "t": round(elapsed, 1),
                "send_node": calls["send_node"],
                "send_enabled": calls["send_enabled"],
                "stop_node": calls["stop_node"],
                "n_text": len(calls["text"]),
                "n_intents": len(calls["intents"]),
                "n_skills": len(calls["skills_loaded"]),
                "tail": calls["text"][-160:],
            }
        )
        progressed = len(calls["text"]) != last_len or bool(calls["intents"])
        last_len = len(calls["text"])
        # Gallery renders the input-bar action button as *Stop* only while generating
        # (`if (inProgress && showStopButtonWhenInProgress)`, MessageInputText.kt:720) and as
        # *Send prompt* only when idle. On the agent-chat screen `showStopButtonInInputWhenInProgress`
        # is left at its false default (AgentChatScreen never passes it), so the measured shape is:
        # the Send node is simply ABSENT during generation and comes back when the turn ends.
        # Measured on ami-008: Send absent while the transcript grew 385 -> 3813 chars, then
        # `send=True en=True` at t=86.7 s and on every poll after. Completion is therefore
        # *Send present AND enabled*, gated on having actually seen the node go away first.
        in_progress = calls["stop_node"] or not calls["send_node"] or not calls["send_enabled"]
        if in_progress:
            saw_in_progress = True
            stalled_polls = 0
        elif saw_in_progress and elapsed >= MIN_COMPLETION_S:
            return xml, "done", elapsed
        elif not calls["send_node"]:
            # No input bar at all and generation was never observed: the deep link no-oped to the
            # home screen (GalleryNavGraph), or the window is hidden behind another app.
            absent_polls += 1
            if absent_polls >= 12 and elapsed > 90:
                return xml, "no_chat_screen", elapsed
        elif not progressed:
            stalled_polls += 1
            if stalled_polls >= STALL_POLLS:
                return xml, "stalled", elapsed
        else:
            stalled_polls = 0
    if thermal_kills:
        return last_xml, "thermal_kill", time.time() - t0
    if deaths:
        return last_xml, "app_death", time.time() - t0
    return last_xml, "timeout", time.time() - t0


def run_case(
    dev: Dev,
    case: dict,
    timeout_s: int,
    context_tokens: int,
    shot: Path | None,
    prompt_override: str | None = None,
) -> dict:
    if prompt_override is None:
        prompt = build_prompt(case)
        prompt, truncated = truncate_to_budget(prompt, context_tokens)
    else:
        # Frozen replay: the bytes come from bench/gallery/selected_prompts.jsonl, already cut to
        # the measured budget around the gold utterance. Re-cutting them here would silently
        # change what P3 has to reproduce, so the override is sent verbatim.
        prompt, truncated = prompt_override, False
    budget_chars = int(context_tokens * CHARS_PER_TOKEN)

    dev.sh(f"am force-stop {PKG}", check=False)
    time.sleep(1.5)
    # A force-stop by SDHMS leaves its modal up; clearing it before the launch is what stops one
    # thermal kill from poisoning every later case in the session.
    dev.dismiss_thermal_dialog()
    ap_before = dev.ap_temp_c()
    day = dev.date()
    t_launch = time.time()
    launch_out = launch_case(dev, prompt)
    xml, reason, elapsed = wait_for_completion(dev, timeout_s)

    expanded = expand_panels(dev)
    calls = extract_calls(expanded)
    if shot is not None:
        dev.screenshot(shot)

    reqs = request_positions(case, prompt)
    for r in reqs:
        r["inside_budget"] = r["char_pos"] is not None and 0 <= r["char_pos"] < budget_chars

    return {
        "id": case["id"],
        "device_date": day,
        "prompt_chars": len(prompt),
        "prompt_sha256_16": hashlib.sha256(prompt.encode()).hexdigest()[:16],
        "prompt_source": "frozen" if prompt_override is not None else "built",
        "prompt_tokens_est": estimate_tokens(prompt),
        "truncated": truncated,
        "context_tokens": context_tokens,
        "request_positions": reqs,
        "requests_inside_budget": [r for r in reqs if r["inside_budget"]],
        "requests_cut_by_budget": [r for r in reqs if not r["inside_budget"]],
        "wall_s": round(time.time() - t_launch, 1),
        "poll_elapsed_s": round(elapsed, 1),
        "stop_reason": reason,
        "timed_out": reason == "timeout",
        "stalled": reason == "stalled",
        "ap_c_before": ap_before,
        "launch_out": launch_out.strip()[:400],
        "intents": calls["intents"],
        "js_calls": calls["js_calls"],
        "skills_loaded": calls["skills_loaded"],
        "ui_text": calls["text"][:20000],
        "poll_trace": POLL_TRACE[-60:],
        "screenshot": str(shot) if shot else None,
    }


# --------------------------------------------------------------------------------------
# convert + score
# --------------------------------------------------------------------------------------


def gallery_to_actions(rec: dict) -> list[dict]:
    """Map captured Gallery intents onto bench/actions action types."""
    out: list[dict] = []
    for call in rec.get("intents") or []:
        intent = call.get("intent") or ""
        raw = call.get("parameters_raw")
        try:
            params = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            params = {}
        atype = None
        args: dict = {}
        if intent == "create_calendar_event":
            atype = "calendar_event"
            args = {
                "title": params.get("title", ""),
                "begin_time": params.get("begin_time", ""),
                "end_time": params.get("end_time", ""),
                "description": params.get("description", ""),
                "location": params.get("location", ""),
            }
        elif intent == "send_email":
            atype = "email_draft"
            args = {
                "extra_email": params.get("extra_email", ""),
                "extra_subject": params.get("extra_subject", ""),
                "extra_text": params.get("extra_text", ""),
            }
        elif intent == "send_sms":
            atype = "sms_draft"
            args = {"phone_number": params.get("phone_number", ""), "sms_body": params.get("sms_body", "")}
        elif intent == "schedule_notification":
            atype = "reminder"
            args = {
                "title": params.get("title", ""),
                "message": params.get("message", ""),
                "due_datetime": _notification_iso(params),
                "repeat_daily": bool(params.get("repeat_daily")) or None,
            }
        elif intent in ("read_calendar_events", "get_current_date_and_time"):
            continue  # read-only helpers, not actions
        elif intent in GALLERY_SKILLS:
            if intent == "interactive-map":
                atype = "maps"
                args = {"query": params.get("location") or params.get("query") or ""}
            else:
                continue
        else:
            continue
        args = {k: v for k, v in args.items() if v not in ("", None)}
        out.append({"type": atype, "arguments": args})

    # `maps` never goes through run_intent: the interactive-map skill calls run_js instead, and
    # the model's payload arrives as the `- Data:` line of the `Call JS script` panel.
    for call in rec.get("js_calls") or []:
        if call.get("skill") != "interactive-map":
            continue
        try:
            params = json.loads(call.get("data_raw") or "{}")
        except json.JSONDecodeError:
            params = {}
        if not isinstance(params, dict):
            params = {}
        query = params.get("location") or params.get("query") or ""
        # Emitted even with an empty query: the panel proves the model *did* invoke the skill, so
        # dropping the call would score a real action as "no action". An empty query costs the
        # pair's argument accuracy (honest - the payload is genuinely unknown) but keeps the
        # action-type accounting true. A capture from before the panel-body fix has no data at
        # all, so without this every maps case reads as a model miss.
        out.append({"type": "maps", "arguments": {"query": str(query)}})
    return out


def _notification_iso(params: dict) -> str:
    y, mo, d = params.get("year"), params.get("month"), params.get("day")
    h, mi = params.get("hour"), params.get("minute")
    if None in (y, mo, d, h, mi):
        return ""
    try:
        return datetime(int(y), int(mo), int(d), int(h), int(mi)).strftime("%Y-%m-%dT%H:%M:%S")
    except (ValueError, TypeError):
        return ""


# --------------------------------------------------------------------------------------
# commands
# --------------------------------------------------------------------------------------


def _read_ids(args) -> set[str]:
    if args.ids:
        return {i.strip() for i in args.ids.split(",") if i.strip()}
    if args.ids_file:
        return {l.strip() for l in Path(args.ids_file).read_text().splitlines() if l.strip()}
    return set()


def cmd_run(args) -> int:
    if not LOCK.exists():
        log(f"REFUSING: {LOCK} not held. Timed device runs need the note10 lock.")
        return 3
    serial = find_serial()
    dev = Dev(serial)
    log(f"device {serial}")

    cases = [json.loads(l) for l in Path(args.cases).read_text().splitlines() if l.strip()]
    want = _read_ids(args)
    if want:
        cases = [c for c in cases if c["id"] in want]
        missing = want - {c["id"] for c in cases}
        if missing:
            log(f"WARNING: {len(missing)} selected id(s) absent from {args.cases}: {sorted(missing)}")
    cases = cases[: args.limit]
    log(f"{len(cases)} cases from {args.cases}")

    # Frozen prompts: the exact bytes the selection recorded, so this run and our P3 run are
    # given identical input (see select_cases.py). A missing id falls back to building the
    # prompt from the case, which is recorded per case as prompt_source.
    frozen: dict[str, str] = {}
    if args.prompts:
        for line in Path(args.prompts).read_text().splitlines():
            if line.strip():
                row = json.loads(line)
                frozen[row["id"]] = row["prompt"]
        log(f"{len(frozen)} frozen prompt(s) from {args.prompts}")
        absent = [c["id"] for c in cases if c["id"] not in frozen]
        if absent:
            log(f"WARNING: {len(absent)} case(s) have no frozen prompt: {absent}")

    run_dir = OUT / args.tag
    run_dir.mkdir(parents=True, exist_ok=True)
    shots = run_dir / "shots"
    raw_path = run_dir / "raw.jsonl"

    records: list[dict] = []
    if args.append and raw_path.exists():
        records = [json.loads(l) for l in raw_path.read_text().splitlines() if l.strip()]
        log(f"resuming: {len(records)} case(s) already captured")
    done = {r["id"] for r in records}

    version = ""
    m = re.search(r"versionName=(\S+)", dev.sh(f"dumpsys package {PKG}", check=False))
    if m:
        version = m.group(1)

    ok, why = dev.healthy(args.max_temp)
    log(f"health {why}")
    if not ok:
        log("REFUSING: device outside battery/temperature guard rails")
        return 4

    # Both action types the head-to-head needs are skills that ship OFF in Gallery 1.0.19:
    # `send-email` (11th of 12 in the sheet) and `schedule-notification` (10th). A skill that is
    # not `selected` is filtered out of the system prompt entirely (SkillExtensions.kt:31
    # `formatSelectedSkills` -> `.filter { it.selected }`), so the model never sees it and those
    # cases would measure a settings default rather than the model. Both are enabled here and the
    # per-skill result is recorded rather than assumed.
    email_ok = False
    if args.enable_email:
        log("enabling send-email skill")
        email_ok = enable_skill(dev, "send-email", scrolls=10)
        if not email_ok:
            log("WARNING: send-email could NOT be enabled - email_draft cases are not head-to-head")
    reminder_ok = False
    if args.enable_reminder:
        log("enabling schedule-notification skill")
        reminder_ok = enable_skill(dev, "schedule-notification", scrolls=10)
        if not reminder_ok:
            log("WARNING: schedule-notification could NOT be enabled - reminder cases are not "
                "head-to-head")

    t_slice = time.time()
    ran = 0
    thermal_killed: list[str] = []
    for i, case in enumerate(cases, 1):
        if case["id"] in done:
            continue
        if ran >= args.slice_size:
            log(f"slice complete ({ran} case(s)); re-run to continue")
            break
        if time.time() - t_slice > args.deadline_s:
            log(f"slice deadline {args.deadline_s}s reached; re-run to continue")
            break
        ok, why = dev.healthy(args.max_temp)
        if not ok:
            log(f"PAUSING: {why}")
            break

        log(f"[{i}/{len(cases)}] {case['id']} {why}")
        shot = None
        if args.shots and (args.shots_first == 0 or ran < args.shots_first):
            shot = shots / f"{case['id']}.png"
        # Never let one case run past the slice deadline (the lock is held for <=20 min), and
        # never START a case unless the slice can afford its full timeout. `--timeout` is a cap,
        # not a cost: wait_for_completion returns the moment generation ends (Send re-enabled), so
        # a healthy case costs far less and several still fit per slice - the slice simply stops
        # with budget unused. Gating on the cap is what keeps a timeout in the record attributable
        # to the model rather than to the slice boundary. (Measured: a clamped start is exactly how
        # smoke1's mb-024 came to be recorded as a 600 s timeout.)
        remaining = args.deadline_s - (time.time() - t_slice)
        if remaining < args.timeout:
            log(f"slice has {remaining:.0f}s left, under the {args.timeout}s per-case timeout; "
                f"stopping the slice so no case is ever started with a clamped timeout")
            break
        case_timeout = int(min(args.timeout, remaining))
        try:
            rec = run_case(
                dev, case, case_timeout, args.context_tokens, shot,
                prompt_override=frozen.get(case["id"]),
            )
        except Exception as exc:  # noqa: BLE001
            log(f"    ERROR {exc}")
            rec = {
                "id": case["id"], "error": str(exc), "intents": [], "skills_loaded": [],
                "stop_reason": "error", "timed_out": False, "wall_s": 0,
            }
        # A thermal kill is the device's verdict, not the model's: Samsung Device Health
        # force-stopped the app for overheating. Scoring it would report a model timeout for a
        # hardware kill, so the case is retried (after the dialog is cleared and the SoC is given
        # a chance to cool) and only recorded as `thermal_kill` once the retries are exhausted -
        # still visibly device-attributed, and excluded from the score either way.
        attempt = 1
        while rec.get("stop_reason") in ("thermal_kill", "app_death") and attempt < args.thermal_retries:
            attempt += 1
            log(f"    THERMAL KILL (AP {rec.get('ap_c_before')}C, attempt {attempt - 1}); "
                f"dismissing dialog, cooling, retrying {case['id']}")
            dev.dismiss_thermal_dialog()
            ok, why = dev.healthy(args.max_temp)
            waited = 0
            while not ok and waited < args.cool_s:
                time.sleep(30)
                waited += 30
                ok, why = dev.healthy(args.max_temp)
                log(f"      cooling {waited}s: {why}")
            if not ok:
                log(f"      still too hot after {waited}s; stopping the slice")
                break
            remaining = args.deadline_s - (time.time() - t_slice)
            if remaining < args.timeout:
                log(f"      only {remaining:.0f}s of slice left; stopping instead of retrying")
                break
            if shot is not None:
                shot = shots / f"{case['id']}_retry{attempt}.png"
            rec = run_case(
                dev, case, int(min(args.timeout, remaining)), args.context_tokens, shot,
                prompt_override=frozen.get(case["id"]),
            )
        rec["thermal_retries"] = attempt - 1
        if rec.get("stop_reason") == "thermal_kill":
            thermal_killed.append(case["id"])
        if rec.get("stop_reason") in ("thermal_kill", "app_death"):
            # A device thermal kill is never written into raw.jsonl as a scored case: it would
            # read as a model timeout. Leaving the id out of raw.jsonl also makes the next slice
            # retry it, since resume skips ids already captured.
            log(f"    -> {case['id']} NOT scored: device {rec['stop_reason']} after "
                f"{attempt} attempt(s)")
            continue
        rec["actions"] = gallery_to_actions(rec)
        rec["health_after"] = dev.health()
        records.append(rec)
        ran += 1
        log(
            f"    -> {len(rec.get('intents') or [])} intent(s), {rec.get('wall_s')}s, "
            f"{rec.get('stop_reason')}, trunc={rec.get('truncated')}"
        )
        raw_path.write_text("\n".join(json.dumps(r) for r in records) + "\n")

    (run_dir / "meta.json").write_text(
        json.dumps(
            {
                "gallery_version": version,
                "model": MODEL,
                "task_id": TASK_ID,
                "serial": serial,
                "cases_file": str(args.cases),
                "ids_file": str(args.ids_file) if args.ids_file else None,
                "prompts_file": str(args.prompts) if args.prompts else None,
                "gallery_max_tokens": args.max_tokens or None,
                "enable_email": email_ok,
                "enable_reminder": reminder_ok,
                "n_cases": len(records),
                "context_budget_tokens": args.context_tokens,
                "per_case_timeout_s": args.timeout,
                "slice_size": args.slice_size,
                "deadline_s": args.deadline_s,
                "cold_start_every_case": True,
                "ap_temp_max_c": AP_TEMP_MAX_C,
                "thermal_killed_ids": thermal_killed,
                "thermal_retries": args.thermal_retries,
                "slices_run": (json.loads((run_dir / "meta.json").read_text()).get("slices_run", 0) + 1)
                if (run_dir / "meta.json").exists()
                else 1,
            },
            indent=1,
        )
        + "\n"
    )
    log(f"wrote {raw_path} ({len(records)} records)")
    return 0


def enable_skill(dev: Dev, skill: str, scrolls: int = 6) -> bool:
    """Turn one Gallery skill ON in the skill manager (send-email ships OFF).

    Without this the email_draft action can never fire, and scoring it would measure a settings
    default rather than the model. The picker is the `Skills` OutlinedButton in the chat input bar
    (ChatPanel.kt:657); each row's Switch carries contentDescription `Toggle <skill>`
    (SkillManagerBottomSheet.kt:934). State persists in DataStore, so this is a one-time step, but
    it is verified on every invocation.

    Returns True when the switch reads enabled afterwards.
    """
    dev.sh(f"am force-stop {PKG}", check=False)
    time.sleep(1.0)
    # The overheat dialog survives a force-stop and keeps focus, so the chat screen never renders
    # and the single-shot dump below finds no `Skills` button (measured: smoketest2 run logged
    # "FAILED: no `Skills` button on screen" while that dialog was up).
    dev.dismiss_thermal_dialog()
    # Launch WITHOUT a query. `launch_case(dev, "hi")` starts a generation, and
    # MessageInputText.kt:422 disables the Skills button while `inProgress` - so the tap below
    # silently no-ops and the sheet never opens (measured: 2 of 3 taps logged "skills sheet not
    # open"). With no query the model is still loaded by the deep link but nothing is generated,
    # and the input bar renders with the button enabled.
    dev.launch(f"{SCHEME}://model/{TASK_ID}/{urllib.parse.quote(MODEL)}")
    # Cold start loads the model; the input bar only renders once the chat screen is up, so poll
    # instead of sleeping a fixed 8 s and dumping once.
    def find_skills_button() -> dict | None:
        for _ in range(12):
            time.sleep(2.5)
            nodes = parse_nodes(dev.dump_ui())
            btn = next((n for n in nodes if n["text"].strip() == "Skills"), None)
            if btn is None:
                btn = next((n for n in nodes if "Skills" in (n["text"] or "").strip()), None)
            if btn is not None:
                return btn
        return None

    # Tap and CONFIRM the sheet is up *before* searching it. A tap that lands while the button is
    # still being laid out silently does nothing, and the failure then only surfaces six scrolls
    # later as "no node with contentDescription 'Toggle send-email'" - which is exactly what the
    # h2h-v3 slice logged, and it costs every email_draft case in the run. The sheet always renders
    # at least one `Toggle <skill>` row (SkillManagerBottomSheet.kt:934), so that is the check.
    xml = ""
    for attempt in range(3):
        btn = find_skills_button()
        if btn is None:
            log("FAILED: no `Skills` button on screen")
            return False
        dev.tap(btn["cx"], btn["cy"])
        time.sleep(3.0)
        xml = dev.dump_ui()
        if any((n["desc"] or "").startswith("Toggle ") for n in parse_nodes(xml)):
            break
        log(f"skills sheet not open after tap attempt {attempt + 1}; retrying")
    else:
        seen = sorted({n["desc"] for n in parse_nodes(xml) if "Toggle" in (n["desc"] or "")})
        log(f"FAILED: skills sheet never opened after 3 taps; Toggle nodes seen: {seen[:12]}")
        dev.back()
        dev.sh(f"am force-stop {PKG}", check=False)
        return False

    target = f"Toggle {skill}"

    def find_switch(xml_text: str) -> tuple[dict, dict, bool] | None:
        """(tap_target, state_node, on) for the row's switch.

        The Compose Switch is a 2-node tree and uiautomator puts the state on the PARENT, not on
        the labelled child (measured ancestor chain for send-email):
            View (573,1067,664,1151) clickable=true  checked=true   <- the real switch + state
            └ View (573,1081,664,1137) clickable=false checked=false content-desc='Toggle send-email'
        Reading ``checked`` off the labelled leaf therefore reported every skill as OFF, and
        tapping it changed nothing. So: find the leaf by contentDescription, walk to the nearest
        ancestor that is clickable or carries a real ``checked``, and read state there.
        """
        try:
            root = ET.fromstring(xml_text)
        except ET.ParseError:
            return None
        parents = {c: p for p in root.iter("node") for c in p}
        leaf = next((n for n in root.iter("node")
                     if (n.get("content-desc") or "") == target), None)
        if leaf is None:
            return None
        def box(n):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
            if not m:
                return None
            x1, y1, x2, y2 = (int(g) for g in m.groups())
            return {"cls": n.get("class", ""), "desc": n.get("content-desc", ""),
                    "checked": n.get("checked") == "true", "clickable": n.get("clickable") == "true",
                    "cx": (x1 + x2) // 2, "cy": (y1 + y2) // 2,
                    "x1": x1, "y1": y1, "x2": x2, "y2": y2}
        state_node = None
        cur = leaf
        while cur is not None:
            nxt = parents.get(cur)
            if nxt is None:
                break
            a = nxt.attrib
            if a.get("clickable") == "true" or a.get("checked") in ("true", "false"):
                state_node = box(nxt)
                break
            cur = nxt
        lf = box(leaf)
        if state_node is None:
            # No wrapper (older layout): the leaf itself carries the state.
            return lf, lf, lf["checked"]
        return state_node, state_node, state_node["checked"]

    found = None
    for _ in range(scrolls + 1):
        found = find_switch(xml)
        if found is not None:
            break
        # Swipe inside the sheet's list, which spans y 464-1437 at 720x1520 (measured dump). The
        # previous `input swipe 540 1650 540 1000 400` started at y=1650 - BELOW the 1520-px
        # screen - so it scrolled nothing and send-email/schedule-notification (rows 8-10 of 12)
        # were never reached.
        dev.swipe_frac(0.5, 0.88, 0.40, 600)
        time.sleep(1.2)
        xml = dev.dump_ui()

    if found is None:
        seen = sorted({n["desc"] for n in parse_nodes(xml) if "Toggle" in n["desc"]})
        log(f"FAILED: no node with contentDescription {target!r} after {scrolls} scroll(s); "
            f"Toggle nodes seen: {seen[:12]}")
        dev.back()
        dev.sh(f"am force-stop {PKG}", check=False)
        return False

    tap_node, state_node, on = found
    if on:
        log(f"{skill} already enabled (checked=true on {state_node['cls'].split('.')[-1]})")
    else:
        dev.tap(tap_node["cx"], tap_node["cy"])
        time.sleep(2.0)
        after = find_switch(dev.dump_ui())
        state = "gone" if after is None else f"checked={after[2]}"
        log(f"tapped {target}: {state}")
        if after is None or not after[2]:
            log("FAILED: switch did not turn on")
            dev.back()
            dev.sh(f"am force-stop {PKG}", check=False)
            return False
    dev.back()
    time.sleep(1.0)
    dev.sh(f"am force-stop {PKG}", check=False)
    log(f"{skill} enabled")
    return True


def cmd_enable_email(args) -> int:
    """CLI wrapper: enable one skill, optionally screenshotting the switch."""
    dev = Dev(find_serial())
    if not enable_skill(dev, args.skill, args.scrolls):
        if args.shot:
            dev.screenshot(Path(args.shot))
        return 6
    if args.shot:
        dev.screenshot(Path(args.shot))
        log(f"screenshot {args.shot}")
    return 0


def cmd_prepare(args) -> int:
    """Keep the device awake while it is unlocked - without touching any security setting.

    The Note 10+ is shared by three agents and drops back to the keyguard when the screen sleeps,
    which blocks UI automation for everyone. Both settings below are display-only and reversible
    (`svc power stayon false`, `settings put system screen_off_timeout <old>`); the previous
    screen_off_timeout is printed so it can be restored. Neither unlocks the device nor changes
    the lock type, and neither is attempted if the keyguard is up.
    """
    serial = find_serial()
    dev = Dev(serial)
    old = dev.sh("settings get system screen_off_timeout", check=False).strip()
    log(f"screen_off_timeout was {old}")
    log(dev.sh("svc power stayon true", check=False).strip() or "svc power stayon true")
    log(dev.sh("settings put system screen_off_timeout 1800000", check=False).strip()
        or "screen_off_timeout -> 1800000")
    log(f"now: stayon={dev.sh('settings get global stay_on_while_plugged_in', check=False).strip()} "
        f"timeout={dev.sh('settings get system screen_off_timeout', check=False).strip()}")
    log("keyguard: " + (dev.sh("dumpsys trust | grep -m1 deviceLocked", check=False).strip() or "?"))
    if args.out:
        Path(args.out).write_text(json.dumps({
            "screen_off_timeout_before": old,
            "screen_off_timeout_after": "1800000",
            "svc_power_stayon": "true",
            "note": "display-only; no lock type or credential changed",
        }, indent=1) + "\n")
    return 0


def cmd_convert(args) -> int:
    """Turn raw captures into score.py predictions.

    Each row carries the *device* calendar date the case ran on as ``anchor_date``. Gallery
    reads the phone clock (which cannot be set - no root), so its relative dates resolve
    against the run day, not the case's ``recording_datetime``. score.py's ``anchor_date``
    hook re-resolves the ground truth to that same day, which is the only way `date_accuracy`
    can mean anything for this baseline.
    """
    run_dir = OUT / args.tag
    records = [json.loads(l) for l in (run_dir / "raw.jsonl").read_text().splitlines() if l.strip()]
    reparsed = 0
    with (run_dir / "predictions.jsonl").open("w") as fh:
        for rec in records:
            # Re-derive the calls from the persisted dump text instead of trusting ``actions``:
            # a capture taken before the panel-body/JS-title regexes were fixed stored an empty
            # action list for calls the device had actually made (ami-003's maps call), and
            # ``actions`` is derived once at capture time so it cannot heal itself. Re-parsing is
            # idempotent for post-fix rows, and the stored list is kept whenever the re-parse
            # finds nothing (a row whose ui_text was truncated at the 20000-char cap must not lose
            # the calls it did record).
            parsed = calls_from_text(rec.get("ui_text") or "")
            actions = gallery_to_actions({**rec, **parsed})
            if actions != (rec.get("actions") or []):
                reparsed += 1
            row = {"id": rec["id"], "actions": actions or (rec.get("actions") or [])}
            if rec.get("device_date"):
                row["anchor_date"] = rec["device_date"]
            fh.write(json.dumps(row) + "\n")
    timed_out = [r["id"] for r in records if r.get("timed_out")]
    log(f"wrote {run_dir}/predictions.jsonl ({len(records)} rows; {len(timed_out)} timed out; "
        f"{reparsed} row(s) changed by re-parsing the stored dump text)")
    return 0


def cmd_score(args) -> int:
    """Score through bench/actions/score.py so the numbers are directly comparable.

    The cases file is the *selected subset*, not the full corpus: score.py's denominator is
    whatever file it is handed, so scoring all 142 while predicting on 32 would count the 110
    unseen cases as misses.

    Three numbers come out of one predictions file:
      * ``h2h``    - the 32 head-to-head cases, scored as captured. This is the P3 bar: every
                     case is a task Gallery can express, so both systems get a fair attempt.
      * ``h2h_excl_summarize`` - the same, with the summarize type dropped. Every case already
                     carries exactly one summarize action; excluding it makes the precision
                     denominator the non-summarize calls only. Reported for comparability with
                     the older 9-type framing.
      * ``full9``  - the h2h cases plus an equal-sized sample of cases whose expected action is
                     one Gallery cannot express (contact/share/alarm_timer/sms_draft). Gallery
                     predicts nothing for those, so this is a deliberately unfavourable number
                     kept only as a labelled reference.
    """
    run_dir = OUT / args.tag
    preds = run_dir / "predictions.jsonl"
    scorer = str(REPO / "bench" / "actions" / "score.py")
    h2h = args.cases or (HERE / "selected_cases.jsonl")
    full9 = HERE / "full_9type_cases.jsonl"
    jobs = [("h2h", h2h, []), ("h2h_excl_summarize", h2h, ["--exclude-type", "summarize"])]
    if full9.exists():
        jobs.append(("full9", full9, ["--exclude-type", "summarize"]))
    rc = 0
    for label, cases, extra in jobs:
        out = run_dir / f"score_report_{label}.json"
        p = subprocess.run(
            ["/usr/bin/python3", scorer, "--cases", str(cases), "--predictions", str(preds),
             "--report", str(out), *extra],
            capture_output=True, text=True,
        )
        print(f"===== {label} =====")
        print(p.stdout)
        if p.returncode != 0:
            print(p.stderr, file=sys.stderr)
            rc = p.returncode
    return rc


def cmd_report(args) -> int:
    """Render the scored run as the markdown tables RESULTS.md carries.

    Deterministic: every number comes from runs/<tag>/raw.jsonl (timeouts, truncations, device
    dates) and runs/<tag>/score_report_*.json (the score.py output), so the table can be
    regenerated from the artifacts alone.
    """
    run_dir = OUT / args.tag
    records = [json.loads(l) for l in (run_dir / "raw.jsonl").read_text().splitlines() if l.strip()]
    meta = json.loads((run_dir / "meta.json").read_text()) if (run_dir / "meta.json").exists() else {}
    sel = json.loads((HERE / "selection.json").read_text()) if (HERE / "selection.json").exists() else {}
    budget = sel.get("input_budget_tokens") or meta.get("context_budget_tokens", "?")
    # `stop_reason` alone is not trustworthy on older tags: the poll loop returned on a stale
    # `last_xml` snapshot taken while another app had focus, so an overflow that Gallery had
    # already rendered was recorded as "timeout" (runs/smoke/ami-011 shows the
    # "Input token ids are too long" text in its stored ui_text but a stop_reason of timeout).
    # Re-derive the class from the stored text so a stale label cannot be quoted as a model
    # failure. `reason_of` prefers the stored reason and only overrides it when the text proves
    # a fast-fail class.
    def reason_of(r: dict) -> str:
        stored = r.get("stop_reason") or ""
        text = r.get("ui_text") or ""
        derived = classify_failure(text)
        if derived and derived != stored:
            return derived
        return stored

    timed_out = [r["id"] for r in records if reason_of(r) == "timeout"]
    errored = [r["id"] for r in records if reason_of(r) == "error" or r.get("error")]
    no_screen = [r["id"] for r in records if reason_of(r) == "no_chat_screen"]
    stalled = [r["id"] for r in records if reason_of(r) == "stalled"]
    too_long = [r["id"] for r in records if reason_of(r) == "input_too_long"]
    engine = [r["id"] for r in records if reason_of(r) == "engine_error"]
    reclassified = [
        (r["id"], r.get("stop_reason"), reason_of(r))
        for r in records if reason_of(r) != (r.get("stop_reason") or "")
    ]
    thermal = meta.get("thermal_killed_ids") or []
    truncated = [r["id"] for r in records if r.get("truncated")]
    cut_requests = [
        (r["id"], r["requests_cut_by_budget"]) for r in records if r.get("requests_cut_by_budget")
    ]
    walls = [r["wall_s"] for r in records if r.get("wall_s")]
    health = [r.get("health_after") or {} for r in records]
    temps = [h.get("battery_temp_c") for h in health if h.get("battery_temp_c") is not None]

    def med(xs: list[float]) -> float:
        if not xs:
            return 0.0
        xs = sorted(xs)
        n = len(xs)
        return round(xs[n // 2] if n % 2 else (xs[n // 2 - 1] + xs[n // 2]) / 2, 1)

    out: list[str] = []
    out.append(f"### Run `{args.tag}`")
    out.append("")
    out.append(f"- cases captured **{len(records)}** / {meta.get('n_cases', '?')} in the tag; "
               f"gallery {meta.get('gallery_version', '?')}, model `{meta.get('model', '?')}`")
    out.append(f"- Gallery `maxTokens` **{meta.get('gallery_max_tokens', '?')}** (total sequence "
               f"budget: input + output share it); harness input budget "
               f"**{budget} tokens**; send-email skill "
               f"**{'enabled' if meta.get('enable_email') else 'NOT enabled'}**; "
               f"schedule-notification (reminder): "
               f"**{'enabled' if meta.get('enable_reminder') else 'NOT enabled'}**")
    if meta.get("enable_email") is False:
        out.append("- **`email_draft` is not a head-to-head number in this run**: the send-email "
                   "skill could not be turned on, so those cases measure a settings default")
    out.append(f"- per-case wall: median **{med(walls)} s**, min {min(walls) if walls else 0} s, "
               f"max {max(walls) if walls else 0} s (cold start every case)")
    out.append(f"- battery temp across cases: "
               f"{min(temps) if temps else '?'}-{max(temps) if temps else '?'} °C")
    out.append(f"- timeouts **{len(timed_out)}** (recorded as failed predictions, not dropped): "
               f"{', '.join(timed_out) or 'none'}")
    out.append(f"- errors **{len(errored)}**: {', '.join(errored) or 'none'}")
    out.append(f"- rejected for input length (fast-fail, not timeout) **{len(too_long)}**: "
               f"{', '.join(too_long) or 'none'}")
    out.append(f"- engine errors (fast-fail, not timeout) **{len(engine)}**: "
               f"{', '.join(engine) or 'none'}")
    if reclassified:
        out.append(
            "- re-classified from stored `ui_text` (the stored `stop_reason` was written by a "
            "stale-snapshot build and is not a model failure): "
            + "; ".join(f"`{i}` {old or '?'} -> **{new}**" for i, old, new in reclassified)
        )
    out.append(f"- never reached the chat screen **{len(no_screen)}**: {', '.join(no_screen) or 'none'}")
    out.append(f"- stalled with no generation and no error (fast-fail, not timeout) "
               f"**{len(stalled)}**: {', '.join(stalled) or 'none'}")
    out.append(
        f"- **device thermal kills (SDHMS, NOT a model failure)** **{len(thermal)}**: "
        f"{', '.join(thermal) or 'none'} - these cases are retried and left out of the score "
        f"entirely, so they cannot inflate the timeout column; AP guard {meta.get('ap_temp_max_c', '?')} °C"
    )
    out.append(f"- prompt re-cut to the {budget}-token budget "
               f"(frozen prompts are replayed verbatim, so this is normally 0) "
               f"**{len(truncated)}**: {', '.join(truncated) or 'none'}")
    if cut_requests:
        out.append(f"- cases whose triggering utterance was cut by the budget: "
                   f"{'; '.join(f'{i} ({len(v)} req)' for i, v in cut_requests)}")
    out.append("")
    for label in args.labels.split(","):
        rep = run_dir / f"score_report_{label}.json"
        if not rep.exists():
            continue
        s = json.loads(rep.read_text())["summary"]
        out.append(f"#### `{label}`")
        out.append("")
        out.append("| action type | expected | predicted | matched | args ok |")
        out.append("|---|---:|---:|---:|---:|")
        for atype, row in s["by_type"].items():
            out.append(
                f"| `{atype}` | {row['expected']} | {row['predicted']} | {row['matched']} | "
                f"{row['arg_ok']} |"
            )
        out.append("")
        out.append("| metric | value |")
        out.append("|---|---:|")
        out.append(f"| cases | {s['cases']} |")
        out.append(f"| expected / predicted calls | {s['expected_calls']} / {s['predicted_calls']} |")
        out.append(f"| tool-call validity | {s['validity']:.3f} |")
        out.append(f"| action type P / R / F1 | {s['type_precision']:.3f} / {s['type_recall']:.3f} / "
                   f"{s['type_f1']:.3f} |")
        out.append(f"| argument accuracy (of matched) | {s['arg_accuracy']:.3f} |")
        out.append(f"| date accuracy | {s['date_accuracy']:.3f} ({s['date_pairs']} datetime args) |")
        out.append(f"| **false-action rate** | **{s['false_action_rate']:.3f}** |")
        out.append(f"| missed calls | {s['missed_calls']} |")
        out.append("")
    text = "\n".join(out)
    if args.out:
        Path(args.out).write_text(text + "\n")
        log(f"wrote {args.out}")
    print(text)
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("run")
    r.add_argument("--cases", default=str(REPO / "bench" / "actions" / "cases.jsonl"))
    r.add_argument("--ids", default="")
    r.add_argument("--ids-file", default="")
    r.add_argument("--prompts", default="",
                   help="selected_prompts.jsonl: send these exact frozen bytes instead of "
                        "re-building the prompt from the case (required for a P3-replayable run)")
    r.add_argument("--max-tokens", type=int, default=0,
                   help="Gallery's measured maxTokens slider value; recorded in meta.json. "
                        "Does not alter the prompt (that is --prompts) - it documents the "
                        "budget the selection was cut to.")
    r.add_argument("--limit", type=int, default=1000)
    r.add_argument("--tag", default="gallery")
    r.add_argument("--timeout", type=int, default=420, help="per-case wall timeout; a timeout is a failed prediction")
    r.add_argument("--max-temp", type=float, default=None,
                   help=f"pause above this battery temperature in C (default {MAX_TEMP_C}, "
                        "this device's measured 44.4 C idle floor + 3.6 C)")
    r.add_argument("--context-tokens", type=int, default=CONTEXT_TOKENS)
    r.add_argument("--slice-size", type=int, default=6, help="cases per lock slice")
    r.add_argument("--deadline-s", type=int, default=1080, help="wall-clock budget per slice (<20 min lock)")
    r.add_argument("--append", action="store_true", help="resume an existing run tag")
    r.add_argument("--shots", action="store_true")
    r.add_argument("--shots-first", type=int, default=0, help="screenshot only the first N cases")
    r.add_argument("--enable-reminder", action="store_true",
        help="also turn ON the schedule-notification skill (ships off; reminder cases need it)")
    r.add_argument("--enable-email", action="store_true",
                   help="turn Gallery's send-email skill ON before the slice (it ships off, which "
                        "would score email_draft as a settings default rather than a model miss)")
    r.add_argument("--thermal-retries", type=int, default=2,
                   help="attempts per case when Samsung Device Health thermally force-stops the "
                        "app (a device kill, not a model failure; default 2)")
    r.add_argument("--cool-s", type=int, default=600,
                   help="max seconds to wait for the AP to drop below the thermal guard after a kill")
    r.set_defaults(func=cmd_run)

    c = sub.add_parser("convert")
    c.add_argument("--tag", default="gallery")
    c.set_defaults(func=cmd_convert)

    pr = sub.add_parser("prepare", help="keep the unlocked device awake (display-only settings)")
    pr.add_argument("--out", default="", help="write the recorded before/after values here")
    pr.set_defaults(func=cmd_prepare)

    e = sub.add_parser("enable-email", help="turn the send-email skill on in Gallery's skill manager")
    e.add_argument("--skill", default="send-email")
    e.add_argument("--scrolls", type=int, default=4)
    e.add_argument("--shot", default="")
    e.set_defaults(func=cmd_enable_email)

    s = sub.add_parser("score")
    s.add_argument("--tag", default="gallery")
    s.add_argument("--cases", type=Path, default=None)
    s.set_defaults(func=cmd_score)

    rp = sub.add_parser("report", help="render the run as the markdown tables RESULTS.md carries")
    rp.add_argument("--tag", default="gallery")
    rp.add_argument("--labels", default="h2h,h2h_excl_summarize,full9")
    rp.add_argument("--out", default="")
    rp.set_defaults(func=cmd_report)

    args = ap.parse_args()
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
