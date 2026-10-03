"""Device regression: Sync must request Wi-Fi permission after an app upgrade.

Run with an already paired live app on the Device tab, Sync visible, and the
new NEARBY_WIFI_DEVICES permission not yet granted. Does not revoke permissions,
accept dialogs, clear app data, or change recording mode.
"""

import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET

parser = argparse.ArgumentParser()
parser.add_argument("--serial", required=True)
args = parser.parse_args()


def adb(*command):
    return subprocess.check_output(
        ["rtk", "proxy", "adb", "-s", args.serial, *command],
        text=True,
        timeout=35,
    )


def granted():
    return "android.permission.NEARBY_WIFI_DEVICES: granted=true" in adb(
        "shell", "dumpsys", "package", "app.notebuddy"
    )


def screen():
    dump = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    start, end = dump.find("<?xml"), dump.rfind("</hierarchy>")
    if start < 0 or end < 0:
        raise RuntimeError("Android UI dump unavailable")
    return ET.fromstring(dump[start:end + len("</hierarchy>")])


if granted():
    raise SystemExit("BLOCKED: Wi-Fi permission already granted; this check will not revoke it")

buttons = [
    node for node in screen().iter("node")
    if node.get("text", "").startswith("Sync") and node.get("text", "").endswith("now")
]
if len(buttons) != 1:
    raise SystemExit("BLOCKED: open Device and scroll until the Sync button is visible")

x1, y1, x2, y2 = map(int, re.findall(r"\d+", buttons[0].get("bounds", "")))
started = float(adb("shell", "date", "+%s").strip())
adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
deadline = time.monotonic() + 25
while time.monotonic() < deadline:
    ui = screen()
    if any(
        "permissioncontroller" in node.get("package", "")
        and "permission_allow" in node.get("resource-id", "")
        for node in ui.iter("node")
    ):
        print("PASS: Sync opened Android's native permission prompt; user approval still required")
        break
    if granted():
        print("PASS: Android granted the newly requested Wi-Fi permission")
        break
    logs = adb("logcat", "-d", "-v", "epoch", "-t", "600")
    for line in logs.splitlines():
        if "Allow nearby Wi-Fi access to receive notes" not in line:
            continue
        timestamp = re.match(r"\s*(\d+\.\d+)", line)
        if timestamp and float(timestamp.group(1)) >= started:
            raise SystemExit("FAIL: Sync threw the nearby Wi-Fi error without requesting permission")
else:
    raise SystemExit("FAIL: Sync offered no permission request within 25 seconds")
