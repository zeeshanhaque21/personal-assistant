# Pixel runtime repair and firmware validation deployment

## Reproduced phone failure

The actual Pixel screen showed 44 notes, 38 Ready and six Failed.
The first failed note persisted `dlopen failed: library "libsherpa-onnx-jni.so" not found`.
The other five persisted `com.k2fsa.sherpa.onnx.OfflineRecognizer`, consistent with subsequent failed class initialization.
The deployed live APK contained only `libandroidx.graphics.path.so`, with no sherpa, LiteRT or LiteRT-LM native runtime.
The integration worktree contained the Kotlin binding jars but no `core/src/main/jniLibs` assets.
The earlier unit/build/lint passes did not establish a runnable native pipeline.
This deployment omission is tracked as issue #24.

## Repair and proof

`verifyLiveNativeRuntime` now rejects live packaging when any of the ten native libraries or three binding jars is missing or empty.
Before provisioning, `:app:assembleLiveDebug` failed at that gate with all ten missing libraries listed.
Existing release AARs were copied read-only from the original checkout and verified against the committed pins by `core/fetch-libs.sh`.
The same script extracted runtime assets and downloaded the two pinned OpenCL accelerator files.
No original-checkout file was edited.
The rebuilt APK contains all ten required arm64 native libraries.
The native-complete APK installed in place successfully.

One representative 14.464-second failed recording, `0-38`, was retried through its actual Try again button before further validation.
It reached Ready with 161 transcript characters, 35 timed words and one speaker segment, preserving its audio.
Device logs report 2421 ms ASR and 1354 ms GPU FP32 diarization for this sample.
Native speaker embedding extraction initialized with the existing CAMPPlus model.
This is initialization evidence, not speaker identity calibration or cross-recording accuracy proof.
Later readback found five of the six original failed recordings Ready, with only the 61-minute recording still Failed and not yet retried by this agent.
The agent subsequently requested Try again for that final recording through its actual detail screen.
Immediate metadata still showed Failed, so completion or even a visible queued transition is not claimed.
Nine additional device recordings were imported, with one processing and eight queued.
Ongoing processing was not stopped for validation.

## Separate remote enrichment failure

The recovered sample reported correction and description warnings while preserving its original transcript.
The phone explicitly selects the remote `wbuddy/deepseek-v4.1-flash` model.
A harmless non-stream request to that configured endpoint reproduced HTTP 400 code 11101, stating non-stream requests are unsupported.
The equivalent stream request returned HTTP 200 with OpenAI SSE content deltas, `finish_reason: stop` and `[DONE]`.
`RemoteLlmBackend` now requests streaming and assembles content and fragmented tool arguments.
Truncated, disconnected and explicit error streams fail closed rather than becoming successful empty replies.
Four parser regressions pass, covering Unicode content, fragmented arguments, truncation/disconnection/error and compatible JSON responses.
This repair is tracked as issue #25.
The corrected APK installed only after the previously processing 10-minute recording reached Ready.
Re-suggest was requested through the actual sample UI, but its persisted enrichment warning had not cleared within the bounded 95-second observation.
Do not claim full physical enrichment acceptance from parser tests or the harmless endpoint probe.
Subsequent logs show active ASR chunk progress for the newly imported long recording; its work was left intact.
The actual Pixel screen later showed 23/43 minutes transcribed, then 24/43 minutes, demonstrating continued progress rather than a stalled process.

## Firmware update

The user explicitly confirmed that the attached ESP32 could be stopped and restarted.
The target was verified as ESP32-S3-PICO-1, 8 MB flash and 8 MB PSRAM, MAC `ac:27:6e:d1:ee:c8`, at `/dev/cu.usbmodem1101`.
The lead rebuilt the firmware into `build/firmware-monorepo` using the checked-in custom dual-OTA partitions.
The actual compiled partition binary was inspected, rather than relying on the compiler's misleading maximum-size summary.
The 1827136-byte application fits its 3 MiB slot.
A complete 8388608-byte flash backup was retrieved before upload and hashed locally.
The first backup attempt timed out without creating a file; a bounded retry at 921600 baud completed successfully.
The verified backup is gitignored and mode 600 at `build/deployment-validation/esp32-preupdate-flash.bin`.
Its SHA256 is `052698053ac4da8374092bdbadbac0e6476d6610d690cf4d43cdc9f37587cfc3`.
The existing partition binary matches the compiled partition binary exactly.
Upload succeeded, verified all written hashes and reset the device.
Upload erased only bootloader, partition table, OTA metadata and the application regions, leaving the NVS region untouched.
No SD card erase or recording deletion was requested.
Post-update serial output reports `BLE up, name=NoteBuddy-EEC8` and `bonded=1`.
This proves boot and BLE initialization, not battery sleep, recording continuity, receiver sharing or every release gate.

## Final software validation

`:core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug :app:lintLiveDebug --console=plain --max-workers=1` passes after both Android fixes.
All 320 core and 29 app tests have zero failures/errors, with two optional core skips.
PR #15 remains draft and unmerged while the remaining physical acceptance gates and real enrichment outcome are unresolved.
Screenshots and backups remain in the gitignored deployment-validation directory because they contain private user data.

## Repeatable deployment lesson

Provision and checksum native assets in each leased worktree before building a live APK.
Inspect the packaged ABI libraries and run one real recording through the deployed pipeline before describing an Android build as deployment-validated.
Tests and Kotlin compilation can succeed when JNI libraries are entirely absent.
