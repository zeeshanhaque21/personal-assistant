# E2E progress (integration agent, 2026-09-26)

Real liveDebug app on the Galaxy Note 10+ (`RF8MA3AWAGZ`) against the ESP32 NoteBuddy-EEC8 (secure firmware v1.6.6).
Screenshots: `docs/e2e/NN-<step>.png`.
Helpers: `docs/e2e/e2e.sh` (shot, ui, tap, log) and `docs/e2e/serial_watch.py` (serial capture after a watchdog reset).

## Needs the user

Nothing yet.

## Steps

| Step | State | Evidence |
|---|---|---|
| 0 Fresh install | done | old app.notebuddy, .demo, .core.test uninstalled; liveDebug installed |
| 1a Welcome, permissions | done | 01-welcome, 02-permissions, 03-system-permission-dialog (granted by tapping Allow) |
| 1b Scan, pair | done after fixes | 04-pair-scan, 06-pair-passkey-dialog (passkey typed from serial), 07-pair-result |
| 1c Device Wi-Fi | in progress | |
| 1d Model download | pending | |
| 2 Transfer | pending | |
| 3 Tone notes processed | pending | |
| 4 Speech sample | pending | |
| 5 Background pickup | pending | |
| 6 Force-stop mid-processing | pending | |

## Bugs found and fixed

1. Pair step showed "Already paired" on a fresh install: its own scan sets SEARCHING, which counted as paired (`ui/onboarding/OnboardingFlow.kt`).
2. Leaving the pair screen never stopped the BLE scan: `stopScan` was launched on the already-cancelled composition scope (`ui/onboarding/Pairing.kt`, now `NonCancellable`).
3. The engine downloaded all 870 MB of models at first launch, before the user reached the Download or Later choice; bootstrap now only resumes a download already started (`core/NoteBuddyCore.kt`, `ModelRepositoryImpl.downloadStarted`).
4. The phone never saw the device: `BLUETOOTH_SCAN` lacked `usesPermissionFlags="neverForLocation"`, so Android 12+ dropped every scan result (0 results even unfiltered, per `dumpsys bluetooth_manager`) (`core/src/main/AndroidManifest.xml`).
5. Found device always showed "Not in pairing mode": the manufacturer-data parser required 6 bytes but Android returns the 4 payload bytes after the company id (`core/device/DeviceRepositoryImpl.kt`).
6. Pairing copy described a non-existent "hold the button 3 seconds" gesture; now says a new device pairs for 3 minutes after power-on, with the menu path as a "Not showing up?" line (`ui/onboarding/Pairing.kt`, demo fake message).
