# Parakeet-TDT 0.6B v3 on Pixel 7 Pro: benchmark results

Benchmarks of NVIDIA Parakeet-TDT 0.6B v3 speech-to-text on a real Pixel 7 Pro (Tensor G2, Mali-G710), through two runtimes.

Device: Pixel 7 Pro (cheetah), Android 17 (SDK 37), arm64-v8a.
Serial: `192.168.68.125:35095`.
Test clip: `bench/data/pyannote_sample.wav`, 30.0 s, 16 kHz, mono, s16, two speakers (telephone conversation).

## Summary

| Runtime | Config | Accelerator | Precision | Threads | Load ms | First run ms | Warm ms (3 runs) | RTF | WER | Output |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| sherpa-onnx 1.13.8 | cpu2 | CPU | int8 | 2 | 5765 | 2921 | 3443 / 4172 / 3436 | 0.123 | 0.1538 | full transcript + word timestamps |
| sherpa-onnx 1.13.8 | cpu4 | CPU | int8 | 4 | 6012 | 2626 | 2524 / 2438 / 2529 | **0.083** | 0.1538 | full transcript + word timestamps |
| sherpa-onnx 1.13.8 | cpu8 | CPU | int8 | 8 | 10091 | 6051 | 7818 / 8860 / 9402 | 0.290 | 0.1538 | full transcript + word timestamps |

Track A RTF = warm processing time / 30.0 s audio.
`sherpa_cpu4` is the best baseline: RTF 0.083, transcript WER 0.1538 (78 ref words).
WER is identical across thread counts because greedy decode is deterministic on the same int8 weights.
The noise floor for WER on this clip is 9 percent (the two machine reference transcripts differ by that much), so 15.4 percent is close to floor.

## Word timestamps

Word/sentence timestamps **work** on the sherpa-onnx runtime.
The transducer decoder emits token-level `timestamps` and `durations` in the JSON result line natively (140 tokens, merged to 75 words for this clip).
Example: `Hello?` at 0.00 s, `Hello.` at 0.48 s.
Files: `logs/sherpa_cpu<N>.txt` (plain transcript) and `logs/sherpa_cpu<N>.timestamps.json` (token timestamps plus merged word timestamps).

## Track A: sherpa-onnx

Binary: `sherpa-onnx-v1.13.8-android-aarch64-termux-shared` from `k2-fsa/sherpa-onnx` release v1.13.8.
This is the aarch64 Android CLI build; the plain `-android.tar.bz2` asset ships only jniLibs and has no command-line binary.
It runs with `LD_LIBRARY_PATH` pointing at `libsherpa-onnx-c-api.so`, `libsherpa-onnx-cxx-api.so`, `libonnxruntime.so`, and `libc++_shared.so` from the NDK 27 toolchain.

Model: `sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2` from the `asr-models` release (487 MB), extracted to `models/parakeet/sherpa/`.
It contains `encoder.int8.onnx`, `decoder.int8.onnx`, `joiner.int8.onnx`, `tokens.txt`.

Timed command shape:

```
LD_LIBRARY_PATH=. ./sherpa-onnx-offline \
  --tokens=./models/tokens.txt --encoder=./models/encoder.int8.onnx \
  --decoder=./models/decoder.int8.onnx --joiner=./models/joiner.int8.onnx \
  --num-threads=<N> --decoding-method=greedy_search ./pyannote_sample.wav
```

One first (cold) run then three warm runs per thread count, under the phone lock.

### Transcript (sherpa_cpu4)

> Hello? Hello. Oh hello. I didn't know you were there. Neither did I I thought you know, I heard a beep. This is Diane in New Jersey. And I'm Sheila and Texas, originally from Chicago. Oh, I'm originally from Chicago also. I'm in New Jersey now though. Well there isn't that much difference. At least um you know they all call me a Yankee down here, so we'll kinda hear that in New Jersey now.

### Thermal note

