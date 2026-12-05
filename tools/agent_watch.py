#!/usr/bin/env python3
"""Watch background agents and exit as soon as something needs the orchestrator.

  tools/agent_watch.py [--stall-min 15] [--max-min 30] [--done firmware,engine,ux]

Exits (printing a summary) when an agent's area has had no file writes for --stall-min
minutes, the Pixel drops off adb, the ESP32 port disappears for over 2 minutes, a
device lock is held too long, or --max-min passes (heartbeat).
"""
import argparse
import os
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
# Pixel adb serial, separate from ANDROID_SERIAL (the Note 10+ bench phone).
# Never hardcode a LAN address. Unset means the Pixel check cannot run.
PIXEL = os.environ.get("PIXEL_ADB_SERIAL", "").strip()
AREAS = {
    "firmware": ["firmware/note-buddy/note_buddy", "firmware-logs", "tools"],
    "engine": ["app/android/core", "bench/app-pipeline"],
    "ux": ["app/android/app", "app/android/docs"],
    "e2e": ["app/android", "firmware/note-buddy/note_buddy", "bench"],
}
PROGRESS = {
    "firmware": "firmware-logs/PROGRESS.md",
    "engine": "app/android/core/PROGRESS.md",
    "ux": "app/android/docs/UX_PROGRESS.md",
    "e2e": "app/android/docs/E2E_PROGRESS.md",
}
SKIP_DIRS = {".git", ".gradle", ".kotlin"}
# opencode session IDs of the running agents; their last message update is a second activity signal.
SESSIONS = {
    "firmware": "ses_f240acf38ffeIR9ELAafZy9X0d",
    "engine": "ses_f240a3d52ffeWnhCiXxNpTShOt",
    "ux": "ses_f2409c00cffe4GgHfrklmVUGwB",
    "e2e": "ses_f2300bdf8ffeO73pnXnSEcz0B3",
}
OPENCODE_DB = Path.home() / ".local/share/opencode/opencode.db"


def session_last_update(area):
    import sqlite3

    try:
        con = sqlite3.connect(f"file:{OPENCODE_DB}?mode=ro", uri=True, timeout=5)
        row = con.execute("select max(time_updated) from session_message where session_id=?", (SESSIONS[area],)).fetchone()
        con.close()
        return (row[0] or 0) / 1000
    except Exception:
        return time.time()


def newest(paths):
    best, best_path = 0.0, None
    for rel in paths:
        for dirpath, dirnames, filenames in os.walk(ROOT / rel):
            dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
            for name in filenames:
                try:
                    m = os.stat(os.path.join(dirpath, name)).st_mtime
                except OSError:
                    continue
                if m > best:
                    best, best_path = m, os.path.join(dirpath, name)
    return best, best_path


def pixel_connected():
    if not PIXEL:
        return False
    out = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=20).stdout
    return any(line.startswith(PIXEL) and line.rstrip().endswith("device") for line in out.splitlines())


def pixel_intruders():
    """Agent processes still talking to the user's Pixel (Orca's own scrcpy mirror is the user's).

    None means PIXEL_ADB_SERIAL is unset, so the check did not run. An empty list means
    the serial is set and no agent process is using it.
    """
    if not PIXEL:
        return None
    out = subprocess.run(["ps", "-Ao", "pid,command"], capture_output=True, text=True).stdout
    return [l.strip()[:160] for l in out.splitlines() if PIXEL in l and "scrcpy-server" not in l and "agent_watch" not in l]


def esp32_present():
    return any(Path("/dev").glob("cu.usbmodem*"))


def summary(reason, done):
    now = time.time()
    print(f"REASON: {reason}")
    for area, paths in AREAS.items():
        t, p = newest(paths)
        s = session_last_update(area)
        state = "done" if area in done else f"last write {int((now - t) / 60)} min ago, last session activity {int((now - s) / 60)} min ago"
        print(f"- {area}: {state} ({os.path.relpath(p, ROOT) if p else 'no files'})")
        prog = ROOT / PROGRESS[area]
        if prog.exists():
            lines = [l for l in prog.read_text().splitlines() if l.strip()]
            print("    " + "\n    ".join(lines[-4:]))
    lock = ROOT / ".locks/note10/owner"
    print(f"- note10 lock: {lock.read_text().strip() if lock.exists() else 'free'}")
    if not PIXEL:
        pixel_state = "UNCONFIGURED"
    elif pixel_connected():
        pixel_state = "connected"
    else:
        pixel_state = "DISCONNECTED"
    print(f"- pixel adb: {pixel_state}; esp32 port: {'present' if esp32_present() else 'absent'}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--stall-min", type=float, default=15)
    ap.add_argument("--max-min", type=float, default=30)
    ap.add_argument("--done", default="")
    ap.add_argument("--no-esp32", action="store_true", help="do not alert on a missing ESP32 port (already known)")
    a = ap.parse_args()
    done = {d for d in a.done.split(",") if d}
    start = time.time()
    esp32_missing_since = None
    while True:
        now = time.time()
        for area, paths in AREAS.items():
            if area in done:
                continue
            t = max(newest(paths)[0], session_last_update(area))
            if now - t > a.stall_min * 60:
                summary(f"STALL {area}: no file writes or session activity for {int((now - t) / 60)} min", done)
                return
        intruders = pixel_intruders()
        if intruders is None:
            summary("PIXEL_UNCONFIGURED: set PIXEL_ADB_SERIAL to the Pixel adb serial", done)
            return
        if intruders:
            summary("PIXEL_IN_USE_BY_AGENT: " + " | ".join(intruders), done)
            return
        if esp32_present():
            esp32_missing_since = None
        elif esp32_missing_since is None:
            esp32_missing_since = now
        elif "firmware" not in done and not a.no_esp32 and now - esp32_missing_since > 120:
            summary("ESP32_PORT_GONE for over 2 min (board asleep or unplugged)", done)
            return
        # The Pixel lock is the user's permanent claim; only agent device locks can be held too long.
        lock = ROOT / ".locks/note10"
        if lock.exists() and now - lock.stat().st_mtime > 25 * 60:
            summary("NOTE10_LOCK_HELD over 25 min", done)
            return
        if now - start > a.max_min * 60:
            summary("HEARTBEAT", done)
            return
        time.sleep(60)


if __name__ == "__main__":
    sys.exit(main())
