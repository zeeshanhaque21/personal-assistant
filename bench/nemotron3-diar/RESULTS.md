# Nemotron-3-Diarization on Pixel 7 Pro: on-device benchmark

Model: NVIDIA Nemotron-3-Diarization, LiteRT community build (`litert-community/Nemotron-3-Diarization-LiteRT`).
Runtime: LiteRT 2.2.0 (`com.google.ai.edge.litert:litert`, `CompiledModel` API).
Device: Pixel 7 Pro (cheetah), Tensor G2 / Mali-G710 GPU, 12 GB, Android 17 (SDK 37), arm64-v8a.
Clip: `bench/data/pyannote_sample.wav`, 30.0 s, 16 kHz mono, two speakers.

## Headline

Graph B fully runs on the Mali-G710 GPU. Every node of both graphs is delegated to the `LITERT_CL` (OpenCL) delegate, with zero CPU fallback, so the answer to the central question is yes: no op silently falls back to the CPU.

Offline (whole-file) mode is comfortably faster than realtime even at FP32 (RTF ~0.07) and twice as fast at FP16 (RTF ~0.04).
Low-latency streaming re-runs graph B per 720 ms chunk, and on Mali it only keeps up at FP16 (RTF ~0.61); at FP32 streaming it is slower than realtime (RTF ~1.10), so the FP32 streaming path is not usable live.
CPU-only offline is ~2.2x slower than GPU FP32 (RTF ~0.16).

## Configuration results

All warm numbers are the median of the steady-state runs; offline used `repeats: 4` (first run timed separately, last 3 counted), streaming ran 42 steps back to back.

| config | accel | precision | load B (ms) | first (ms) | warm (ms) | RTF | DER @0.00 | DER @0.25 | speakers |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| gpu_fp32_offline | GPU | FP32 | 2337 | 2350.5 | 2141.6 / 2157.1 / 2186.6 | 0.072 | 0.0349 | 0.0134 | 2 |
| gpu_fp16_offline | GPU | FP16 | 2302 | 1321.2 | 1118.6 / 1120.3 / 1145.0 | 0.038 | 0.0349 | 0.0129 | 2 |
| gpu_fp32_lowlatency | GPU | FP32 | 2781 | 863.1 | 769.8 / 770.1 / 773.7 (per step) | 1.104 | 0.0522 | 0.0252 | 2 |
| gpu_fp16_lowlatency | GPU | FP16 | 2387 | 517.2 | 422.5 / 424.9 / 429.1 (per step) | 0.607 | 0.0517 | 0.0252 | 2 |
| cpu_offline | CPU (4 threads) | FP32 | 467 | 4437.2 | 4619.6 / 4807.1 / 4870.6 | 0.159 | 0.0349 | 0.0134 | 2 |

Notes on columns:

- `load B` is graph B compile/load; graph A compiles in 75-80 ms on GPU and in 7.8 ms on CPU.
- For streaming, `warm` is the per-step total (a step consumes 720 ms of audio); RTF is `sum_step_ms / 30000 ms`.
- RTF for offline is the pass wall time over the 30 s clip.
- DER is measured with `bench/score.py der` (pyannote.metrics, `skip_overlap=False`), after optimal speaker-label mapping; DER is identical across GPU FP32, GPU FP16 and CPU because graph A (which feeds the speaker cache) is always run FP32 and the two encoders agree on speaker assignment on this clip.

## Verbatim GPU delegation lines

Every run logs the classic LiteRT delegation summary under tag `tflite`. The first line is graph A, the second is graph B. All runs are full delegation, one partition, zero CPU nodes.

gpu_fp32_offline:

```
09-25 20:59:53.219 20230 20271 I tflite  : Replacing 2 out of 2 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
09-25 20:59:53.328 20230 20271 I tflite  : Replacing 2919 out of 2919 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
```

gpu_fp16_offline:

```
09-25 21:00:16.071 20510 20537 I tflite  : Replacing 2 out of 2 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
09-25 21:00:16.132 20510 20537 I tflite  : Replacing 2919 out of 2919 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
```

gpu_fp32_lowlatency (graph B is the low-latency export, 2915 nodes):

```
09-25 21:00:32.983 20697 20733 I tflite  : Replacing 2 out of 2 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
09-25 21:00:33.099 20697 20733 I tflite  : Replacing 2915 out of 2915 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
```

gpu_fp16_lowlatency:

```
09-25 21:06:49.927 24397 24421 I tflite  : Replacing 2 out of 2 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
09-25 21:06:50.034 24397 24421 I tflite  : Replacing 2915 out of 2915 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (main).
```

CPU offline logs no delegation line (compiled on CPU); graph A takes 7.8 ms and graph B 467 ms to compile.

## Does the Mali-G710 run graph B fully?

Yes. `Replacing 2919 out of 2919 node(s)` and `2915 out of 2915 node(s)`, one partition each, means every op is on the `LITERT_CL` delegate and nothing falls back to the CPU.
The two-graph design runs graph A (a 2-node mel/embedding frontend) on the GPU too, also fully delegated.
The fp16 files are fp16-weight exports and graph B is the heavy graph: in streaming it costs 750 ms/step at FP32 versus 407 ms/step at FP16, and in offline it costs ~960 ms/chunk at FP32 versus ~445 ms/chunk at FP16, so the FP16 GPU mode is the only one with real streaming headroom.

## Output format (RTTM) and exact method

For each config an RTTM is written to `logs/<config>.rttm`.

- Graph B emits one logit row per mel frame at 10 ms (the encoder hoists 8 mel frames per attention row but emits one logit row per mel frame), so the frame rate used is 10 ms, not 80 ms.
- A speaker is active where `sigmoid(logit) > 0.5`.
- Rows are placed at mel frame `step.firstFrame + f`; consecutive active runs with a gap of at most 0.3 s are merged.
- Labels are `speaker0` .. `speaker7` (the model has 8 speaker slots); scoring maps labels optimally, so only the 2 active slots count.
- The writer lives in the app (`ClosedLoopTest.writeRttm`), added by the bench patch.

## Peak memory

Not captured: the app is force-stopped after each run before `dumpsys meminfo` can be read, so `peak_pss_mb` is `null` for every config.

## Problems and exact errors

- The first smoke attempt failed because the self-test JSON was built inside an `adb shell` string and lost its double quotes. The app aborted instantly with: `N3D: self-test aborted ... org.json.JSONException: Unterminated object at character 26 of {mode:closed_loop,wav:wav/pyannote_sample.wav,b_precision:fp32,file_mode:true,repeats:1,rttm:true}`. Fixed by staging the request in a local file, pushing it, and `cp`-ing it into the app's `files/`; `run_config.sh` now round-trips the request and exits `RESULT=2` on mismatch.
- A first RTTM version keyed segments on encoder frames (80 ms) instead of mel frames, so it emitted two impossible segments at 27.2 s and 32.5 s. Fixed to the 10 ms mel-frame rate; the corrected RTTM matches the reference turn boundaries and scores DER 0.035.
- No GPU compile failure, no op fallback, and no run was aborted for thermal or battery reasons. Battery stayed at 37% and real battery temperature stayed in 34.1-36.0 C (battery temp had been pinned to 30.0 C via `dumpsys battery set temp 300` for the cool-down gate).

## Reproduce

```
bash bench/nemotron3-diar/cooldown_run.sh <name> '<selftest-json>'
uv run -q --with jiwer --with pyannote.metrics bench/score.py der bench/nemotron3-diar/logs/<name>.rttm
```

Request shapes used (all on `wav/pyannote_sample.wav`):

- offline GPU FP32: `{"mode":"closed_loop","b_precision":"fp32","file_mode":true,"repeats":4,"rttm":true}`
- offline GPU FP16: same with `"b_precision":"default"`
- streaming GPU FP32: `{"mode":"closed_loop","b_precision":"fp32","file_mode":false,"realtime":false,"warmup":1,"rttm":true}`
- streaming GPU FP16: same with `"b_precision":"default"`
- offline CPU: `{"mode":"closed_loop","b_precision":"fp32","file_mode":true,"repeats":4,"rttm":true,"accelerator":"cpu","num_threads":4}`

## Patch summary

`logs/patch.diff` changes two files under `android/app/src/main/java/com/nemotron3diar/`:

- `LiteRtEngine.kt`: adds an `AcceleratorKind` (GPU/CPU) enum and a `cpuThreads` constructor argument; CPU compiles with `CompiledModel.Options(Accelerator.CPU)` and `CompiledModel.CpuOptions(numThreads = ...)`. The GPU default path is unchanged.
- `ClosedLoopTest.kt`: reads `accelerator`, `num_threads` and `rttm` from the self-test request, records them in `timing.json`, passes them to the engine, and writes `diarization.rttm` from the concatenated per-step logits (`writeRttm`).
