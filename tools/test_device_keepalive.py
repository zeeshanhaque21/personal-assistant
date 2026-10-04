"""Safety checks without issuing any device command.

Run: python3 -m unittest discover -s tools -p test_device_keepalive.py
"""
import unittest
import json
from unittest.mock import patch

import device_keepalive as keepalive
import transfer_acceptance_watch as transfer


class KeepaliveTest(unittest.TestCase):
    def setUp(self):
        self.saved = {"esp32_stayawake": 0, "stay_on_while_plugged_in": "0",
                      "screen_off_timeout": "30000"}

    def test_rejects_untrusted_saved_shell_values_before_commands(self):
        self.saved["screen_off_timeout"] = "30000; reboot"
        with patch.object(keepalive, "adb") as adb, patch.object(keepalive, "serial") as serial:
            with self.assertRaises(ValueError):
                keepalive.restore(self.saved, "/dev/null")
            adb.assert_not_called()
            serial.assert_not_called()

    def test_phone_restore_still_runs_if_board_is_disconnected(self):
        def command(*args):
            if args[:3] == ("shell", "settings", "get"):
                return self.saved[args[-1]]
            return ""
        with patch.object(keepalive, "serial", side_effect=OSError("disconnected")), \
                patch.object(keepalive, "adb", side_effect=command) as adb, \
                patch.object(keepalive, "report"):
            with self.assertRaisesRegex(RuntimeError, "Restore incomplete"):
                keepalive.restore(self.saved, "/dev/null")
            self.assertEqual(adb.call_count, 4)

    def test_cycle_reasserts_and_verifies_settings_without_serial_access(self):
        values = {key: "0" for _, key, _ in keepalive.SETTINGS}
        def command(*args):
            if args[:3] == ("shell", "settings", "get"):
                return values[args[-1]]
            if args[:3] == ("shell", "settings", "put"):
                values[args[-2]] = args[-1]
            if args[:3] == ("shell", "dumpsys", "window"):
                return "inputRestricted=false"
            return ""
        with patch.object(keepalive, "adb", side_effect=command), \
                patch.object(keepalive, "serial") as serial:
            keepalive.check_cycle("/dev/null")
            self.assertEqual(values, {key: value for _, key, value in keepalive.SETTINGS})
            serial.assert_not_called()

    def test_lock_is_not_bypassed(self):
        def command(*args):
            if args[:3] == ("shell", "settings", "get"):
                return next(value for _, key, value in keepalive.SETTINGS if key == args[-1])
            return "inputRestricted=true"
        with patch.object(keepalive, "adb", side_effect=command) as adb:
            with self.assertRaisesRegex(RuntimeError, "human unlock"):
                keepalive.check_cycle("/dev/null")
            self.assertFalse(any("locksettings" in call.args for call in adb.call_args_list))


class TransferObserverTest(unittest.TestCase):
    def test_remote_missing_file_on_success_exit_is_not_a_parse_failure(self):
        with patch.object(transfer, "device", return_value=b"stat: 'audio.wav': No such file or directory\n"):
            self.assertEqual(transfer.size("audio.wav"), 0)

    def test_existing_partial_returns_its_size(self):
        with patch.object(transfer, "device", return_value=b"145697792\n"):
            self.assertEqual(transfer.size("audio.wav.part"), 145697792)

    def test_other_remote_errors_are_not_misclassified_as_missing(self):
        with patch.object(transfer, "device", return_value=b"Permission denied\n"):
            with self.assertRaises(RuntimeError):
                transfer.size("audio.wav")

    def test_publication_wait_retries_incomplete_json_and_uses_long_digest_budget(self):
        notes = iter([b"{", json.dumps({"uid": "0-54", "audioPath": "/data/app/" + transfer.DIR + "/audio.wav",
                                       "status": "QUEUED"}).encode()])
        def command(*args, **kwargs):
            if args[:3] == ("shell", "dumpsys", "connectivity"):
                return b"Transports: VPN"
            if "head" in args:
                return b"header"
            if "sha256sum" in args:
                self.assertEqual(kwargs.get("timeout"), 300)
                return b"a" * 64 + b"  audio.wav"
            if args[-1].endswith("note.json"):
                return next(notes)
            return b"0-54\n"
        with patch.object(transfer, "device", side_effect=command), \
                patch.object(transfer, "size", return_value=transfer.EXPECTED), \
                patch.object(transfer, "validate_header"), \
                patch.object(transfer.time, "sleep"), patch.object(transfer, "report") as report:
            transfer.main()
            states = [call.args[0] for call in report.call_args_list]
            self.assertIn("TRANSFER_DEGRADED", states)
            self.assertEqual(states[-1], "PHONE_RECEIPT_VALIDATED")


if __name__ == "__main__":
    unittest.main()
