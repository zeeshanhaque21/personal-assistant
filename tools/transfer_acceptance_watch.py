#!/usr/bin/env python3
"""Read-only bounded wait for the preserved 0-54 transfer, not a merge gate.

Emit progress immediately; abort on three minutes without progress, repeated ADB
failure, loss of VPN or eight hours elapsed. Never delete, ACK, restart or reflash.
On publication, validate the WAV header, expected size, note and durable receipt.
Device-side ACK, source digest comparison and other physical gates remain separate.
"""
import json
import struct
import subprocess
import time

from device_keepalive import PIXEL, report

DIR = "files/notes/ac_27_6e_d1_ee_c8_0-54"
EXPECTED = 667430956


def device(*args):
    result = subprocess.run(["rtk", "proxy", "adb", "-s", PIXEL, *args],
                            capture_output=True, timeout=20)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors="replace")[:200])
    return result.stdout


def size(path):
    try:
        return int(device("exec-out", "run-as", "app.notebuddy", "stat", "-c", "%s", path))
    except RuntimeError as error:
        if "No such file" in str(error):
            return 0
        raise


def validate_header(header, size_bytes):
    if len(header) != 44 or header[:4] != b"RIFF" or header[8:12] != b"WAVE":
        raise ValueError("Invalid WAV header")
    if struct.unpack_from("<I", header, 4)[0] + 8 != size_bytes:
        raise ValueError("WAV RIFF size mismatch")
    if header[36:40] != b"data" or struct.unpack_from("<I", header, 40)[0] + 44 != size_bytes:
        raise ValueError("WAV data size mismatch")


def main():
    start = last_progress = time.monotonic()
    previous = failures = 0
    while time.monotonic() - start < 8 * 3600:
        try:
            network = device("shell", "dumpsys", "connectivity").decode(errors="replace")
            if "Transports: VPN" not in network:
                raise RuntimeError("VPN no longer present; acceptance invalid")
            final_size = size(DIR + "/audio.wav")
            partial_size = size(DIR + "/audio.wav.part") if not final_size else 0
            current = final_size or partial_size
            if current > previous:
                previous = current
                last_progress = time.monotonic()
            report("TRANSFER_PROGRESS", bytes=current, expected=EXPECTED, published=bool(final_size))
            if final_size:
                if final_size != EXPECTED:
                    raise ValueError("Published WAV size differs from source header")
                header = device("exec-out", "run-as", "app.notebuddy", "head", "-c", "44", DIR + "/audio.wav")
                validate_header(header, final_size)
                note = json.loads(device("exec-out", "run-as", "app.notebuddy", "cat", DIR + "/note.json"))
                receipts = device("exec-out", "run-as", "app.notebuddy", "cat",
                                  "files/received/ac_27_6e_d1_ee_c8.txt").decode().splitlines()
                if "0-54" not in receipts:
                    raise RuntimeError("Published WAV has no durable receipt yet")
                digest = device("exec-out", "run-as", "app.notebuddy", "sha256sum", DIR + "/audio.wav").decode().split()[0]
                report("PHONE_RECEIPT_VALIDATED", bytes=final_size, sha256=digest,
                       note_status=note.get("status"), context_present=bool(note.get("recordingContext")),
                       device_ack_unverified=True)
                return
            failures = 0
        except ValueError:
            raise
        except Exception as error:
            failures += 1
            report("TRANSFER_DEGRADED", consecutive_failures=failures, error=str(error))
            if failures >= 5:
                raise RuntimeError("Transfer inspection failed repeatedly") from error
        if time.monotonic() - last_progress > 180:
            raise RuntimeError("Transfer stalled for three minutes; partial preserved")
        time.sleep(30)
    raise RuntimeError("Transfer observation exceeded eight hours; partial preserved")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        report("TRANSFER_FAILED", error=str(error))
        raise SystemExit(1)
