# On-device power sweep

Tracked in [issue #6](https://github.com/zeeshanhaque21/note-buddy/issues/6).

## Run

Use an inline USB meter and disconnect the battery if you want USB-input readings without charging current mixed in.
Keep USB power connected throughout the sweep.
Turn the phone's Bluetooth off so it cannot connect during the advertising measurement.
Start from an idle device, with no transfer or recording running.
Wait at least 30 seconds after boot so an OTA image can finish its normal self-test.

Send `POWERSWEEP` over the 115200-baud serial console.
The default is 60 seconds per step.
For a short complete check, send `POWERSWEEP=10` instead.
The accepted range is 10 to 300 seconds per step.

USB-Serial/JTAG disconnects once and stays off until the final deep-sleep timer wakes the device.
The e-paper shows the current step and holds its image with the display rail off.
Each measurement timer starts after the screen refresh and rail shutdown, not while the panel is drawing.
Wait five seconds after each new screen before recording the meter reading.
There is deliberately no live countdown or level meter to contaminate the reading.

| Step | State | Action |
| --- | --- | --- |
| 1 | Awake, 240 MHz, audio rail on, BLE off | Read meter |
| 2 | Awake, 80 MHz, audio rail on, BLE off | Read meter |
| 3 | Real always-on capture, 80 MHz, BLE off | Stay silent, read meter |
| 4 | Real always-on capture, 80 MHz, BLE off | Speak continuously, read meter |
| 5 | Awake, 80 MHz, audio rail off, BLE off | Read meter |
| 6 | BLE advertising, 80 MHz, audio rail off | Do not connect a phone, read meter |
| 7 | Real MCU deep sleep, audio and display rails off | Read meter, wait for automatic wake |

Display power is off in every measurement window, so this replaces rather than duplicates the old EPD-on/EPD-off comparison.
Deep sleep runs last, avoiding any USB enumeration between measurement steps.
BLE is the final awake step, followed directly by deep sleep rather than a second NimBLE stack teardown.
The original full run panicked in that second teardown, so the audio-off and BLE steps have been reordered.
The BLE contribution is now isolated against the audio-off baseline in step 5.
The diagnostic deliberately bypasses the normal USB, stay-awake and pending-phone-note sleep guards.
It does not change those guards or any saved settings for normal use.

## Completion and cancellation

Normal boot restores USB, audio, display and phone-link behavior after the timer wake.
The completion screen stays visible until a button press returns to idle.
Send `POWERRESULT` to replay the execution report without restarting the sweep.

A successful execution reports `PASS`, `mask=0x7f`, `error=0`, `reset=8`, and `wake=4`.
Those last two values are ESP-IDF's deep-sleep reset and timer-wake codes.
The report includes elapsed capture seconds, notes saved and dropped frames for both always-on steps.
`PASS` proves execution of the steps, not power savings, actual silence, or the presence of speech.
Readings are USB-input measurements, not battery-only current or a battery-life estimate.

Press REC or PWR to stop the sweep early.
An active always-on take is closed and indexed before reboot, just like ordinary capture.
Speech during the test creates real notes; the diagnostic never deletes them or existing recordings.
An early exit or detected failure reports `INCOMPLETE`, not `PASS`.
Error codes are 1 for button exit, 2 for failed/short/dropped-frame capture, 3 for an unexpected reset, 4 for clock switching failure, and 5 for invalid BLE advertising conditions.
The report is kept across the sweep's final wake, then retained in RAM until the next reboot.

## Repeatable short hardware check

From the parent `personal-assistant` project:

```sh
uv run --with pyserial python tools/power_sweep_smoke.py --port /dev/cu.usbmodem1101 --seconds 10
```

The check observes USB disappearance and return, verifies the final timer-wake report and checks for capture drops or crashes.
It appends and flushes evidence to `firmware-logs/power-sweep-smoke.log`.
It does not take meter readings or validate that a person spoke during the speech step.
