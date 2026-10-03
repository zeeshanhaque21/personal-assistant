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

## Implemented seams, pending hardware proof

Firmware uses `alwaysOnBegin/Poll/Finish` for production capture; the blocking `recordAlways()` wrapper remains only for diagnostics.
The I2S producer is separate, while capture drain, SD writes, completed-note indexing and transfer handling share the application owner.
The device's NVS setting owns mode selection, with confirmed device-button and authenticated BLE transitions.
Android exposes mode selection and stores the last confirmed mode without optimistic selection.
`device_ap` capability allows completed-file transfer during always-on capture; older firmware keeps its LAN/phone-hotspot path.
Authenticated `ap_start` shares per-session WPA2 credentials, and Android requests a local-only network used only by its device HTTP client.
`sync_done`, inactivity deadlines and cleanup bound the radio session; local receipt is fsynced before remote ACK and retried after a lost ACK.
Background association can require user approval, with a notification when intervention is needed.
These are source-level implementations with build and software-transaction checks, not proof of lossless capture, physical Wi-Fi association or measured battery savings.
See [validation and outstanding hardware gates](../../../docs/TWO_MODE_VALIDATION.md).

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
