# Read the ESP32 USB serial for up to N seconds; print [phone]/[http]/boot lines; stop early on a match or a crash.
# Usage: uvx --from pyserial python serial_watch.py SECONDS [STOP_REGEX]
import os
import re
import sys
import time

import serial

secs = float(sys.argv[1])
stop = re.compile(sys.argv[2]) if len(sys.argv) > 2 else None
crash = re.compile(r"Guru Meditation|panic|abort\(\)|Backtrace")
keep = re.compile(r"\[phone\]|\[http\]|\[ota\]|\[wifi\]|===|rst:|bonded|passkey|Guru|panic|Backtrace")
end = time.time() + secs
s = None
while s is None:
    try:
        s = serial.Serial("/dev/cu.usbmodem101", 115200, timeout=0.5)
    except serial.SerialException:
        if time.time() > end:
            print("NO PORT", flush=True)
            sys.exit(3)
        time.sleep(0.05)
buf = b""
while time.time() < end:
    buf += s.read(4096)
    *lines, buf = buf.split(b"\n")
    for raw in lines:
        line = raw.decode("utf-8", "replace").rstrip()
        if keep.search(line) or os.environ.get("ALL"):
            print(line, flush=True)
        if crash.search(line):
            print("CRASH SIGNAL", flush=True)
            sys.exit(2)
        if stop and stop.search(line):
            sys.exit(0)
print("TIMEOUT", flush=True)
sys.exit(1)
