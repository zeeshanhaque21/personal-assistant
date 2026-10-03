# Two-mode Android installation

The latest live Android debug build was installed in place on the Pixel 7 Pro on 2026-10-01.
This supersedes the earlier uninstalled-app blocker, not the remaining full-stack acceptance gates.

- Package: `app.notebuddy`, live backend, version `0.1.0`.
- APK: `app/android/app/build/outputs/apk/live/debug/app-live-debug.apk`.
- Installed APK SHA256 matches the local build: `49e1bafce1379de3c84b5205e9d5af74bc60abffb6e785a32fcdb0ea901b4bf2`.
- `adb install -r -t` returned `Success`; no uninstall or app-data clearing was performed.
- Android reports last update `2026-10-01 09:48:29`; original install time remains `2026-09-29 00:31:26`.
- `app.notebuddy/.MainActivity` launched successfully, and its process remained running at the follow-up check.
- No startup crash markers were observed in the inspected process log.
- Six persisted `note.json` records are accessible after installation; no pre-update count was available for comparison.

The previously installed non-debuggable app disallowed `run-as`, so a private-data backup was not possible before the update.
Android's in-place update retained its data directory rather than replacing it through an uninstall.
No device-hotspot transfer, mode switch, capture-endurance test or battery cycle was performed as part of this installation.
