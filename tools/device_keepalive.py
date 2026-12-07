#!/usr/bin/env python3
"""Keep the acceptance devices awake without disabling locks or occupying serial.

Run with --cycles 2 for a real bounded smoke check, then without --cycles to watch.
Stop the watcher normally before --restore; original settings live under build/.
This watcher never flashes, deletes notes, resets a device or changes VPN settings.
"""
import argparse
import fcntl
import json
import itertools
import os
import re
from pathlib import Path
import select
import subprocess
import termios
import time

ROOT = Path(__file__).resolve().parent.parent
STATE = ROOT / "build/deployment-validation/device-keepalive-state.json"


def phone_serial() -> str:
    """Adb serial for the phone. Set ANDROID_SERIAL; do not hardcode a LAN endpoint."""
    serial = os.environ.get("ANDROID_SERIAL", "").strip()
    if not serial:
        raise RuntimeError("Set ANDROID_SERIAL to the phone adb serial")
    return serial


def adb(*args):
    result = subprocess.run(["rtk", "proxy", "adb", "-s", phone_serial(), *args],
                            capture_output=True, text=True, timeout=20)
    if result.returncode:
        raise RuntimeError(result.stderr.strip()[:250])
    return result.stdout.strip()


def serial(command, port):
    owner = subprocess.run(["rtk", "proxy", "lsof", port], capture_output=True,
                           text=True, timeout=5)
    if owner.stdout.strip():
        raise RuntimeError("Serial port is occupied; refusing concurrent access")
    fd = os.open(port, os.O_RDWR | os.O_NONBLOCK | os.O_NOCTTY)
    try:
        attrs = termios.tcgetattr(fd)
        attrs[0] = attrs[3] = 0
        attrs[4] = attrs[5] = termios.B115200
        termios.tcsetattr(fd, termios.TCSANOW, attrs)
        os.write(fd, (command + "\nSHOW\n").encode())
        end = time.monotonic() + 4
        data = b""
        while time.monotonic() < end:
            if select.select([fd], [], [], .2)[0]:
                data += os.read(fd, 8192)
        return data.decode(errors="replace")
    finally:
        os.close(fd)


def report(state, **values):
    print(json.dumps({"time": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                      "state": state, **values}), flush=True)


SETTINGS = [("global", "stay_on_while_plugged_in", "7"),
            ("system", "screen_off_timeout", "86400000")]


def validate_saved(saved):
    if type(saved.get("esp32_stayawake")) is not int or saved["esp32_stayawake"] not in (0, 1):
        raise ValueError("Invalid saved ESP32 state")
    for _, key, _ in SETTINGS:
        if not isinstance(saved.get(key), str) or not re.fullmatch(r"-?\d+|null", saved[key]):
            raise ValueError("Invalid saved Android setting")


def restore(saved, port):
    validate_saved(saved)
    failures = []
    try:
        output = serial(f"STAYAWAKE={saved['esp32_stayawake']}", port)
        if f"stayAwake={saved['esp32_stayawake']}" not in output:
            raise RuntimeError("ESP32 restore was not acknowledged")
        report("RESTORED_ESP32")
    except Exception as error:
        failures.append(str(error))
    for namespace, key, _ in SETTINGS:
        try:
            value = saved[key]
            adb("shell", "settings", "delete" if value == "null" else "put",
                namespace, key, *([] if value == "null" else [value]))
            if adb("shell", "settings", "get", namespace, key) != value:
                raise RuntimeError(f"Readback mismatch: {key}")
            report("RESTORED_PIXEL_SETTING", setting=key)
        except Exception as error:
            failures.append(str(error))
    if failures:
        raise RuntimeError("Restore incomplete: " + "; ".join(failures))


def check_cycle(port):
    for namespace, key, value in SETTINGS:
        if adb("shell", "settings", "get", namespace, key) != value:
            adb("shell", "settings", "put", namespace, key, value)
            if adb("shell", "settings", "get", namespace, key) != value:
                raise RuntimeError(f"Keepawake setting readback mismatch: {key}")
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    policy = adb("shell", "dumpsys", "window", "policy")
    if "inputRestricted=true" in policy:
        raise RuntimeError("Pixel requires human unlock; no credential bypass attempted")
    if "inputRestricted=false" not in policy:
        raise RuntimeError("Cannot confirm Pixel unlock state")
    if not Path(port).exists():
        raise RuntimeError("ESP32 USB disconnected; no resets attempted")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", default="/dev/cu.usbmodem2101")
    parser.add_argument("--cycles", type=int, default=0)
    parser.add_argument("--interval", type=float, default=30)
    parser.add_argument("--restore", action="store_true")
    parser.add_argument("--monitor-only", action="store_true",
                        help="Resume an already configured run without touching serial during transfer")
    parser.add_argument("--failure-limit", type=int, default=10)
    args = parser.parse_args()
    if args.interval < 1 or args.cycles < 0 or args.failure_limit < 1:
        parser.error("interval/failure-limit must be >=1 and cycles >=0")
    STATE.parent.mkdir(parents=True, exist_ok=True)
    with STATE.with_suffix(".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.restore:
            saved = json.loads(STATE.read_text())
            restore(saved, args.port)
            STATE.rename(STATE.with_name(f"device-keepalive-restored-{time.time_ns()}.json"))
            report("RESTORED")
            return
        if not STATE.exists():
            if args.monitor_only:
                raise RuntimeError("Monitor-only requires an existing original-settings snapshot")
            output = serial("SHOW", args.port)
            match = re.search(r"stayawake=([01])", output)
            if not match:
                raise RuntimeError("Cannot snapshot ESP32 stayawake state")
            saved = {"esp32_stayawake": int(match.group(1)),
                     "stay_on_while_plugged_in": adb("shell", "settings", "get", "global", "stay_on_while_plugged_in"),
                     "screen_off_timeout": adb("shell", "settings", "get", "system", "screen_off_timeout")}
            with STATE.open("x") as out:
                json.dump(saved, out)
        validate_saved(json.loads(STATE.read_text()))
        if not args.monitor_only:
            output = serial("STAYAWAKE=1", args.port)
            if "stayAwake=1" not in output:
                raise RuntimeError("ESP32 did not acknowledge stayawake")
        adb("shell", "svc", "power", "stayon", "true")
        adb("shell", "settings", "put", "system", "screen_off_timeout", "86400000")
        report("MONITORING" if args.monitor_only else "CONFIGURED",
               serial_released=True, lock_security_unchanged=True)
        subprocess.Popen(["rtk", "proxy", "caffeinate", "-i", "-w", str(os.getpid())],
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        failures = 0
        for cycle in range(1, args.cycles + 1) if args.cycles else itertools.count(1):
            # Reassert only phone wakefulness. Never seize serial during flash or capture.
            try:
                check_cycle(args.port)
                failures = 0
                report("HEALTHY", pixel_unlocked=True, esp32_usb_present=True)
            except Exception as error:
                failures += 1
                report("DEGRADED", consecutive_failures=failures, error=str(error))
                if failures >= args.failure_limit:
                    raise RuntimeError("Keepalive failure limit reached") from error
            if args.cycles and cycle == args.cycles:
                if failures:
                    raise RuntimeError("Smoke ended degraded")
                break
            time.sleep(args.interval)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        report("FAILED", error=str(error))
        raise SystemExit(1)
