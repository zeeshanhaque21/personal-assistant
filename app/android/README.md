# Note Buddy companion (Android)

Receives voice notes from the Note Buddy ESP32-S3 device, transcribes them on the phone (Parakeet v3 int8 via sherpa-onnx, CPU), labels speakers (Nemotron-3-Diarization LiteRT, GPU FP16), and keeps notes in local app storage on the phone (shareable as Markdown).
Cloud backup via Google Drive is planned (issue #6); notes are never pushed to a git repository.
Model choices come from `bench/*/RESULTS.md`; the device link is specified in `docs/PHONE_LINK_PROTOCOL.md`.

## Modules and ownership

| Module | Owner | Contents |
|---|---|---|
| `:domain` | orchestrator (frozen) | `Model.kt`, `Services.kt`: the only interface between UI and engine. Request changes, do not edit. |
| `:core` | engine agent | BLE, Wi-Fi transfer, storage, model download, transcription, diarization, alignment, Markdown export. Entry point `NoteBuddyCore.create(context)`. |
| `:app` | UX agent | Compose UI, theme, navigation, ViewModels, and the `demo` flavor fakes (`app/src/demo`). |
| `app/src/live/.../ServicesProvider.kt` | orchestrator | One line wiring `NoteBuddyCore.create`. |

Root Gradle files (`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/`) belong to the orchestrator.
Each owner adds dependencies only in its own module's `build.gradle.kts`, with literal coordinates (no version catalog).

## Toolchain

- AGP 9.4.1 with built-in Kotlin (do not apply `org.jetbrains.kotlin.android`), Kotlin 2.4.20, Gradle 9.7.1 wrapper, compileSdk/targetSdk 37, minSdk 31, arm64-v8a only.
- `export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=$HOME/Library/Android/sdk`

## Build variants

- `liveDebug`: the only build that goes on a phone, package `app.notebuddy`. `./gradlew :app:assembleLiveDebug`
- `demoDebug` (UI on fakes, package `app.notebuddy.demo`): build and preview on the Mac only. Never install it on a phone.
- One Note Buddy app per phone (user rule, 2026-09-27): never install `.demo`, `.core.test`, `.agenttest` or any other side-by-side package. Update `app.notebuddy` in place with `install -r`; never uninstall it or clear its data.
- Install only with a pinned serial: `adb -s <serial> install -r app/build/outputs/apk/live/debug/app-live-debug.apk`.
  Never run `gradlew install*` or `connected*` tasks: they install on every attached device, which twice
  overwrote the user's Pixel build.

## Devices

### Device hotspot and Android VPNs

After upgrading an already-paired app, Sync requests newly missing device-connection permissions before starting a transfer.
Android groups Bluetooth and nearby Wi-Fi under Nearby devices, but their runtime grants can differ.
If hotspot association succeeds but socket binding fails with `EPERM`, check whether an active VPN prevents direct network access.
On Android Tailscale, use the avatar menu's **App-based split tunneling** to exclude **Note Buddy**, then leave Settings to save.
Tailscale remains active for other apps, but all of Note Buddy's traffic and DNS bypass the tailnet, making tailnet-only services unavailable to it.
See [Tailscale's Android split-tunneling guide](https://tailscale.com/kb/1444/android-app-split-tunneling).

- Pixel 7 Pro is the user's own phone. Agents use it only with the user's explicit go-ahead for that session (granted 2026-09-27 for P4 Google STT, which needs API 33+ and AICore). The serial changes with wireless debugging; check `adb devices -l` for `Pixel_7_Pro`.
  `.locks/pixel` is held by the user by default; the approved agent swaps the owner line and restores it from `.locks/pixel-owner.user-backup` afterwards. Back up `run-as app.notebuddy` data under `backup/` before updating the app.
- All agent device work happens on the Galaxy Note 10+ (USB serial `RF8MA3AWAGZ`). Its wireless debugging serial is not stored in the repo; pass it as `ANDROID_SERIAL`. Always pass `-s RF8MA3AWAGZ` for USB.
  Timed runs on it need `.locks/note10` (same mkdir recipe as below, with `note10` in place of `pixel`); while someone else holds it, do not launch or drive apps on it.
- Superseded rules below that mention the Pixel lock now apply to `.locks/note10`.
- Pixel 7 Pro (historical): wireless debugging. Set `ANDROID_SERIAL` to that serial. Always pass `-s`. Do not commit the address.
- Timed or long-running work on the Pixel needs the lock (installs and screenshots do not):
  `cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant && mkdir -p .locks && for i in $(seq 1 90); do mkdir .locks/pixel 2>/dev/null && { echo "<owner> $(date +%s)" > .locks/pixel/owner; echo ACQUIRED; break; }; sleep 20; done`
  Release with `rm -rf .locks/pixel`; hold it at most 20 minutes; never delete someone else's lock.
- While another agent holds `.locks/pixel`, do not launch or drive apps on the Pixel (screenshots included); wait for the lock to clear.
  The holder force-stops `app.notebuddy.demo` before timing anything, because a running demo UI costs about one CPU core.
- Performance numbers only count from a normal app process (the `live` app or a service in it), never from an instrumentation test process: instrumentation runs cannot load OpenCL (no GPU) and may be scheduled off the big cores.
- Galaxy Note 10+ (SM-N975U1, Android 12 / SDK 31, Snapdragon 855, Adreno, 1440x3040 with curved edges): `RF8MA3AWAGZ`. Shared by the UX and engine agents. Screenshots and installs need no lock; timed runs need `.locks/note10`.
- ESP32 serial port `/dev/cu.usbmodem*`: firmware agent only.
