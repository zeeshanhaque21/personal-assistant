# Note Buddy: whole-stack battery optimization plan

## Goal and scope

Make the device last as long as possible while preserving recording reliability and automatic delivery to the phone.
The product has exactly two primary operating modes: **Always-on recording** and **Low-power standby**.
Mode changes, capture, sleep, discovery, transfer and acknowledgement must work as one system across the firmware and Android app.
The power sweep is a measurement tool, not the product and not the main workstream.

I will not introduce additional operating modes, replace the audio format, add a new speech model, or remove existing features just to make a current reading smaller.
I will not claim battery-life improvements from CPU frequency changes or USB measurements alone.

## 1. The two modes

### Always-on recording

- The microphone capture path stays active continuously, including while the user navigates the UI.
- Keep the existing speech segmentation and pre-roll so quiet periods do not become hours of unnecessary SD writes.
- Start from the measured 80 MHz capture baseline rather than continuously running at 240 MHz.
- Keep Wi-Fi off except for a deliberate recording-transfer session.
- Limit BLE to pairing, user interaction and bounded discovery/control windows rather than an indefinite connection.
- Update e-paper on meaningful changes, not continuous timer or level animation, and power its rail off between completed updates.
- Transfer completed recordings, never a WAV file that is still being written.
- A transfer or mode-control request must not silently introduce an audio gap or cause dropped frames.
- A switch to standby finishes and durably indexes the current recording before the microphone and audio rail are turned off.

Always-on means continuous listening/capture, not continuously writing silence, continuously advertising, or continuously maintaining a phone connection.
It cannot use ordinary ESP32 deep sleep while listening, because that stops this microphone capture path.

### Low-power standby

- Power the microphone/audio rail, display rail and radios down when their work is finished.
- Use actual deep sleep between button-triggered activity and scheduled sync attempts.
- A record-button wake starts the existing manual recording path; a menu-button wake opens the controls.
- If there are no unsent recordings, remain asleep until a button press instead of repeatedly booting to check an empty card.
- If recordings are waiting, open a short BLE coordination window, transfer to the phone when available, then return to sleep.
- Back off failed checks with the agreed five-failure ceiling.
- After retry exhaustion, retain a notes-waiting image and allow manual wake; the first wake offers sync as previously agreed.
- Successful durable acknowledgement resets the retry budget.

USB-connected development and explicit stay-awake continue to suppress ordinary sleep.
They are exceptions to the battery-powered standby behavior, not extra product modes.

## 2. One mode setting, owned by the device

The firmware is the source of truth for the selected mode.
Store that choice in NVS only when the user changes it, not on every capture frame, segment or timer wake.
Use RTC memory for the pending-note snapshot and retry history across deep sleep.
Use SD metadata as the authoritative recording/transfer record on a full boot.

Implement one safe transition path used by both device controls and encrypted BLE commands.
The proposed default for existing devices without a saved mode is standby, so an update does not unexpectedly start continuous recording.
Once a user selects always-on, resume that selected mode after an ordinary reboot, with boot repair protecting previously saved audio.

Expose selected mode separately from activity in BLE status.
“Always-on” is a mode; “listening,” “writing a segment,” “transferring,” and “sleeping” are activities within or around it.
The Android app must show the last confirmed device mode, not pretend a local toggle has already changed a sleeping device.

### Safe transitions

| Transition | Required behavior |
| --- | --- |
| Standby to always-on | Initialize audio once, confirm capture started, persist/confirm the mode, then keep capturing |
| Always-on to standby | Finish the current note and metadata safely, stop capture, cut the audio rail, finish any valid bounded sync work, then sleep |
| Standby manual recording to idle | Durably save the recording, offer a bounded sync opportunity, then sleep |
| Either mode to transfer | Only expose completed files; preserve the selected mode and any active capture |
| Transfer complete in standby | Accept the durable acknowledgement, stop Wi-Fi/BLE session work, retain the final display image, then sleep |
| Transfer complete in always-on | Stop Wi-Fi and release the phone link while capture continues |
| Phone requests a mode change while device sleeps | Show that a wake is required or the request is awaiting the next reachable window; never report it as already applied |

Keep the existing long-REC entry as a route to the device mode selector where practical, rather than crowding another tile into the six-tile menu.
Use the same two-choice selector on the Android Device screen.
Do not repurpose the existing stay-awake setting as the mode setting.

## 3. Fix capture and control ownership before adding phone toggles

The current firmware's `recordAlways()` blocks the main loop that normally services phone-link and UI work.
The Android auto-transfer path also refuses to start when `rec` is true.
Those two facts mean a phone toggle or a smaller CPU clock alone cannot complete this design.

