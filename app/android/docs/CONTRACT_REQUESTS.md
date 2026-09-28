# Contract requests from `:app` (UX)

Wishes for the frozen `:domain` interface.
Each one is already handled in UI state today; none blocks the UI.

## 1. Why is the queue not moving?

`ProcessingQueue` exposes `active` and `backlog` but not why nothing is running.
Today the UI infers only one reason (models not ready, via `ModelRepository.allReady`) and shows a "Speech models needed" banner.
It cannot tell "waiting for the charger" (when `chargingOnly` is on) or "device offline" apart from "idle".

Proposal: `val paused: StateFlow<PauseReason?>` on `ProcessingQueue`, with `enum class PauseReason { MODELS_MISSING, WAITING_FOR_CHARGER, LOW_BATTERY, THERMAL }`.

## 2. Reset the pairing state machine

`DeviceRepository.pairing` stays at `DONE` or `FAILED` until the next `startScan()`.
The UI works around this by calling `startScan()` on retry, but a pure `resetPairing()` (back to `IDLE` without scanning) would let the pair screen open clean after a previous success.

## 3. Transfer progress per note

`ProcessingStage.TRANSFER` exists, but `active` is a single slot that is usually busy with transcription while transfers run in parallel.
Proposal: `val transfer: StateFlow<ProcessingProgress?>` (or a map by uid), so the "Transferring" chip can show a real progress bar.

## 4. Does the device still hold this recording?

The delete sheet always offers "Also delete from Note Buddy".
A `Note.onDevice: Boolean` (or reuse of `deleteFromDeviceAfterTransfer` state per note) would let the UI hide that option when the file is already gone.

## 2026-09-27: P2–P4 contract (approved by user, Q10 of docs/LLM_ACTIONS_PLAN.md)

Applied directly by the lead so P2, P3 and P4 can build in parallel against one frozen contract.

- `Note.deviceMac: String` → `Note.origin: NoteOrigin` (`Device(mac)` | `Phone`). On-disk `note.json` migrates on read in `NoteCodec`.
- `NoteStatus` gains `RECORDING` (phone notes) and `SUGGESTING` (LLM stage).
- `Note.summary`, `Note.suggestions: List<SuggestedAction>`; `ActionType`, `ActionTier`, `ActionState`.
- `ProcessingStage.SUGGEST`; `ProcessingProgress.doneMs/totalMs` for "Transcribing 42/180 min".
- `ProcessingSettings.sttEngine/llmBackend/remoteLlmUrl/remoteLlmModel/archiveOpus` (defaulted).
- `ProcessingQueue.resuggest(uid, remote)`.
- New services on `NoteBuddyServices`: `recorder: Recorder` (phone-mic recording, `RecordingState`), `actions: ActionRunner`.