The Pixel 7 Pro has 4 big (Cortex-A78) and 4 little (Cortex-A55) cores.
Eight threads oversubscribes the 4 big cores, and the warm runs throttled within the config (`cpu8` rose 7.8 s to 9.4 s across three back-to-back runs).
`cpu4` is the sweet spot.

## Track B: LiteRT build litert-community/parakeet-tdt-0.6b-v3

### Download and hashes

| File | Size | sha256 (HF) | Verified |
| --- | --- | --- | --- |
| parakeet_tdt_0.6b_v3_5s_i8.tflite | 614,437,424 | f25e5972fe72048f67272e26d4badfe19d876e0fa19027cb2c6c0e0fc4da692b | yes |
| parakeet_tdt_0.6b_v3_5s_i8_stateful.tflite | 614,261,072 | 334745b8bc7fd372b1c213516f0b6338bb827b1a2abb3e77ad35fe6fea5cd16b | yes |
| parakeet_tdt_0.6b_v3_5s_f32.tflite | 2,422,415,168 | ffa0d4cbb94589b78507bcac9d8b5e5b78d84f8f9d86dc8c397da1f433777a85 | yes |

NPU builds exist for Tensor G5/G6, Qualcomm, and MediaTek only. There is **no Tensor G2 NPU build**, so the NPU path is out of scope.

### Signature table (read with ai_edge_litert on the host)

Stateless `i8`:

| Signature | Inputs | Outputs |
| --- | --- | --- |
| `encode` | `args_0` float32 `[1,128,500]` | `output_0` float32 `[1,1024,63]` |
| `decode` | `args_0` `[1,1024,63]` f32, `args_1` `[1,64]` i32, `args_2` `[2,1,640]` f32, `args_3` `[2,1,640]` f32 | `output_0` `[1,63,64,8198]` f32, `output_1` `[2,1,640]`, `output_2` `[2,1,640]` |

Stateful `i8_stateful` adds a third signature `decode_1` (same shapes as `decode`, `args_1` is `[1,4]` instead of `[1,64]`).

### What one call does

- `encode` takes **pre-computed mel features**, not raw audio: `[1,128,500]` float32 = 128 mel bins by 500 frames = 5.0 s at 100 fps. Output `[1,1024,63]` = 1024-dim encoder hidden states for 63 frames (5 s / 80 ms).
- `decode` is the **joint network plus decoder LSTM step**: encoder states, an int32 state, and two `[2,1,640]` LSTM hidden/cell states in, then logits `[1,63,64,8198]` and updated LSTM states out. The `64` axis is the TDT duration/blank branch; `8198` is the vocabulary (Parakeet v3 multilingual).
- Verified on the host: feeding random mel through `encode` then `decode` returns the documented shapes and an argmax over the vocabulary. So the graph does **encode plus one decoder/joint step**, and **not** the full TDT greedy loop, **not** mel extraction, and **not** tokenization.

### Official usage code

No code in the `litert-community` GitHub org (404; it is Hugging Face only) and nothing in `google-ai-edge/gallery` (code search total 0).
The real reference is `google-ai-edge/litert-samples`:
`samples/litert/speech_recognition/AndroidApp` (Kotlin/Java + LiteRT SDK) implements `MelSpectroProcessor` (jLibrosa log-mel), `TdtDecoder` (greedy TDT loop), `HuggingfaceTokenizer`, and `LevenshteinTokenMerger`, with a 5 s window and 2 s overlap for file audio.
The README states Parakeet TDT supports CPU and GPU, and TPU only on "Pixel 10".
No usable HN/Colab snippet exists for a bare CLI transcription.

### Latency on the phone

Binary: LiteRT 2.2.0 `benchmark_model` for Android aarch64, the official prebuilt at `https://storage.googleapis.com/litert/binaries/2.2.0/android_arm64/benchmark_model` (8.0 MB; the URL pattern comes from `litert-samples/benchmark/driver/matrix.yaml`). It runs on the phone. It benchmarked the `encode` signature.