Turn the existing capture path into a long-lived engine rather than a blocking screen flow.
Reuse its existing I2S producer and PSRAM ring buffer.
Give audio draining/segmentation a dedicated execution path, with explicit start, stop and completion signaling, so main-loop control and UI remain responsive.
Keep blocking or heavy Wi-Fi, SD and mode-change operations out of NimBLE callbacks; hand commands to the application owner through a bounded queue.

Define ownership of open recording files, note indexing and the shared SD card before allowing transfer alongside capture.
Reuse platform/driver synchronization where sufficient and add only the narrow coordination needed where it is not.
Capture writes must not wait behind a whole network transfer or a long metadata scan.
Expose a completed file only after its header and metadata are committed.

First prove continuous recording plus one completed-file transfer under real SD/Wi-Fi contention.
If the existing hardware cannot do that reliably, report the measured limitation and agree on transfer deferral rather than silently pausing always-on recording.

## 4. Make synchronization a bounded transaction

### Standby wake policy

Use the existing RTC retry groundwork, with failures counted per unsuccessful synchronization opportunity, not per advertising packet or phone connection.
The initial opportunity is followed by retry waits of approximately 5, 10, 20 and 40 minutes.
The fifth failed opportunity disables further timed retries.
A new recording or explicit manual retry starts a fresh budget.
A successful durable acknowledgement resets the failure history while preserving any remaining pending count.

A timer wake with an empty retained pending count should return to sleep without display, audio, SD or radio initialization.
An invalid retained snapshot must cause a normal reconciliation, not an assumption that no recordings exist.
Pairing and pending OTA verification retain their own protected completion windows.

The current 30-second discovery window is a starting point, not a proven universal optimum.
Measure Android background discovery latency before choosing the shortest reliable production window.

### Transfer protocol

Use BLE for identity, metadata, authenticated session coordination and mode control.
Use the **device's hotspot** for the agreed bulk-recording transfer path.
The existing phone-hotspot fallback is not a substitute for that design.
Keep the current LAN protocol compatible during the migration rather than breaking existing clients or setup flows.

Bring up the device AP only after an authenticated phone requests a transfer.
Use WPA2 credentials appropriate for a private session, share them over the encrypted control channel, and shut the AP down when the session finishes or expires.
Bind Android's recording-download HTTP traffic to the selected local Wi-Fi network without unnecessarily routing the rest of the app through a network that has no internet.
Keep transcription/enrichment on the phone, outside the device's awake window.

Verify Android's actual network-join approval and background-execution behavior early.
If the OS requires a user-approved association or interaction, expose that honestly instead of promising silent background hotspot joins.

### Durability and shutdown

A successful sync means the phone has verified the audio and durably saved its local record, and the device has durably accepted the acknowledgement.
It does not mean merely connecting over BLE, obtaining an IP address or beginning a download.
Do not keep the device awake waiting for transcription, cloud processing or Obsidian delivery.

Repair the received-ledger/ACK retry seam: if the phone already saved a note but its ACK failed, a later sync must retry that ACK rather than filtering the note out forever.
Keep acknowledgements idempotent and distinguish locally received notes from remotely acknowledged notes.
Delete device audio only under the existing user-approved deletion policy after the required durability checks.

Use inactivity/no-progress deadlines and an explicit session-complete handoff.
The current absolute three-minute ceiling needs refinement so it cannot sleep between a legitimate download and that file's acknowledgement.
Large files must resume across bounded sessions, with verified partial-download handling, rather than requiring one indefinite awake connection.
After completion, close the HTTP/AP work and release the GATT link promptly.
Standby then sleeps; always-on continues capture with radios no longer doing unnecessary work.

## 5. Optimize the actual power consumers

Apply optimizations in this order, checking recording and transfer reliability after each material change.

1. **Remove unnecessary awake time:** deep-sleep standby, skip empty wakes, stop repeated unsuccessful syncs, and finish sessions promptly.
2. **Remove unnecessary radio time:** no idle Wi-Fi, no permanent GATT connection, bounded BLE opportunities, and no automatic NTP Wi-Fi startup when the phone/RTC can supply time.
3. **Reduce capture CPU cost:** use the verified 80 MHz baseline, block on work instead of polling, and raise clock speed for bursts only if measured total energy and reliability justify it.
4. **Reduce SD work:** retain speech segmentation, avoid writing silence, cache pending/status information instead of reopening every note's metadata for every status/advertisement, and keep header recovery guarantees.
5. **Reduce display cost:** refresh on meaningful changes, finish an async update before cutting power, restore the panel correctly for the next update, and avoid back-powering a switched-off rail through signal pins.
6. **Verify the board-level floor:** inspect the actual audio/display switches, touch controller, RTC, indicators, regulator/charger behavior, USB peripheral and GPIO latch/holds against the schematic and measurements.

