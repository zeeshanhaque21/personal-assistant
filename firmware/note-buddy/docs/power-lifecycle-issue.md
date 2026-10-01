# Merge phone-link firmware, power groundwork and the full-stack plan

Continue the power design agreed in OMP session `01a0ea77-3683-7000-a9b1-c4857fd9adf9`.

## Implemented standby acceptance

- Always-on OFF uses real deep sleep between activity and bounded sync wakes.
- An RTC-retained pending count lets an empty timer wake skip display, SD and radio initialization.
- Pending recordings initiate a BLE coordination window followed by recording transfer.
- Failed phone checks back off from an initial approximately five-minute interval, stop after five failures, and revert to button wake.
- Successful synchronization resets the retry counter.
- E-paper retains a notes-waiting indication; a button wake after retry exhaustion offers sync rather than silently consuming that press as a recording.
- Always-on ON continues the actual capture path, with measured CPU and display optimizations and no lost recordings.
- Preserve USB reachability, explicit stay-awake behavior, pairing, transfer authorization, OTA rollback and the validated opt-in power sweep.

## Dependency and transport

Existing uncommitted firmware work was copied with checksum verification into a leased worktree and checkpointed on `wip/firmware-optimization-base`.
The PR initially used that checkpoint as its base to isolate the new feature diff.
At the user's request to merge all current changes, it now targets `main` and includes the existing phone-link history and preserved baseline as well as the power groundwork and full-stack plan.
The original checkout's 37 changed files were verified unchanged against the preserved baseline before merging.
The latest power-plan description calls for the device hotspot, but the earlier off-LAN implementation uses the phone hotspot.
Keep this transport distinction explicit and preserve existing client compatibility while completing the agreed flow.

## Validation

The production firmware built and flashed successfully, and the short seven-step diagnostic passed with timer wake and zero dropped frames.
The revised power sweep also passed a 60-second-per-step run before the subsequent standby groundwork.
Merge-time host checks for the actual retry policy, segmentation and WAV headers passed under `-Wall -Wextra -Werror`.
The existing synthetic note-number and meter-repaint checks also passed; these are not substitutes for hardware end-to-end proof.
A previously unused test constant was removed so the segmenter check compiles cleanly with warnings treated as errors.
CI passed for the prior head; the final head must pass again after including the plan and retargeting the PR.

## Current status

Implemented the RTC pending snapshot, 30-second discovery windows, three-minute stalled-session ceiling, 5/10/20/40-minute retry backoff and fifth-failure exhaustion.
Added the notes-waiting/sync-offer screens, durable-ACK readback guard and 80 MHz always-on capture with automatic clock restoration.
Fixed Settings touch targets to match its eight rendered rows and repaired CI's missing NimBLE dependency.
The host policy/deadline checks pass and the final production build passed.
The real record/sleep/timer-wake/transfer/ack sample remains pending.
The complete next-work plan is in [docs/TWO_MODE_PLAN.md](https://github.com/zeeshanhaque21/note-buddy/blob/feat/power-lifecycle/docs/TWO_MODE_PLAN.md).
Device-hotspot transport, persistent shared mode control and Android two-mode integration are not implemented in this merge; existing phone-hotspot/LAN transfer stays compatible.
This is a merge of the implemented groundwork, not completion or release of the full battery-optimization project.
Issue #7 remains open for that work.

Refs #7.

## Screen evidence

![Notes waiting with timed retry](https://github.com/zeeshanhaque21/note-buddy/blob/28b631c148aa437dd5e554dfbf2f49194d9ead24/docs/49-notes-waiting.png?raw=true)

![Retry exhaustion retains button wake](https://github.com/zeeshanhaque21/note-buddy/blob/28b631c148aa437dd5e554dfbf2f49194d9ead24/docs/50-sync-exhausted.png?raw=true)

![Button wake offers sync](https://github.com/zeeshanhaque21/note-buddy/blob/28b631c148aa437dd5e554dfbf2f49194d9ead24/docs/51-sync-offer.png?raw=true)
