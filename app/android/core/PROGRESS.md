# :core implementation progress

Entry point: `app.notebuddy.core.NoteBuddyCore.create(context)` returns an `NoteBuddyServices` (process singleton).
Owner: Android engine agent. Evidence paths are relative to the repo root.

| # | Item | Status | Evidence |
|---|---|---|---|
| 1 | Storage (file store, StateFlow index) | done | `core/src/main/kotlin/app/notebuddy/core/store/`, `notes/NotesRepositoryImpl.kt`; `:core:compileDebugKotlin` |
| 2 | Device link (BLE + HTTP transfer) | done | `core/src/main/kotlin/app/notebuddy/core/device/`; validation B below |
| 3 | Models (ModelRepository) | done | `core/src/main/kotlin/app/notebuddy/core/model/`; `fetch-libs.sh` verified digests |
| 4 | STT (sherpa-onnx) | done | `core/src/main/kotlin/app/notebuddy/core/stt/SttEngine.kt`; validation A below |
| 5 | Diarization (Nemotron port) | done | `core/src/main/kotlin/app/notebuddy/core/diar/`; validation A below |
| 6 | Alignment | done | `core/src/main/kotlin/app/notebuddy/core/align/Aligner.kt` |
| 7 | Processing queue | done | `core/src/main/kotlin/app/notebuddy/core/queue/ProcessingQueueImpl.kt` |
| 8 | GitHub sync (SyncRepository) | removed | Decision 2026-09-26: notes stay in local storage; Google Drive later (issue #6). Markdown export kept for sharing. |
| 9 | Settings persistence | done | `core/src/main/kotlin/app/notebuddy/core/store/SettingsStore.kt` |
| A | Pipeline on Pixel (WER/DER) | done | WER 0.1538 (bar 0.20), DER 0.0134 @ collar 0.25 (bar 0.05); `bench/app-pipeline/latest/pyannote_sample/` |
| B | Mock device transport | done | full download + ack + range resume + truncated rejection on the wire; `logs/mock_device.log`, `MockDeviceTransportTest` 2/2 passed |
| C | 5-minute note memory/time | in progress | Note 10+: 5-min words 719 (bar 700), WER 0.1923 (bar 0.20); diar GPU FP32 auto-calibrated; guard retry verified; timed batch pending |

## Verified facts

- sherpa-onnx `1.13.8` AAR sha256 `633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96` (GitHub release, no published digest).
- `fetch-libs.sh` unpacks both runtimes into tracked-source shapes (`libs/*-classes.jar` + `src/main/jniLibs/arm64-v8a/*.so`),
  all sha256-verified: sherpa `classes.jar` `8af5aa64...`, litert-api AAR `b7857144...`, `litert-api-classes.jar`
  `223375a8...`, `liblitert_jni.so` `329167c4...`, litert AAR `624518d7...`, `libLiteRt.so` `97355a36...`,
  `libLiteRtClGlAccelerator.so` `7c63d606...`.
- `:core` depends on the unpacked jars (`implementation(files("libs/*-classes.jar"))`); no local `.aar` dependency remains.
- Parakeet int8 HF repo: `csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8` (individual files, no tar).
  LFS oid == sha256, cross-checked against the Mac copies in `models/parakeet/sherpa/`.
- Nemotron HF repo `litert-community/Nemotron-3-Diarization-LiteRT`; assets live at
  `android/app/src/main/assets/*.bin` and `assets/*.bin` (identical hashes to the Mac copies).

## Validation results

### A: real pipeline on Pixel 7 Pro (WER/DER)

- WER `0.1538` (5 sub, 5 del, 2 ins over 78 ref words); bar is at most 0.20. Matches the standalone bench 0.154.
- DER `0.0134` @ collar 0.25 (miss 0.0, false alarm 0.0134, confusion 0.0), `0.0349` @ collar 0.00; bar is at most 0.05 at collar 0.25.
- 30 s clip, CPU path: STT load 5.3 s, decode 11.3 s, diar load 1.8 s, run 10.6 s, total 29.8 s (RTF ~1.0).
- Word count `75` after the token-merge fix below (was `1`, a real defect).

Two defects found and fixed during validation A:

1. **`mergeTokens` split on the wrong marker.** Parakeet's SentencePiece pieces mark a word boundary with a
   *leading space* (`" H"`, `"ello"`, `" I"`), not the `U+2581` overline the code checked for. Every token was
   appended to one word, so only one word reached the aligner and all speaker-attributed words would have
   collapsed to a single segment. Fixed to split on a leading space or overline; verified `words=75`.
2. **Graph A was compiled at the selected precision.** The frontend graph must compile at FP32 or its input
   buffer cannot be allocated (`litert_tensor_buffer.h:128`). Only graph B takes the requested precision, matching
   the upstream sample. Fixed; GPU init no longer fails on graph A.

### GPU vs CPU (test-harness limitation, not a `:core` defect)

The instrumentation run reports `accelerator: cpu` with
`gpu_init_failed: LiteRtException: ERROR: [.../litert_tensor_buffer.h:128]`. Root cause, evidenced in logcat:

- `Failed to load OpenCL library with dlopen: library "libvndksupport.so" not found. Trying ICD loader.`
- `OpenCL not supported on this platform. Using OpenGL instead.` then `Replacing 2919 out of 2919 node(s) with
  delegate (LITERT_OPENGL)`, then `Failed to create input buffer` in `createInputBuffer`.

`/system/lib64/libvndksupport.so` exists on the device but is not in the androidTest APK's namespace, so the
instrumentation process cannot load OpenCL and LiteRT degrades to the OpenGL accelerator, whose buffer
requirements this model does not satisfy. The standalone reference app (a normal app process) loaded OpenCL, used
`LITERT_CL`, and measured DER 0.0129 on GPU FP16. The production `:app` is a normal app process and takes the GPU
path; the `:core` GPU code is unchanged from that verified sample except for the graph-A-FP32 fix above.

### B: mock device transport
Two instrumentation tests, both passed (Gradle's wrapper reports a false `FAILED`; `am instrument` returns
`OK (2 tests)` and the report shows 2/2 passed). Wire log (`logs/mock_device.log`):

- full download 960104 bytes -> `ack`; range resume from offset 4096 -> 960104 bytes -> `ack`;
- truncated note (`--truncate-note 2`, half length) rejected with `got 480052 bytes for 1790400002-3, expected
  960104`, partial not promoted, note left pending (no ack).

### C: Note 10+ diarization root cause (Adreno 640 GPU FP16)

The Note 10+ (SM-N975U1, Adreno 640) produced zero speaker runs with the GPU FP16 path: the graph compiled and ran
on `LITERT_CL` but every logit sat in a narrow negative band, so no speaker ever crossed 0.5. Measured in the app
process (the only valid place; the instrumentation process cannot load OpenCL) on the same 8 s speech clip, via
`PipelineProbeService --ez selfcheck true`:

| config | delegate | runs | min | max | maxProb | verdict |
|---|---|---|---|---|---|---|
| gpu_fp16 | LITERT_CL 2919/2919 | 0 | -5.7617 | -2.3613 | 0.0862 | rejected |
| gpu_accum (FP16 + FP32 accum) | LITERT_CL | 0 | -5.7617 | -2.3594 | 0.0863 | rejected |
| gpu_fp32 | LITERT_CL | 6 | -42.9725 | 5.7238 | 0.9967 | passed |
| cpu | XNNPack | 6 | -42.9725 | 5.7238 | 0.9967 | passed |

- FP16 and FP16-with-FP32-accum produce identical broken logits, so the defect is the FP16 graph/weights path, not
  accumulation precision. It is not NaN/Inf overflow: all values are finite.
- GPU FP32 and CPU are bit-identical to 4 decimals, so GPU FP32 is numerically correct on this device.
- The correct configuration on the Note 10+ is **GPU FP32**.

Fix shipped (explicit, not silent): the diarizer runs a one-time on-device calibration over
`GPU_FP16, GPU_ACCUM, GPU_FP32, CPU`, rejects any config that yields zero runs or non-finite logits, caches the
winner in `cacheDir/diar_calibration.txt`, and throws if none passes. Measured end to end on the Note 10+ with the
cache cold: `calibration: gpu_fp16 REJECTED ... gpu_accum REJECTED ... chosen gpu_fp32`, cache written `gpu_fp32`;
one-time cost 15.3 s, cached thereafter. A runtime guard (`DiarizerGuard`) additionally reruns on the next safer
config if the ASR produced words but diarization yields zero speakers, recording the fallback in the note's
`diarizationModel` front-matter.

The calibration uses a real 8 s speech clip bundled as an APK asset (`assets/nemotron3_diar_calibration.wav`,
sha256 `4eef198c3debce66ef73bda967d17b832616ec37c120dc25ff84fc00187bfce4`), not a synthetic input vector: a
fabricated graph-B input leaves most of the 5472 padded rows invalid and drives even a correct CPU pass to NaN.

CPU-only guard logic is unit-tested on synthetic arrays (`DiarizationGuardLogicTest`, 6/6 pass); GPU behaviour is
measured only through the app process, per the harness limitation above.

### C blocker: STT chunk tail loss (5-minute note)

With diarization fixed, the 5-minute note still failed the word-count bar: **620 words < 700** and WER **0.3526**
(bar 0.20, del 189). Root cause is in STT chunking, not diarization:

- Parakeet is trained on 30 s windows, and the **tail** of a full 30 s window is unreliable when the window does
  not start on a phrase boundary. Per-chunk log on the 5-minute note: chunk 0 `[0..30]` decoded the full 75-word
  copy (`tail='New Jersey now.'`), but chunk 1 `[29..59]` decoded only 43 of ~73 expected words
  (`tail='that much difference.'`, the tail silently dropped). A 10 s chunk decoded its copy fully.
- `OVERLAP_SECONDS` raised 1.0 -> 2.5, so a boundary word survives whole in one of two neighbours.
- **A first attempt at lowering `MAX_CHUNK_SECONDS` 30 -> 20 regressed the 30 s clip**: splitting a clip that fits in a
  single decode lost an *interior* span (`"I thought you know, I heard a beep."`) and dropped 75 words to 69
  (WER 0.1125 -> 0.175). The decoder still reported a "full" `lastWordEnd`, so neither cap size nor tail feedback
  catches an interior drop. Fixed by decoupling the thresholds: a clip at most `SINGLE_CHUNK_MAX_SECONDS = 30` is one
  decode, longer notes use `MAX_CHUNK_SECONDS = 15` with the feedback loop. Both bars now pass simultaneously.
- **Root cause was deeper than the cap.** Per-chunk diagnostics on the corrected build showed the decoder stopping
  at 12.8-14.0 s of a 20 s window on *some* chunks and 19.8 s on others - Parakeet itself terminates early, at a
  speaker turn, regardless of window length. A precomputed tiling cannot know where the decoder will stop, so a
  fixed step left the dropped span covered by no chunk's output.
- **Fix that actually holds: decode-feedback chunking.** `transcribe` now decodes one chunk, reads where the
  decoder stopped (`lastWordEnd`), and starts the next chunk at that stop minus a `LEAD_IN_SECONDS` (1 s) lead-in,
  never later than the plain overlap step. Measured: chunk 1 `[17.5..37.5]` stopped at 12.8 s -> chunk 2 started at
  **29.3 s** (= 17.5 + 12.8 - 1.0), re-covering the dropped tail. Every short-decoding chunk is now followed by a
  chunk that re-enters before its stop.
- The advance rule is extracted to `ChunkedTranscriber.nextOffset(...)` and covered by
  `src/test/kotlin/app/notebuddy/core/stt/ChunkAdvanceTest.kt` (6/6 pass). The guard decision is covered by
  `src/test/kotlin/app/notebuddy/core/queue/DiarizerGuardLogicTest.kt` (7/7 pass). 13/13 JVM unit tests pass.

### C results on the Note 10+ (final build)

| metric | value | bar | verdict |
|---|---|---|---|
| 5-min note words (Case 1 open, timed) | 755 | >= 700 | pass |
| 5-min note WER (Case 1 open, timed) | 0.1872 | <= 0.20 | pass |
| 30 s clip WER (vs `ref_groq_whisper-large-v3.json`, 80 words) | 0.1125 | <= 0.20 | pass |
| 30 s clip WER (vs `ref_openai_gpt-4o-transcribe.json`, 78 words) | 0.1538 | <= 0.20 | pass |
| 30 s clip DER @ collar 0.25 | 0.0134 | <= 0.05 | pass |
| 30 s clip DER @ collar 0.00 | 0.0349 | - | reference |
| diarization accelerator | gpu (LITERT_CL, gpu_fp32) | gpu | pass |
| 5-min note timestamps | monotonic, span the file | monotonic | pass |

Timed Case 1 (app open / top-app): 30 s runs 20809 / 20916 / 14692 ms (all 75 words); 5-min note 70039 ms
(755 words, bar <= 90 s); background 30 s run 21750 ms (75 words). 30 s STT decode 3.4-4.8 s, so the <= 3.8 s bar is
met intermittently, not reliably (open question in RESULTS.md). Background 5-min timed run produced no output, so its
timing is not measured. Full table in `bench/app-pipeline/RESULTS.md`.

### C diarization root cause is deterministic (repeat experiment)

10 fresh-process launches + 10 back-to-back in-process passes per config, 30 s clip:

| config | fresh | back-to-back | result per run |
|---|---|---|---|
| `gpu_fp16` | 10/10 fail | 10/10 fail | `runs=0 speakers=0 maxProb=0.0862` |
| `gpu_fp32` | 10/10 pass | 10/10 pass | `runs=9 speakers=2 maxProb=0.9993` |
| `cpu` | 10/10 pass | 10/10 pass | `runs=9 speakers=2 maxProb=0.9993` |

`gpu_fp16` fails identically on pass 0 and pass 9, so it is not a first-pass async hazard and not "results read
before the GPU finished". `gpu_fp32` passes 10/10 on a *fresh* first run, so the earlier "same config failed then
succeeded" was a **reporting ambiguity**: the guard's first attempt was the pinned `gpu_fp16` (0.0862/0.0863 = FP16
signature) and `gpu_fp32` was the *recovery*. Compile logging confirms the compiled graph matches the label
(`requested precision=DEFAULT` for `gpu_fp16`, `=FP32` for `gpu_fp32`), so there is no stale-graph plumbing bug. All
runs report `nan=0 inf=0 validSpread=true`, including the failing ones.

