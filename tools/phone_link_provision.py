#!/usr/bin/env -S uv run --quiet --with pyserial
"""Provision an Amar Note test build over the serial console.

Waits for the boot banner, then sends SSID=, PASS=, testnote and PAIR with
short gaps, printing every device log line. Credentials come from
.secrets/wifi.env so the password never appears on a command line.
"""
import pathlib
import sys
import time

import serial

ROOT = pathlib.Path(__file__).resolve().parent.parent
ENV = ROOT / ".secrets" / "wifi.env"


def load_env():
    if not ENV.exists():
        print(f"FAIL  {ENV} missing", file=sys.stderr)
        sys.exit(2)
    vals = {}
    for line in ENV.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        vals[k.strip()] = v.strip().strip('"').strip("'")
    return vals.get("WIFI_SSID"), vals.get("WIFI_PASS")


def main():
    ssid, pw = load_env()
    if len(sys.argv) < 2:
        print("usage: provision.py <port>", file=sys.stderr)
        return 2
    port = sys.argv[1]

    s = serial.Serial(port, 115200, timeout=0.2)
    s.dtr = False
    s.rts = True
    time.sleep(0.15)
    s.rts = False
    time.sleep(0.05)

    log = []

    def drain(seconds):
        end = time.time() + seconds
        while time.time() < end:
            raw = s.readline()
            if raw:
                line = raw.decode("utf-8", "replace").rstrip()
                log.append(line)
                print(line, flush=True)

    def send(cmd):
        s.write((cmd + "\n").encode())
        s.flush()

    drain(6)                      # boot banner + init
    send(f"SSID={ssid}")
    drain(1.5)
    send(f"PASS={pw}")
    drain(1.5)
    send("testnote")
    drain(4)                      # synthesis writes a 10 s wav
    send("PAIR")
    drain(3)                      # pairing mode + advertising

    s.close()
    (ROOT / "firmware-logs" / "provision_serial.log").write_text(
        "\n".join(log) + "\n"
    )
    print("\nprovisioning done")
    return 0


if __name__ == "__main__":
    sys.exit(main())