| Config | Accelerator | Precision | Init ms | Warmup first ms | Inference avg ms | Per-5 s RTF |
| --- | --- | --- | --- | --- | --- | --- |
| litert_i8_cpu2 | CPU | int8 | 1569 | 321 | 313.7 | 0.063 |
| litert_i8_cpu4 | CPU | int8 | 1525 | 281 | 239.0 | 0.048 |
| litert_i8_cpu8 | CPU | int8 | 1488 | 322 | 284.5 | 0.057 |
| litert_i8_gpu | GPU (OpenCL) | int8 | 9539 | 372 | 306.0 | 0.061 |
| litert_f32_gpu | GPU (OpenCL) | fp32 | 11438 | 364 | 309.5 | 0.062 |

CPU i8 also measured a clean 187.8 ms (std 2.47) at 34.2 C in an early smoke run; the table above was taken warmer, which is the standing thermal caveat.

GPU delegation, quoted verbatim from the on-device log, identical for i8 and f32:

```
VERBOSE: Replacing 1790 out of 1790 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (encode).
VERBOSE: Replacing 2083 out of 2083 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 1 (decode).
```

So the LiteRT OpenCL delegate took **100 percent of both subgraphs with one partition each and zero CPU fallback** on the Mali-G710.
The GPU is nevertheless **slower** than CPU 4 threads here (306 ms versus 239 ms), and i8 and f32 are essentially equal on GPU (306 versus 310 ms), because the OpenCL path dequantizes to float regardless.
f32 costs 5.2 GB footprint versus 1.4 GB for i8, for no speed gain.

CPU delegation for the CPU runs is XNNPACK, 122 subgraphs delegated (118 `group_norm` plus encoder and decoder). `--use_xnnpack=true` is reported as an unconsumed flag because XNNPACK is on by default.

### Feasibility of full LiteRT transcription

Not feasible in the ~45 minute budget.
A bare benchmark binary cannot transcribe, and the graph does not do its own decoding.
An app would need, host-side: a 128-bin log-mel front-end, the TDT greedy loop (choose token and duration, feed `args_1`/`args_2`/`args_3` back into `decode`), a Hugging Face tokenizer, and a sliding 5 s / 2 s-overlap window.

## Problems

- `sherpa-onnx-v1.13.8-android.tar.bz2` ships only jniLibs, no `sherpa-onnx-offline` CLI. Resolved by using the `android-aarch64-termux-shared` asset, which does contain the CLI.
- `./sherpa-onnx-offline` failed with `CANNOT LINK EXECUTABLE "./sherpa-onnx-offline": library "libc++_shared.so" not found: needed by main executable`. Resolved by pushing `libc++_shared.so` from NDK 27.
- Initial `aria2c` call passed two `-d`/`-o` pairs to one invocation, so the 46 MB Android tar was saved under the model file's name and the real model download aborted with `errorCode=8 Invalid range header`. Resolved by one `aria2c` call per file.
- `benchmark_model --helpfull` does not list the core benchmark flags (`--num_threads`, `--use_gpu`); it prints only gflags and delegate flags (`SetProgramUsageMessage() never called`). The core flags still work and are accepted.
- `benchmark_model` with a relative path failed: `error: expected absolute path: "benchmark_model"`. Resolved by using absolute paths.
- Cooldown to <=33.0 C did not converge within 10 minutes on two attempts (plateaued at 33.9 to 34.6 C); values recorded as the protocol requires.

## Unverified

- sherpa-onnx model tar and Android binary tar sha256: GitHub release assets publish no digest, so both are unverified.
- The model-card claim of "native word plus segment timestamps" for the LiteRT export is unverified on device; the Track A sherpa-onnx timestamps are verified, the Track B ones were not exercised.
- Track B per-window RTF excludes the host mel front-end, the TDT loop, and the tokenizer, so it understates end-to-end latency.
