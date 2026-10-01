# Firmware workspace facts

This firmware is tracked directly in the `personal-assistant` repository under `firmware/note-buddy`.
It is not a nested Git repository or a submodule; run Git operations from the project root.
Use the parent project's code graph after indexing; the previous firmware-only graph is historical.
Firmware GitHub Actions live in the root `.github/workflows/` directory, with run steps rooted at `firmware/note-buddy`.

The power sweep is opt-in and must not weaken the normal USB, stay-awake or pending-phone-note sleep guards.
The power-lifecycle branch replaces the five-minute pending-note awake hold with bounded discovery, RTC backoff and a five-failure ceiling.
Pending notes must survive sleep and failed transfer; only a durable acknowledgement resets the successful-sync budget.
BLE is the final awake measurement, with audio off, followed directly by deep sleep.
An earlier version panicked in its second NimBLE teardown at 60 seconds per step despite passing a complete 10-second smoke run.
Full-duration regression is therefore required for this sweep, not only the short smoke check.
USB-input meter readings include the whole board and must not be presented as isolated ESP32 current or battery-life estimates.
Raw reports and user readings live in the parent project's `firmware-logs/` directory.

Production always-on capture uses `alwaysOnBegin/Poll/Finish`, not the blocking diagnostic wrapper.
Keep SD writes, metadata changes, queued BLE commands and completed-file streams on the application owner; the I2S producer only fills the ring.
Do not clear the e-paper framebuffer when restoring its powered-down controller; reload both base-image RAM planes before partial updates.
Source/build/simulator proof is not physical capture, panel or battery proof; outstanding gates are in `docs/TWO_MODE_VALIDATION.md` at the project root.
