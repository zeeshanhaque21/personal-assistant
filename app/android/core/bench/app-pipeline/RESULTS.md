# :core benchmark results

All numbers below are measurements, not estimates.
Pixel 7 Pro numbers are kept only as a labelled reference; the Note 10+ (SM-N975U1, Adreno 640) is the target device.

Scoring: `bench/score.py wer|der`, references in `bench/data/`.

## Validation bars

| bar | value |
|---|---|
| WER | <= 0.20 |
| DER @ collar 0.25 | <= 0.05 |
| Case 1 (app open, top-app) 30 s clip STT decode | <= 3.8 s |
| Case 1 5-minute note end to end | <= 90 s |
| 5-minute note word count | >= 700 |
| diarization accelerator | gpu |

## A: real pipeline, Pixel 7 Pro (labelled Pixel reference, not the target device)

| metric | value | bar | verdict |
|---|---|---|---|
| 30 s clip WER | 0.1538 | <= 0.20 | pass |
| 30 s clip DER @ collar 0.25 | 0.0134 | <= 0.05 | pass |
| speakers | 2 | - | - |

## C: diarization root cause on the Note 10+ (Adreno 640)

The intermittent "zero speakers" failure is **deterministic per config**, not flaky.
Measured with the app-process probe (`PipelineProbeService`), 10 fresh-process launches and 10 back-to-back
in-process passes per config, all on the 30 s clip.

| config | graph B precision | fresh runs | back-to-back passes | result per run | verdict |
|---|---|---|---|---|---|
| `gpu_fp16` (= `Precision.DEFAULT`) | DEFAULT | 10/10 | 10/10 | `runs=0 speakers=0 maxProb=0.0862` | **always fails** |
| `gpu_fp32` | FP32 | 10/10 | 10/10 | `runs=9 speakers=2 maxProb=0.9993` | **always correct** |
| `cpu` | FP32 | 10/10 | 10/10 | `runs=9 speakers=2 maxProb=0.9993` | always correct |

Key facts:
- `gpu_fp16` fails on **pass 0 and pass 9 alike** (`maxProb=0.0862` every time), so the failure is not a
  first-pass async hazard and not "results read before the GPU finished".
- `gpu_fp32` succeeds on a **fresh process first run** 10/10, so the earlier "same config failed then succeeded"
  report was a **reporting ambiguity, not a retry**: the guard's first attempt was the *pinned* `gpu_fp16`
  (`maxProb` 0.0862/0.0863 = the FP16 signature), and `gpu_fp32` was how it *recovered*.
- The compile log now records requested precision at every graph B compile:
  `graphB compiled: requested precision=DEFAULT accelerator=gpu` for `gpu_fp16`,
  `... precision=FP32 ...` for `gpu_fp32`. The label and the compiled graph agree; there is no stale-graph plumbing bug.
- Inference is `nan=0 inf=0` and `validSpread=true` in every single run, including the failing ones. The failure is
  a numerically-wrong (but finite) FP16 compute path on this delegate, not a buffer/synchronisation fault.
- Raw evidence: `latest_note10/repeat/fresh_*.csv`, `backtoback_*.csv`, `rttm_*`; guard log `latest_note10/guard/guard.log`.

Note on naming: `GPU_FP16` maps to `Precision.DEFAULT` (no explicit precision request, delegate picks; on this Adreno
that is FP16). The label follows the upstream Nemotron-LiteRT sample. Recorded here because the compile log prints
`DEFAULT`, not `FP16`.

### Fix shipped

1. `Diarizer.CONFIG_PREFERENCE = [GPU_FP16, GPU_ACCUM, GPU_FP32, CPU]`; one-time on-device calibration probes them
   in order and caches the winner in `cacheDir/diar_calibration.txt` (a failing config is closed and skipped).
   On the Note 10+ it rejects `gpu_fp16`, rejects `gpu_accum`, and caches **`gpu_fp32`** (one-time cost 15.3 s).
2. When the calibration clip is unavailable the unverified fallback is **`GPU_FP32`**, not the first preference, so
   a DEFAULT-precision-failing device cannot ship the broken config even without a clip.
3. `DiarizerGuard` remains as a safety net: if ASR produced words but diarization yields 0 speaker runs (or logits are
   non-finite/degenerate), it tears the engine down, escalates `gpu_fp16 -> gpu_accum -> gpu_fp32 -> cpu`, reruns, and
   labels the note `nemotron-3-diarization-<cfg>-retry` so a fallback is never silent.

Guard verified on real hardware (pin `gpu_fp16`, production path):

