# Whole-stack battery objective

The user clarified that the goal is the full Note Buddy stack, not an isolated firmware retry feature or another power sweep.
The product has two primary modes: always-on recording and low-power standby.
Firmware mode ownership, on-device UI, BLE protocol, Android mode controls, background discovery, transfer and acknowledgement must agree on those modes.

## Always-on recording

Keep the existing real microphone capture and segmentation path running continuously.
Use the measured 80 MHz capture baseline and avoid unnecessary display refreshes, Wi-Fi sessions and continuous BLE links.
Preserve recordings across safe mode changes, failures and synchronization.
Do not describe a clock reduction alone as completion of this mode.

## Low-power standby

Use deep sleep between button-triggered activity and bounded sync attempts.
Retain the pending-note snapshot and failed-attempt budget in RTC memory.
Back off from roughly five minutes, stop timed retries after five failures, show waiting notes and permit manual wake.
Successful durable sync resets the retry budget.
BLE coordinates transfer; bulk audio transfer should use the agreed device-hotspot path with a matching Android client.
Turn radios and switched rails off when their work is complete.

## Verified current seams and gaps

The firmware's `recordAlways()` blocks the main loop, which also services the phone-link HTTP and lifecycle work.
The Android repository's `watchStatus()` only initiates automatic transfer when `rec` is false.
The Android `DeviceRepository` currently exposes pairing, Wi-Fi and sync operations but no explicit device-mode operation.
The Android Device screen shows recording/link status and Wi-Fi controls but no two-mode selector.
Its bulk-transfer path requests `wifi_up` and assumes a reachable LAN IP; the existing fallback is the phone hotspot, not the agreed device hotspot.
These are integration gaps, not all diagnosed defects, and the capture/sync scheduling must be resolved without silently introducing recording gaps or unsafe concurrent SD access.

## Existing work to retain

The `feat/power-lifecycle` branch contains the RTC retry policy, standby sleep integration, waiting-note screens, durable-ACK readback guard and 80 MHz always-on capture.
The production image built and flashed successfully.
The complete ten-second-per-step power-sweep regression passed with timer wake and no dropped frames.
That diagnostic is supporting evidence only; it does not validate the whole two-mode record/sleep/wake/phone-transfer workflow.
The firmware PR remains a draft, with the device-hotspot transport and whole-stack mode integration incomplete.

## Next complete slice

Trace the explicit mode setting and safe transition from both device buttons and Android through firmware capture/standby ownership.
Align the protocol and phone state with sleeping versus recording, without treating expected standby disconnection as a failure.
Complete the agreed transfer session and deterministic radio shutdown after durable acknowledgement.
Validate one real mode-change/record/sleep/wake/phone-transfer sample before longer battery or repeated retry runs.
Compare measured whole-device consumption against the existing do-nothing/idle baseline without claiming an unmeasured battery-life gain.