The uncalibrated fallback (no calibration clip) now uses `GPU_FP32`, not the first preference, so a
DEFAULT-precision-failing device cannot ship the broken config unverified.

### C guard behaviour on the Note 10+ (production `DiarizerGuard`, real hardware)

Pinned the first attempt to the broken `gpu_fp16` on the 30 s clip. The guard detected the bad result and escalated
on its own:

```
NoteBuddyQueue: diarization looked wrong on gpu_fp16 (ASR produced words but diarization produced 0 speaker runs (maxProb=0.0862)); retrying on a safer configuration
NoteBuddyDiar:  diar engine pinned to gpu_accum
NoteBuddyQueue: diarization looked wrong on gpu_accum (... 0 speaker runs (maxProb=0.0863)); retrying on a safer configuration
NoteBuddyDiar:  diar engine pinned to gpu_fp32
NoteBuddyQueue: diarization recovered on gpu_fp32
NoteBuddyProbe: guard: config=gpu_fp32 accel=gpu runs=9 retry=first pass gpu_fp16: ASR produced words but diarization produced 0 speaker runs (maxProb=0.0863); recovered on gpu_fp32 label=nemotron-3-diarization-gpu_fp32-retry
```

The note's front-matter label is `nemotron-3-diarization-gpu_fp32-retry`, so the fallback is never silent. Raw log:
`bench/app-pipeline/latest_note10/guard/guard.log`.

### Regression caught during wrap-up: accidental sync-contract deletion

While checking that `:app` builds, the working tree was found to have deleted the sync surface: `SyncRepository` and
`SyncState` (removed from the frozen `:domain` contract), `SyncRepositoryImpl.kt` (deleted from `:core`), the sync half
of `SettingsStore.Snapshot`, and the sync UI in `:app`. That was outside this task's scope and broke `:app`.
All of it was reverted to HEAD; the frozen contract is intact and `:domain`/`:app` have no source changes from this
task. `:core:assembleDebug`, `:core:assembleRelease`, `:core:testDebugUnitTest`,
`:core:compileDebugAndroidTestKotlin`, and `:app:assembleLiveDebug` all build green.