```
NoteBuddyQueue: diarization looked wrong on gpu_fp16 (ASR produced words but diarization produced 0 speaker runs (maxProb=0.0862)); retrying on a safer configuration
NoteBuddyDiar:  diar engine pinned to gpu_accum
NoteBuddyQueue: diarization looked wrong on gpu_accum (... 0 speaker runs (maxProb=0.0863)); retrying on a safer configuration
NoteBuddyDiar:  diar engine pinned to gpu_fp32
NoteBuddyQueue: diarization recovered on gpu_fp32
NoteBuddyProbe: guard: config=gpu_fp32 accel=gpu runs=9 retry=first pass gpu_fp16: ASR produced words but diarization produced 0 speaker runs (maxProb=0.0863); recovered on gpu_fp32 label=nemotron-3-diarization-gpu_fp32-retry
```

## C: STT chunking on the Note 10+ (5-minute note)

Issue found and fixed: Parakeet silently drops **interior** spans from a window while still reporting a "full"
`lastWordEnd`, so a fixed tiling left dropped audio covered by no chunk. Two changes:

1. Decode-feedback chunking: after each chunk, the next starts at the previous chunk's actual decode stop minus a
   1 s lead-in, never later than the plain overlap step (`ChunkedTranscriber.nextOffset`, `LEAD_IN_SECONDS = 1.0`).
2. A clip at most `SINGLE_CHUNK_MAX_SECONDS = 30` decodes in one pass; only a longer note uses the
   `MAX_CHUNK_SECONDS = 15` window with the feedback loop.

Measured trade-off that set these constants:

| long-note window | 30 s clip words | 5-min words | 5-min WER |
|---|---|---|---|
| 20 s | 69 (interior span lost) | 719 | 0.1923 |
| 30 s | 75 | 621 | 0.3282 |
| 15 s | 75 (single pass) | 755 | 0.1872 |

## C: results on the Note 10+ (final build)

| metric | value | bar | verdict |
|---|---|---|---|
| 5-min note words (Case 1 open, timed) | 755 | >= 700 | pass |
| 5-min note WER (vs `ref_five_minute.json`, 780 words) | 0.1872 | <= 0.20 | pass |
| 5-min note WER (untimed correctness build) | 0.1923 | <= 0.20 | pass |
| 30 s clip WER (vs `ref_groq_whisper-large-v3.json`, 80 words) | 0.1125 | <= 0.20 | pass |
| 30 s clip WER (vs `ref_openai_gpt-4o-transcribe.json`, 78 words) | 0.1538 | <= 0.20 | pass |
| 30 s clip DER @ collar 0.25 | 0.0134 | <= 0.05 | pass |
| 30 s clip DER @ collar 0.00 | 0.0349 | - | reference |
| diarization accelerator | gpu (`gpu_fp32`, LITERT_CL) | gpu | pass |
| 30 s clip STT decode | 3.4-4.8 s | <= 3.8 s | see below |

Timed Case 1 (app open / top-app), final build:

| run | words | total | STT decode | config |
|---|---|---|---|---|
| open 30 s #1 | 75 | 20809 ms | 4.2 s | gpu_fp32 |
| open 30 s #2 | 75 | 20916 ms | 4.2 s | gpu_fp32 |
| open 30 s #3 | 75 | 14692 ms | 3.4 s | gpu_fp32 |
| open 5 min #1 | 755 | 70039 ms | 45.7 s | gpu_fp32 |
| background 30 s #1 | 75 | 21750 ms | - | gpu_fp32 |

- 5-minute note end to end: **70039 ms** (bar <= 90 s) pass. Peak PSS ~1.40 GB.
- 30 s clip STT decode: 3.4-4.8 s across runs. Two of five samples exceed the 3.8 s bar; run #3 was 3.4 s. The bar is
  met intermittently, not reliably, on this device. Treat as **at the edge, unverified as a consistent pass**.
- Background 5-minute Case 1: the timed run produced no output (only `delegation.txt`/`logcat.txt`), so it is
  **not measured**. An earlier non-timed background probe did complete: 755 words, WER 0.1872, but
  `stt decode=520021 ms` and `total=640791 ms` under the `background` cpuset (`0-3`). Background 5-min timing is
  **not verified**.

## B: mock device transport

Both tests pass (`OK (2 tests)`):
- full download 960104 bytes -> ack
- range resume from 4096 -> ack
- truncated note rejected (`got 480052 bytes for 1790400002-3, expected 960104`), no ack

## Open questions / unverified

- 30 s clip STT decode does not reliably stay under the 3.8 s bar (3.4-4.8 s observed). Needs a longer timed sample
  to decide whether that bar is achievable on this device or needs revision.
- Background 5-minute end-to-end timing not measured (timed run produced no output; one untimed background probe
  completed at 640791 ms).
- `gpu_accum` (`Precision.ACCUM`) also fails with the FP16 signature (maxProb 0.0863) on this device; it is kept in the
  escalation chain but never selected by calibration here.
- `GPU_FP16` maps to `Precision.DEFAULT`, i.e. it does not request FP16 explicitly. Not renamed (contract-facing label
  and upstream sample parity), recorded here.
- Real ESP32 device not available, so the device-link path is built but not tested against hardware.
- `:app` live UI completeness is not verified; only the build is.
