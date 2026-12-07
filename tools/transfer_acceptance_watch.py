#!/usr/bin/env python3
"""Read-only bounded wait for the preserved 0-54 transfer, not a merge gate.

Emit progress immediately; abort on three minutes without progress, repeated ADB
failure, loss of VPN or eight hours elapsed. Never delete, ACK, restart or reflash.
On publication, validate the WAV header, expected size, note and durable receipt.
Device-side ACK, source digest comparison and other physical gates remain separate.
"""
import json
import os
import re
import struct
import subprocess
import time

from device_keepalive import phone_serial, report

def _mac_slug() -> str:
    """Note-directory slug. Tests use a local placeholder; a real watch must set DEVICE_MAC."""
    raw = os.environ.get("DEVICE_MAC", "02:00:00:00:00:01").strip().lower().replace("-", ":")
    if raw.count("_") == 5 and ":" not in raw:
        raw = raw.replace("_", ":")
    if not re.fullmatch(r"[0-9a-f]{2}(?::[0-9a-f]{2}){5}", raw):
        raise RuntimeError("DEVICE_MAC must be a MAC address")
    return raw.replace(":", "_")

SLUG = _mac_slug()
DIR = f"files/notes/{SLUG}_0-54"
RECEIPT = f"files/received/{SLUG}.txt"
EXPECTED = 667430956


class AcceptanceError(ValueError):
    pass


def device(*args, timeout=20):
    result = subprocess.run(["rtk", "proxy", "adb", "-s", phone_serial(), *args],
                            capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors="replace")[:200])
    return result.stdout


def size(path):
    try:
        output = device("exec-out", "run-as", "app.notebuddy", "stat", "-c", "%s", path)
        # adb exec-out can return zero even when the remote tool prints an error on stdout.
        if b"No such file or directory" in output:
            return 0
        if not output.strip().isdigit():
            raise RuntimeError("Remote stat did not return a size")
        return int(output)
    except RuntimeError as error:
        if "No such file" in str(error):
            return 0
        raise


def validate_header(header, size_bytes):
    if len(header) != 44 or header[:4] != b"RIFF" or header[8:12] != b"WAVE":
        raise AcceptanceError("Invalid WAV header")
    if struct.unpack_from("<I", header, 4)[0] + 8 != size_bytes:
        raise AcceptanceError("WAV RIFF size mismatch")
    if header[36:40] != b"data" or struct.unpack_from("<I", header, 40)[0] + 44 != size_bytes:
        raise AcceptanceError("WAV data size mismatch")


def main():
    start = last_progress = time.monotonic()
    previous = failures = 0
    published_at = None
    while time.monotonic() - start < 8 * 3600:
        if published_at is not None and time.monotonic() - published_at > 600:
            raise AcceptanceError("Post-publication inspection exceeded ten minutes")
        try:
            network = device("shell", "dumpsys", "connectivity").decode(errors="replace")
            if "Transports: VPN" not in network:
                raise AcceptanceError("VPN no longer present; acceptance invalid")
            final_size = size(DIR + "/audio.wav")
            partial_size = size(DIR + "/audio.wav.part") if not final_size else 0
            current = final_size or partial_size
            if current != previous:
                previous = current
                last_progress = time.monotonic()
            report("TRANSFER_PROGRESS", bytes=current, expected=EXPECTED, published=bool(final_size))
            if final_size:
                if published_at is None:
                    published_at = time.monotonic()
                    failures = 0
                if time.monotonic() - published_at > 600:
                    raise AcceptanceError("Published audio has no validated note/receipt after ten minutes")
                if final_size != EXPECTED:
                    raise AcceptanceError("Published WAV size differs from source header")
                header = device("exec-out", "run-as", "app.notebuddy", "head", "-c", "44", DIR + "/audio.wav")
                validate_header(header, final_size)
                note = json.loads(device("exec-out", "run-as", "app.notebuddy", "cat", DIR + "/note.json"))
                if note.get("uid") != "0-54" or not str(note.get("audioPath", "")).endswith(DIR + "/audio.wav"):
                    raise AcceptanceError("Persisted note identity or audio path differs from this transfer")
                receipts = device("exec-out", "run-as", "app.notebuddy", "cat",
                                  RECEIPT).decode().splitlines()
                if "0-54" not in receipts:
                    raise RuntimeError("Published WAV has no durable receipt yet")
                digest = device("exec-out", "run-as", "app.notebuddy", "sha256sum",
                                DIR + "/audio.wav", timeout=300).decode().split()[0]
                if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
                    raise AcceptanceError("Invalid published audio digest")
                report("PHONE_RECEIPT_VALIDATED", bytes=final_size, sha256=digest,
                       note_status=note.get("status"), context_present=bool(note.get("recordingContext")),
                       device_ack_unverified=True, asr_and_context_acceptance_unverified=True)
                return
            failures = 0
        except AcceptanceError:
            raise
        except Exception as error:
            failures += 1
            report("TRANSFER_DEGRADED", consecutive_failures=failures, error=str(error))
            if failures >= 5 and published_at is None:
                raise RuntimeError("Transfer inspection failed repeatedly") from error
            if published_at is not None and time.monotonic() - published_at > 600:
                raise RuntimeError("Post-publication inspection exceeded ten minutes") from error
        if published_at is None and time.monotonic() - last_progress > 180:
            raise RuntimeError("Transfer stalled for three minutes; partial preserved")
        time.sleep(30)
    raise RuntimeError("Transfer observation exceeded eight hours; partial preserved")


if __name__ == "__main__":
    try:
        if not os.environ.get("DEVICE_MAC", "").strip():
            raise RuntimeError("Set DEVICE_MAC to the paired device MAC")
        main()
    except Exception as error:
        report("TRANSFER_FAILED", error=str(error))
        raise SystemExit(1)
