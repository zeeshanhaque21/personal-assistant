#!/usr/bin/env python3
"""Mock Note Buddy device: the HTTP half of docs/PHONE_LINK_PROTOCOL.md v1.

Serves the real pyannote sample as one or more pending notes so the phone's transfer code
(:core DeviceHttp) can be exercised without the ESP32. Bearer auth, exact Content-Length,
`Range: bytes=N-` resume, ack/delete persistence, and a deliberate truncation mode for the
"reject a short download" test.

Usage:
  tools/mock_device.py --wav bench/data/pyannote_sample.wav --token <64hex> [--port 8099]
  tools/mock_device.py ... --duplicate 3          # three notes, same WAV
  tools/mock_device.py ... --truncate-note 0      # note index 0 returns half its bytes then closes
  tools/mock_device.py ... --unauthorized-uid ... # only that uid 401s

State (pending/transferred/deleted) lives in memory: restart to reset. Prints one JSON line per
request to stderr so the test log shows what the phone did.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ARGS = None
WAV_BYTES = b""
TOKEN = ""
NOTES: dict[str, dict] = {}
LOCK = threading.Lock()


def log(event: str, **kw) -> None:
    sys.stderr.write(json.dumps({"event": event, **kw}, separators=(",", ":")) + "\n")
    sys.stderr.flush()


def load_wav(path: Path) -> bytes:
    data = path.read_bytes()
    if data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        raise SystemExit(f"{path}: not a WAVE file")
    fmt = None
    data_len = None
    pos = 12
    while pos + 8 <= len(data):
        cid = data[pos : pos + 4]
        clen = int.from_bytes(data[pos + 4 : pos + 8], "little")
        body = pos + 8
        if cid == b"fmt ":
            fmt = (int.from_bytes(data[body : body + 2], "little"),
                   int.from_bytes(data[body + 2 : body + 4], "little"),
                   int.from_bytes(data[body + 4 : body + 8], "little"),
                   int.from_bytes(data[body + 14 : body + 16], "little"))
        elif cid == b"data":
            data_len = clen
        pos = body + clen + (clen & 1)
    if fmt != (1, 1, 16000, 16):
        raise SystemExit(f"{path}: expected 16 kHz mono s16, got {fmt}")
    if data_len is None or 44 + data_len > len(data):
        raise SystemExit(f"{path}: data chunk truncated")
    return data


def build_notes(wav: bytes, count: int) -> dict[str, dict]:
    out = {}
    created = 1790400000
    for i in range(count):
        uid = f"{created + i}-{i + 1}"
        out[uid] = {
            "uid": uid,
            "num": i + 1,
            "created": created + i,
            "duration_ms": (len(wav) - 44) // 32,  # 16 kHz mono s16 = 32 bytes/ms
            "bytes": len(wav),
            "tags": ["mock"] if i == 0 else [],
            "transferred": False,
            "deleted": False,
        }
    return out


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_: object) -> None:  # silence the default access log
        pass

    def handle_one_request(self) -> None:
        # okhttp closes the socket right after a rejected download; that reset is expected, not an error.
        try:
            super().handle_one_request()
        except (ConnectionResetError, BrokenPipeError):
            self.close_connection = True

    def _send(self, code: int, body: bytes = b"", ctype: str = "application/json", extra: dict | None = None) -> None:
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if body:
            self.wfile.write(body)

    def _json(self, code: int, payload: object) -> None:
        self._send(code, json.dumps(payload, separators=(",", ":")).encode(), "application/json")

    def _auth(self) -> bool:
        if self.headers.get("Authorization") != f"Bearer {TOKEN}":
            self._json(401, {"err": "unauthorized"})
            return False
        return True

    def do_GET(self) -> None:
        if not self._auth():
            return
        if self.path == "/api/v1/info":
            with LOCK:
                pending = sum(1 for n in NOTES.values() if not n["transferred"] and not n["deleted"])
                live = sum(1 for n in NOTES.values() if not n["deleted"])
            self._json(200, {
                "v": 1, "name": "NoteBuddy-MOCK", "fw": "mock-1", "mac": "ac:27:6e:d1:ee:99",
                "bat": 87, "chg": False, "sd_used_mb": 120, "sd_total_mb": 30436,
                "notes": live, "pending": pending,
            })
            return
        if self.path.startswith("/api/v1/notes?") or self.path == "/api/v1/notes":
            pending_only = "pending=1" in self.path
            with LOCK:
                rows = [
                    {k: v for k, v in n.items() if k not in ("deleted",)}
                    for n in sorted(NOTES.values(), key=lambda n: n["created"])
                    if not n["deleted"] and (not pending_only or not n["transferred"])
                ]
            self._json(200, rows)
            return
        m = re.fullmatch(r"/api/v1/notes/([^/]+)/audio", self.path)
        if m:
            self._audio(m.group(1))
            return
        self._json(404, {"err": "not_found"})

    def _audio(self, uid: str) -> None:
        with LOCK:
            note = NOTES.get(uid)
        if note is None or note["deleted"]:
            self._json(404, {"err": "no_note"})
            return
        body = WAV_BYTES
        if ARGS.truncate_note >= 0 and note["num"] == ARGS.truncate_note + 1:
            body = WAV_BYTES[: len(WAV_BYTES) // 2]
            log("truncated", uid=uid, sent=len(body), expected=len(WAV_BYTES))

        rng = self.headers.get("Range")
        if rng:
            m = re.fullmatch(r"bytes=(\d+)-", rng)
            if not m:
                self._json(416, {"err": "bad_range"})
                return
            start = int(m.group(1))
            if start >= len(body):
                self._json(416, {"err": "range_out_of_bounds"})
                return
            chunk = body[start:]
            log("audio_range", uid=uid, start=start, sent=len(chunk), total=len(body))
            self._send(206, chunk, "audio/wav", {
                "Content-Range": f"bytes {start}-{len(body) - 1}/{len(body)}",
                "Accept-Ranges": "bytes",
            })
            return
        log("audio_full", uid=uid, sent=len(body), total=len(body), sha256=hashlib.sha256(body).hexdigest()[:16])
        self._send(200, body, "audio/wav", {"Accept-Ranges": "bytes"})

    def do_POST(self) -> None:
        if not self._auth():
            return
        m = re.fullmatch(r"/api/v1/notes/([^/]+)/ack", self.path)
        if not m:
            self._json(404, {"err": "not_found"})
            return
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        title = None
        if raw:
            try:
                title = json.loads(raw).get("title")
            except json.JSONDecodeError:
                self._json(400, {"err": "bad_json"})
                return
        uid = m.group(1)
        with LOCK:
            note = NOTES.get(uid)
            if note is None or note["deleted"]:
                self._json(404, {"err": "no_note"})
                return
            note["transferred"] = True
            note["title"] = title
        log("ack", uid=uid, title=title)
        self._send(204)

    def do_DELETE(self) -> None:
        if not self._auth():
            return
        m = re.fullmatch(r"/api/v1/notes/([^/]+)", self.path)
        if not m:
            self._json(404, {"err": "not_found"})
            return
        uid = m.group(1)
        with LOCK:
            note = NOTES.get(uid)
            if note is None or note["deleted"]:
                self._json(404, {"err": "no_note"})
                return
            if not note["transferred"]:
                log("delete_refused", uid=uid)
                self._json(409, {"err": "not_transferred"})
                return
            note["deleted"] = True
        log("delete", uid=uid)
        self._send(204)


def main() -> None:
    global ARGS, WAV_BYTES, TOKEN, NOTES
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--wav", required=True, type=Path)
    p.add_argument("--token", required=True)
    p.add_argument("--port", type=int, default=8099)
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--duplicate", type=int, default=1, help="how many pending notes to expose")
    p.add_argument("--truncate-note", type=int, default=-1, help="0-based note index that returns half its bytes")
    ARGS = p.parse_args()
    if len(ARGS.token) != 64:
        raise SystemExit("--token must be 64 hex chars")
    WAV_BYTES = load_wav(ARGS.wav)
    TOKEN = ARGS.token
    NOTES = build_notes(WAV_BYTES, ARGS.duplicate)
    server = ThreadingHTTPServer((ARGS.bind, ARGS.port), Handler)
    log("listening", bind=ARGS.bind, port=ARGS.port, bytes=len(WAV_BYTES),
        notes=list(NOTES), truncate=ARGS.truncate_note)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
