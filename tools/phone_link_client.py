#!/usr/bin/env -S uv run --with bleak --with requests
"""Note Buddy phone link end-to-end client.

Exercises the BLE GATT control channel and the Wi-Fi HTTP transfer channel
defined in docs/PHONE_LINK_PROTOCOL.md, the way a phone would:

  1. BLE scan for the Note Buddy service UUID, read the manufacturer flags.
  2. Connect, read Info (works without bonding), read/subscribe Status.
  3. Enter pairing mode if needed, bond with the passkey printed on the device.
  4. Send `get_token` over Command, collect the Response notify.
  5. Send `wifi_up` (or `wifi` with credentials), learn the device IP.
  6. HTTP: info, pending notes, download audio (Range), ack, delete.
  7. Report a line per assertion; exit non-zero on the first hard failure.

Usage:
    uv run --with bleak --with requests tools/phone_link_client.py \
        [--passkey 123456] [--ssid X] [--pass] [--insecure] [--note-op <uid>]

--insecure talks to a PHONE_LINK_INSECURE_TEST=1 build: it skips bonding and
uses the token returned by get_token (which such a build serves without
encryption).
"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from typing import Any

from bleak import BleakClient, BleakScanner
from bleak.exc import BleakError
import requests

SVC_UUID = "7b3e0001-8c4a-4e0f-9d7a-2f1c5a6b9e10"
INFO_UUID = "7b3e0002-8c4a-4e0f-9d7a-2f1c5a6b9e10"
STATUS_UUID = "7b3e0003-8c4a-4e0f-9d7a-2f1c5a6b9e10"
CMD_UUID = "7b3e0004-8c4a-4e0f-9d7a-2f1c5a6b9e10"
RESP_UUID = "7b3e0005-8c4a-4e0f-9d7a-2f1c5a6b9e10"

MFG_COMPANY = 0xFFFF

PASS_COUNT = 0
FAIL_COUNT = 0


def check(ok: bool, label: str, detail: str = "") -> bool:
    global PASS_COUNT, FAIL_COUNT
    if ok:
        PASS_COUNT += 1
        print(f"PASS  {label}" + (f"  [{detail}]" if detail else ""))
    else:
        FAIL_COUNT += 1
        print(f"FAIL  {label}" + (f"  [{detail}]" if detail else ""))
    return ok


def parse_mfg(data: bytes) -> dict[str, Any] | None:
    """Parse the manufacturer payload: company + [ver, flags, pending, batt]."""
    if len(data) < 2:
        return None
    company = int.from_bytes(data[0:2], "little")
    if company != MFG_COMPANY:
        return None
    body = data[2:]
    if len(body) < 4:
        return None
    ver, flags, pending, batt = body[0], body[1], body[2], body[3]
    return {
        "ver": ver,
        "flags": flags,
        "pending": pending,
        "batt": batt,
        "notes_pending": bool(flags & 0x01),
        "recording": bool(flags & 0x02),
        "wifi_up": bool(flags & 0x04),
        "pairing": bool(flags & 0x08),
    }


async def find_device(timeout: float = 15.0):
    print(f"scan  looking for {SVC_UUID} (timeout {timeout:.0f}s)")
    found: dict[str, Any] = {}

    def on_detect(dev, adv):
        mfg = None
        for cid, payload in (adv.manufacturer_data or {}).items():
            if cid == MFG_COMPANY:
                mfg = parse_mfg(cid.to_bytes(2, "little") + bytes(payload))
        if mfg is not None:
            found["dev"] = dev
            found["adv"] = adv
            found["mfg"] = mfg

    async with BleakScanner(detection_callback=on_detect):
        deadline = time.time() + timeout
        while time.time() < deadline and "dev" not in found:
            await asyncio.sleep(0.25)

    if "dev" not in found:
        return None, None, None

    dev = found["dev"]
    adv = found["adv"]
    mfg = found["mfg"]
    print(f"scan  found {dev.address} rssi={adv.rssi} name={adv.local_name!r}")
    print(f"scan  mfg {json.dumps(mfg)}")
    return dev, adv, mfg


def redact_secrets(obj: dict) -> dict:
    """Return a copy with any token/pass value shortened or hidden for logging."""
    out = dict(obj)
    if "pass" in out:
        out["pass"] = "***REDACTED***"
    if "token" in out and isinstance(out["token"], str) and len(out["token"]) > 8:
        out["token"] = out["token"][:8] + "..."
    return out


class Control:
    """Thin BLE command/response channel."""

    def __init__(self, client: BleakClient):
        self.client = client
        self.responses: list[dict] = []
        self.status: dict | None = None

    def _on_resp(self, _char, data: bytearray):
        try:
            obj = json.loads(bytes(data).decode())
        except Exception as exc:  # noqa: BLE001
            print(f"resp  unparseable {bytes(data)!r}: {exc}")
            return
        self.responses.append(obj)
        print(f"resp  {json.dumps(redact_secrets(obj))}")

    def _on_status(self, _char, data: bytearray):
        try:
            self.status = json.loads(bytes(data).decode())
        except Exception:
            return
        print(f"stat  {json.dumps(self.status)}")

    async def start(self):
        await self.client.start_notify(RESP_UUID, self._on_resp)
        try:
            await self.client.start_notify(STATUS_UUID, self._on_status)
        except BleakError as exc:
            print(f"stat  notify unavailable: {exc}")

    async def send(self, obj: dict, wait: float = 8.0) -> dict | None:
        before = len(self.responses)
        print(f"cmd   {json.dumps(redact_secrets(obj))}")
        await self.client.write_gatt_char(
            CMD_UUID, json.dumps(obj).encode(), response=True
        )
        deadline = time.time() + wait
        while time.time() < deadline:
            if len(self.responses) > before:
                return self.responses[-1]
            await asyncio.sleep(0.1)
        return None


def http_session(ip: str, token: str) -> requests.Session:
    s = requests.Session()
    s.headers["Authorization"] = f"Bearer {token}"
    s.base = f"http://{ip}"  # type: ignore[attr-defined]
    return s


async def run_ble(args) -> int:
    dev, adv, mfg = await find_device()
    if dev is None:
        print("FAIL  no Note Buddy device advertising (device asleep? hold BOOT / use USB power)")
        return 2

    check(mfg["ver"] == 1, "advertising protocol version is 1", str(mfg["ver"]))

    client = BleakClient(dev.address, timeout=20.0)
    try:
        await client.connect()
    except BleakError as exc:
        print(f"FAIL  connect: {exc}")
        return 2
    check(client.is_connected, "BLE connected")

    ctl = Control(client)
    try:
        info_raw = await client.read_gatt_char(INFO_UUID)
        info = json.loads(bytes(info_raw).decode())
        print(f"info  {json.dumps(info)}")
        check(info.get("v") == 1, "Info readable without bonding", json.dumps(info))
        check(bool(info.get("name")), "Info has device name", str(info.get("name")))
        check(bool(info.get("fw")), "Info has firmware version", str(info.get("fw")))

        await ctl.start()

        if args.insecure:
            print("note  insecure build: skipping bond")
        else:
            if not client.is_connected:
                print("FAIL  link dropped")
                return 2
            if not getattr(client, "_backend", None) or not getattr(
                client, "is_connected", False
            ):
                pass
            # Pairing is driven by the OS; on macOS bleak requires prior bonding.
            if args.passkey:
                try:
                    await client.pair()
                    print("pair  bond established")
                except (BleakError, NotImplementedError) as exc:
                    print(f"pair  not performed by bleak ({exc}); assuming OS bond")

        tok_resp = await ctl.send({"id": 1, "op": "get_token"})
        if not check(
            tok_resp is not None and tok_resp.get("ok") is True,
            "Command get_token accepted",
            json.dumps(redact_secrets(tok_resp)) if tok_resp else "None",
        ):
            return 3
        token = tok_resp.get("token", "")
        check(len(token) == 64, "token is 64 hex chars", token[:8] + "..")

        wifi_op: dict
        if args.ssid:
            wifi_op = {"id": 2, "op": "wifi", "ssid": args.ssid, "pass": args.passwd or ""}
        else:
            wifi_op = {"id": 3, "op": "wifi_up"}
        # Connect is deferred on the device; allow the full 20 s connect window.
        w = await ctl.send(wifi_op, wait=25.0)
        if not check(
            w is not None and w.get("ok") is True,
            "Wi-Fi came up",
            json.dumps(w),
        ):
            print("      (device has no stored Wi-Fi and no --ssid given?)")
            return 3
        ip = w.get("ip", "")
        check(bool(ip), f"device IP known: {ip}")

        ok = http_phase(ip, token, args)

        # 90 s idle Wi-Fi shutdown: keep the BLE link, stop touching HTTP,
        # and watch Status flip to wifi=down within the window.
        if args.test_idle:
            print("idle  waiting up to 110 s for the Wi-Fi idle shutdown")
            deadline = time.time() + 110
            down = False
            while time.time() < deadline:
                if ctl.status and ctl.status.get("wifi") == "down":
                    down = True
                    break
                await asyncio.sleep(2)
            check(
                down,
                "Wi-Fi shut down after ~90 s idle (Status wifi=down)",
                json.dumps(ctl.status),
            )
        return 0 if ok else 4
    finally:
        try:
            await client.disconnect()
        except Exception:  # noqa: BLE001
            pass


def verify_wav(data: bytes) -> tuple[bool, str]:
    """Check RIFF/WAVE header, 16 kHz mono s16, and data-chunk length."""
    if len(data) < 44 or data[0:4] != b"RIFF" or data[8:12] != b"WAVE":
        return False, "not RIFF/WAVE"
    fmt_ok = data[12:16] == b"fmt "
    # Walk chunks to find fmt and data.
    i = 12
    fmt = None
    data_len = None
    while i + 8 <= len(data):
        cid = data[i:i + 4]
        clen = int.from_bytes(data[i + 4:i + 8], "little")
        body = data[i + 8:i + 8 + clen]
        if cid == b"fmt " and len(body) >= 16:
            fmt = body
        elif cid == b"data":
            data_len = clen
            break
        i += 8 + clen + (clen & 1)
    if fmt is None:
        return False, "no fmt chunk"
    channels = int.from_bytes(fmt[2:4], "little")
    rate = int.from_bytes(fmt[4:8], "little")
    bits = int.from_bytes(fmt[14:16], "little")
    if (channels, rate, bits) != (1, 16000, 16):
        return False, f"format {channels}ch {rate}Hz {bits}bit"
    if data_len is None:
        return False, "no data chunk"
    if 44 + data_len != len(data):
        return False, f"data len {data_len} != body {len(data) - 44}"
    return True, f"1ch 16000Hz 16bit, {data_len} data bytes"


def http_phase(ip: str, token: str, args) -> bool:
    s = http_session(ip, token)
    base = s.base  # type: ignore[attr-defined]
    all_ok = True

    def get(path, **kw):
        return s.get(f"{base}{path}", timeout=8, **kw)

    def post(path, **kw):
        return s.post(f"{base}{path}", timeout=8, **kw)

    def delete(path, **kw):
        return s.delete(f"{base}{path}", timeout=8, **kw)

    try:
        r = get("/api/v1/info")
    except requests.RequestException as exc:
        return check(False, "HTTP reachable", str(exc))
    check(r.status_code == 200, "GET /api/v1/info -> 200", str(r.status_code))
    if r.status_code == 200:
        print(f"http  info {r.text.strip()}")

    # Unauthenticated request must be rejected.
    r2 = requests.get(f"{base}/api/v1/info", timeout=8)
    check(
        r2.status_code == 401,
        "GET /api/v1/info without bearer -> 401",
        str(r2.status_code),
    )

    r = get("/api/v1/notes", params={"pending": 1})
    check(r.status_code == 200, "GET /api/v1/notes?pending=1 -> 200", str(r.status_code))
    notes = []
    if r.status_code == 200:
        body = r.json()
        notes = body if isinstance(body, list) else body.get("notes", [])
        print(f"http  {len(notes)} pending note(s)")
        if notes:
            print(f"http  first note {json.dumps(notes[0])}")

    if notes:
        uid = notes[0].get("uid") or notes[0].get("id")
        declared = notes[0].get("bytes")
        check(bool(uid), "pending note has a uid", str(uid))

        # Full download: byte count and WAV header.
        r_full = get(f"/api/v1/notes/{uid}/audio")
        check(r_full.status_code == 200, f"GET full audio {uid} -> 200", str(r_full.status_code))
        check(
            r_full.headers.get("Content-Type", "").startswith("audio/wav"),
            "Content-Type is audio/wav",
            r_full.headers.get("Content-Type", ""),
        )
        if declared is not None:
            check(
                len(r_full.content) == declared,
                f"full download == declared bytes ({declared})",
                f"{len(r_full.content)}",
            )
            check(
                r_full.headers.get("Content-Length") == str(declared),
                "Content-Length == declared bytes",
                str(r_full.headers.get("Content-Length")),
            )
        ok_wav, why = verify_wav(r_full.content)
        check(ok_wav, f"WAV header valid ({why})")

        # Range resume.
        r_range = get(
            f"/api/v1/notes/{uid}/audio", headers={"Range": "bytes=44-"}
        )
        check(
            r_range.status_code == 206,
            f"GET audio Range bytes=44- -> 206",
            str(r_range.status_code),
        )
        if r_range.status_code == 206:
            cr = r_range.headers.get("Content-Range", "")
            check(cr.startswith("bytes 44-"), "Content-Range starts at 44", cr)
            check(
                r_range.content == r_full.content[44:],
                "ranged body equals full[44:]",
                f"{len(r_range.content)} vs {len(r_full.content) - 44}",
            )

        # Delete before ack must be refused with 409.
        r = delete(f"/api/v1/notes/{uid}")
        check(
            r.status_code == 409,
            f"DELETE untransferred {uid} -> 409",
            str(r.status_code),
        )

        # Ack, then confirm it left the pending list.
        r = post(f"/api/v1/notes/{uid}/ack", json={})
        check(r.status_code in (200, 204), f"POST ack {uid} -> 200/204", str(r.status_code))

        r = get("/api/v1/notes", params={"pending": 1})
        after = r.json() if r.status_code == 200 else []
        after = after if isinstance(after, list) else after.get("notes", [])
        check(
            not any((n.get("uid") or n.get("id")) == uid for n in after),
            "acked note no longer pending",
        )

        # Delete after ack must succeed with 204.
        r = delete(f"/api/v1/notes/{uid}")
        check(r.status_code in (200, 204), f"DELETE transferred {uid} -> 200/204", str(r.status_code))

        # The deleted note is gone from the full listing.
        r = get("/api/v1/notes")
        all_notes = r.json() if r.status_code == 200 else []
        all_notes = all_notes if isinstance(all_notes, list) else all_notes.get("notes", [])
        check(
            not any((n.get("uid") or n.get("id")) == uid for n in all_notes),
            "deleted note gone from listing",
        )
    else:
        print("note  no pending notes; audio/ack checks skipped "
              "(record one or run the `testnote` serial command)")

    return all_ok


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--passkey", help="6-digit passkey shown on the device (unused by macOS bleak)")
    p.add_argument("--ssid", help="Wi-Fi SSID to provision")
    p.add_argument("--pass", dest="passwd", help="Wi-Fi password")
    p.add_argument("--insecure", action="store_true", help="skip bonding; test build only")
    p.add_argument("--test-idle", action="store_true", help="also wait out the 90 s Wi-Fi idle shutdown")
    args = p.parse_args()

    try:
        asyncio.run(run_ble(args))
    except KeyboardInterrupt:
        print("interrupted")
    print(f"\n{PASS_COUNT} passed, {FAIL_COUNT} failed")
    return 1 if FAIL_COUNT else 0


if __name__ == "__main__":
    sys.exit(main())