The observed deep-sleep diagnostic still consumed 0.105 W / 20 mA at the USB input.
Its source is not established, and it is not a battery-side current measurement.
I will investigate that residual rather than call the device optimized merely because the ESP32 entered deep sleep.
Any hardware modification requires separate approval; firmware work will not silently turn into board surgery.

## 6. Android changes

- Add explicit, confirmed two-mode state and controls to the domain model, repository, BLE protocol and Device screen.
- Show standby disconnection as expected sleeping behavior, not a generic device failure.
- Keep foreground pairing/manual operations separate from background discovery so an idle screen does not pin the device connected.
- Handle periodic wake advertisements and reconnects reliably under screen-off, app-background and OS power-management conditions.
- Join/use the device AP for a bounded transfer and release that network afterward.
- Reconcile local receipt with remote acknowledgement and resume interrupted downloads without duplicate notes.
- Preserve existing permissions, pairing/security, note processing and vault-delivery flows.

Relevant seams are `DeviceRepositoryImpl`, `GattClient`/BLE parsing, `DeviceHttp`, the background scan/transfer path, domain `DeviceState`/`DeviceRepository`, and `DeviceScreen`.

## 7. Implementation sequence and gates

| Phase | Deliverable | Gate before moving on |
| --- | --- | --- |
| 1. Shared modes | Persistent firmware mode, safe device transitions, BLE status/control and Android selector | One real device-to-phone confirmed mode change in both directions; saved audio survives |
| 2. Always-on engine | Responsive continuous capture with main-loop control and quiet-period power behavior | One real speech/quiet/speech sample with intact pre-roll/segments, no dropped frames and no hidden mode-change loss |
| 3. Standby lifecycle | Rails off, real sleep, pending snapshot, timed retry/backoff and manual exhaustion wake | One real record/save/sleep/timer-wake sample, then failure and successful-reset cases |
| 4. Transfer transaction | Device AP, Android network-bound download, durable ACK/retry and deterministic shutdown | One complete record-to-phone verified transfer; interrupt once and recover without duplicate/lost audio |
| 5. Combined modes | Completed-file transfer during always-on and sleep-after-transfer in standby | Validate both full workflows on the paired phone and actual board |
| 6. Power refinement | CPU/SD/display/radio and board-floor improvements | Paired measurements against the same baseline with preserved capture/transfer quality |
| 7. Endurance | Longer recordings, repeated wake/sync cycles and realistic phone-background operation | Only after the small end-to-end gates pass; no crashes, corruption, silent drops or unbounded awake states |

Phases 1 and 2 are coupled because mode commands must remain serviceable during capture.
The first delivered slice will therefore include the minimum responsive capture ownership needed for a real phone-driven mode transition, not a decorative toggle over the old blocking loop.

## 8. Validation and what I will report

Host tests cover mode transitions, malformed/unauthorized commands, retry preservation/exhaustion, partial ACKs, ACK recovery, session deadlines and interrupted-download reconciliation.
Firmware build and Android tests/build must pass for each coherent slice.
Inspect the real on-device mode screens and Android controls, not just their source code.
Retain the existing power sweep as a regression/relative-measurement tool, without treating it as proof of the new product workflow.

On hardware, first validate one complete representative workflow and its real audio/file output before any longer or repeated run.
Compare always-on quiet and speech conditions, standby asleep and wake conditions, and total transfer-session energy under comparable conditions.
Use a stable measured baseline and record voltage, current/power, interval length, phone/radio state, capture errors and reset/wake evidence.
If only the USB meter is available, label USB-input results explicitly and keep battery-side drain and battery-life claims unverified.
Battery runtime testing requires the battery reconnected and charging excluded from consumption measurements.

Report what is implemented, what passed end to end, what remains unverified, and the measured change relative to the baseline.
Do not present theoretical MCU sleep current or a single instantaneous reading as achieved whole-device battery life.

## 9. Existing work and boundaries

Preserve the isolated firmware worktree, prior recordings/configuration and the original checkouts' unrelated changes.
The existing firmware draft PR contains useful RTC retry/sleep groundwork, notes-waiting screens, ACK readback checking, and the 80 MHz capture change.
That image builds, is flashed, and passed the short diagnostic sweep, but the full two-mode stack is not complete.
The original BLE teardown crash is avoided at the standby deep-sleep boundary; repeated radio lifetimes during long-running always-on still require separate validation.

Track the whole-stack work and phase evidence in the existing issue, with dependent firmware/Android changes clearly linked.
Do not merge or release the firmware-only groundwork as the completed battery-optimization project.
No additional implementation or long hardware run is part of this plan response; the next work follows this full-stack sequence.
