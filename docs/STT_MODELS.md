# On-device ASR models for a Pixel 7 Pro voice-note app

Research date: 2026-09-25.
Target device: Google Pixel 7 Pro (Tensor G2, Mali-G710 MP7 GPU, Edge TPU, 12 GB RAM, arm64-v8a).
Use case: ESP32-S3 pocket recorder uploads 16 kHz mono 16-bit WAV clips (5 s to 5 min, occasionally 30 min meetings) to the phone.
The phone transcribes fully offline (batch per file is fine), then combines words with a speaker-diarization model (NVIDIA Nemotron-3-Diarization / streaming Sortformer, LiteRT build).
Timestamp alignment to speakers is a hard requirement, so word-level or segment-level timestamps are close to mandatory.
English is primary; multilingual is a plus.
LiteRT is preferred because diarization already uses it, but non-LiteRT runtimes are included where they are clearly better on this phone.

Every number below is either taken from a model card or a leaderboard figure cited on that card, and is labelled as such.
Anything I could not confirm is labelled `unverified`.

## 1. Ranked recommendation

| Rank | Pick | Runtime | Why |
| --- | --- | --- | --- |
| Top pick | `litert-community/parakeet-tdt-0.6b-v3` (int8, 5 s window) | LiteRT CPU | 0.6B multilingual TDT, 6.34 % avg WER on the Open ASR Leaderboard (from model card), word plus segment timestamps native, punctuation and capitalization native, one runtime with the diarizer. Its LiteRT export is the most downloaded ASR model in the org (8,296 downloads in the last month). |
| Runner-up | `sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8` | ONNX Runtime (sherpa-onnx) | Same weights with a mature, battle-tested Android runtime and a documented Android sample. int8 bundle is 640 MB (622 MB encoder plus 12 MB decoder plus 6 MB joiner, from sherpa docs). Word timestamps supported by the transducer decoder. Use this if the LiteRT export underdelivers. |
| Small / fast pick | `litert-community/moonshine-tiny` (int8, 5 s) | LiteRT CPU/NPU | 27M params, 52 MB int8, English-only, designed for low latency on-device. Good for short 5 s pushes and battery-sensitive capture. Lower accuracy than Parakeet and English-only. |
| Best multilingual | `litert-community/Qwen3-ASR-0.6B` (int8) | LiteRT | 30 languages plus 22 Chinese dialects with built-in language identification (from the base card). Caveat: the LiteRT card has no validation and no timestamp documentation, so treat timestamp support as `unverified`. |
| Best pure accuracy if you can afford the RAM | `litert-community/whisper-large-v3-turbo` (i4, 755 MB) | LiteRT CPU | Char-perfect on the card's 9-clip Korean/English set (CER 0.000 both languages, i4 tier), large-family quality. But 30 s window chunking and no built-in word timing you can trust for alignment. |

Ranking note: the ordering weights timestamp reliability first, because speaker alignment is the stated hard requirement.
Parakeet TDT wins on timestamps plus accuracy plus multilingual in one LiteRT artifact.

## 2. Full comparison table

Sizes are the on-disk Android artifact actually present in the repo, read from the Hugging Face API (`?blobs=true`), not the parameter count.
"GPU" means the LiteRT CompiledModel GPU delegate was reported to compile the graph.

| Model | Params | Android artifact size | Runtime | GPU / NPU on Pixel 7 Pro | Reported WER | Timestamps | Punct / casing | Languages | License | Android sample | Key gotchas |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `litert-community/parakeet-tdt-0.6b-v3` | 0.6B | 614 MB (int8), 614 MB (int8 stateful), 2.42 GB (f32); Tensor G5 / G6 builds 1.26 to 1.30 GB | LiteRT CPU | Google Tensor G5 / G6 AOT builds exist; **no Tensor G2 build**; no GPU claim in card | 6.34 % avg, LS clean 1.93 %, LS other 3.59 % (base card, Open ASR Leaderboard) | Word + segment + char (base card) | Yes (base card) | 25 European languages (base card) | apache-2.0 | No sample in the LiteRT repo (`unverified`) | LiteRT card README is empty, no validation numbers, no sample. G2 must run CPU, not NPU. |
| `litert-community/parakeet-ctc-0.6b` | 0.6B | 596 MB (int8); f32 variants 1.2 to 2.35 GB; one 2.3 MB `Google_Tensor_G3` file | LiteRT CPU | Only a 2.3 MB Tensor G3 artifact (likely a frontend); no G2 GPU / NPU claim | Mean WER 7.69, RTFx 4,281 (HF eval results on card); AMI 16.46 | CTC gives frame-level alignment, word timing via CTC collapse (`unverified` for exact API) | No (CTC, no punctuation head) | English | cc-by-4.0 | No | Bigger and worse than TDT v3. CTC has no punctuation / casing. |
| `litert-community/whisper-large-v3-turbo` | ~809M | 755 MB (i4), 1.09 GB (i8) | LiteRT CPU | No GPU / NPU claim; 30 s fixed window graphs | 9-clip ko/en set: i4 8/9 exact, CER 0.000 ko + en (card) | Whisper token timestamps only, at 20 ms granularity; not reliable for tight word alignment | Yes (Whisper decoder) | 99 languages | mit | No | 128-mel frontend required (80-mel silently wrong). Two-signature encode / decode. Decoder has no KV cache, re-runs per step. 30 s window chunking. |
| `litert-community/whisper-large-v3` | ~1.55B | 1.15 GB (i4), 1.63 GB (i8) | LiteRT CPU | No GPU / NPU claim | Char-perfect on the card's 9-clip set (CER 0.000 both tiers); RTF 3.38 to 4.04 desktop CPU | Same as turbo | Yes | 99 languages | mit | No | Too large for 12 GB alongside the diarizer plus the LLM tier; slow (RTF 3.4+ on desktop). |
| `litert-community/whisper-medium` | ~769M | 664 MB (i4), 832 MB (i8) | LiteRT CPU | No GPU / NPU claim | Card does not give a WER table | Same as turbo | Yes | 99 languages | mit | No | int4 must keep token-embedding / logits at int8 or quality collapses (card). |
| `litert-community/whisper-base` | ~74M | 77 MB (i8), 290 MB (f32) | LiteRT CPU | No GPU / NPU claim | Not stated on card | Same | Yes | 99 languages | apache-2.0 | No | Reasonable small Whisper option; expect mediocre accuracy vs Parakeet. |
| `litert-community/whisper-tiny` | ~39M | 41 MB (i8), 151 MB (f32); MediaTek / Qualcomm AOT builds 118 to 158 MB | LiteRT CPU | Only MediaTek and Qualcomm variant files; no Tensor G2 build | Not stated on card | Same | Yes | 99 languages | apache-2.0 | No | Most downloaded LiteRT ASR (7,951), but accuracy is the weakest of the family. |
| `litert-community/whisper-acft` | 39M to 244M | tiny 59 MB, base 101 MB, small 286 MB (all dynamic-range int8) | LiteRT CPU | No GPU / NPU claim | Card gives per-clip CER only, not a corpus WER; short windows track the 30 s behaviour | Whisper token timestamps | Yes | multilingual and `.en` variants | apache-2.0 | No | 5 s / 10 s / 30 s windows; 5 s gives about 14x encoder speedup (card). FUTO audio-context fine-tune, useful for short clips. |
| `litert-community/moonshine-tiny` | 27M | 52 MB (int8), 109 MB (f32); MediaTek / Qualcomm AOT builds | LiteRT CPU / NPU | AOT builds for MediaTek and Qualcomm NPUs; no Tensor G2 build | Not stated on card | None documented (`unverified`) | No documented punctuation head | English | mit | No | Very small and fast; no timestamps documented. Treat as a short-clip / command model. |
| `litert-community/Qwen3-ASR-0.6B` | 0.6B | 794 MB (int8 `.tflite`), 960 MB (int8 `.litertlm`); f32 3.1 GB | LiteRT / LiteRT-LM | Qualcomm and MediaTek AOT builds; no Tensor G2 build | Base card claims SOTA-tier but no WER number on the LiteRT card | Base family has Qwen3-ForcedAligner-0.6B; LiteRT card gives none (`unverified`) | Base card implies punctuation for 30 languages | 30 languages + 22 Chinese dialects, built-in LID | apache-2.0 | No | LiteRT card is a bare placeholder. Timestamp path for the LiteRT export is unverified. |
| `litert-community/granite-speech-5.0-470m-turboctc` | 473M | 518 MB (int8), 994 MB (fp16) | LiteRT CPU only | **GPU delegate fails to compile the graph** (card, measured on Galaxy S26). No NPU. | 4.24 % corpus WER on 20 LibriSpeech dev-clean clips (card parity test); see base card for full benchmark | CTC frame-level, word timing via collapse (`unverified` for exact API) | No (CTC) | English | apache-2.0 | No | CPU-only, no punctuation. Non-autoregressive so it is fast (one encoder forward). Device-validated on Galaxy S26 (CPU). |
| `litert-community/VibeVoice-ASR-BitNet` | ~1.5B effective | 1.98 GB (`.litertlm`) | LiteRT-LM | Measured on Galaxy S26 GPU: 36.1 tok/s decode, all 1243 ops delegated (card) | Not stated | Speaker labels per segment; word timing `unverified` | Yes | en, zh, fr, it, ko, pt, vi | mit | No | 2 GB on disk, needs LiteRT-LM runtime, not plain LiteRT. Ternary weights. |
| `litert-community/VibeVoice-ASR-Streaming-1.5B` | 1.5B | 1.99 GB, int8 2.77 GB (`.litertlm`) | LiteRT-LM | Not stated for this variant (`unverified`) | Not stated | Per-segment speaker labels | Yes | 10 languages | mit | No | Must be driven as a multi-turn conversation, one 2.93 s audio window per turn; one-shot feeding returns only the last ~3.5 s (card). Runtime mismatch: LiteRT-LM not LiteRT. |
| `litert-community/Zipformer-medium-CR-CTC-LiteRT` | not stated | small 46 MB, medium 132 MB, large 298 MB (fp16) | LiteRT CPU | No GPU / NPU claim | Not stated | CTC (Chinese, likely token-level) | No | Chinese (CR) | apache-2.0 | No | Included for completeness; Chinese-focused, not English. |
| `litert-community/parakeet-tdt_ctc-0.6b-ja` | 0.6B | 608 MB (int8), 2.39 GB (f32) | LiteRT CPU | No Tensor G2 build | Not stated | Word / segment (transducer) | Not stated | Japanese | cc-by-4.0 | No | Same family as the top pick but Japanese. |
| `sherpa-onnx` Parakeet TDT v3 int8 | 0.6B | 640 MB (622 MB encoder + 12 MB decoder + 6 MB joiner) | ONNX Runtime (sherpa-onnx) | CPU; sherpa-onnx has no Tensor NPU path | RTF 0.325 with 2 threads on a desktop (sherpa docs sample) | Word timestamps via transducer decoder | Yes | 25 European languages | apache-2.0 | Yes, sherpa-onnx ships Android samples | Second runtime in the app. RTF 0.325 was measured on desktop, phone numbers `unverified`. |
| `whisper.cpp` (ggml) | 39M to 1.55B | GGUF, similar to Whisper sizes above | ggml | Vulkan GPU build available; Mali Vulkan support is `unverified` | Whisper-family WER only | Token timestamps | Yes | 99 languages | mit | Yes, whisper.cpp has Android examples | A third runtime, no diarization story, Vulkan on Mali is untested. |
| Android on-device `SpeechRecognizer` | n/a | 0 (system) | Android platform | Tensor G2 (Google's own model) | Google does not publish WER | Segment-level results with confidence; word timing limited | Yes | many | proprietary / system | n/a (platform API) | Best fallback for a zero-download path, but no file-batch API, no reliable word timing, and it may still call the network unless offline is forced. |

## 3. Pairing with Nemotron-3-Diarization

The diarizer you already chose is `litert-community/Nemotron-3-Diarization-LiteRT`.
It is a 100M-parameter streaming Sortformer that emits one speaker decision per 10 ms frame, for up to 8 speakers, and the output is a list of `begin_seconds, end_seconds, speaker_index` segments plus an optional per-frame probability tensor (from the base card and the LiteRT card).

### Alignment approach

The clean path is Parakeet TDT v3 because it emits native word and segment timestamps, so alignment is a simple interval join.
Run ASR first, take each word's start / end time, then assign the word to the diarization segment whose `[begin, end]` contains the word midpoint.
The diarizer frame resolution is 10 ms and Parakeet word times are coarse-grained per token, so expect boundary jitter of one or two frames at speaker changes.
A measured, more robust variant: use the diarizer probabilities per 10 ms frame and, for each word, pick the speaker with the highest summed probability across the word's span.
This avoids hard segment boundaries and is the standard approach when both sides give time-resolved outputs.

If you instead use a Whisper-family model, both sides give usable but different time bases.
Whisper token timestamps are 20 ms-granular but drift inside the 30 s window and are known to be less reliable than transducer alignment.
Parakeet TDT is the better alignment partner.

### Runtime compatibility

Both the diarizer and the LiteRT Parakeet / Whisper / Granite exports are plain LiteRT models loaded through the same API.
The diarizer card states LiteRT 2.2.0, `CompiledModel` API, minSdk 26, arm64-v8a.
The ConcatenatedModel GPU path used by the diarizer (`CompiledModel.Options(Accelerator.GPU)`) is the same API surface the ASR exports use, so one LiteRT runtime version works for both.
Practical caveat: the diarizer wants the GPU for its good numbers, while several good ASR candidates (granite-speech, parakeet int8) are CPU models.
Running both on CPU at the same time is the riskiest thermal configuration on this phone.
Running ASR on CPU and diarization on GPU, sequentially rather than concurrently, is the safer schedule.

### VibeVoice alternative

If you want speaker labels for free, `VibeVoice-ASR-Streaming-1.5B` prefixes each segment with `Speaker 0:` style labels, which would remove the need for the separate diarizer.
But it is a LiteRT-LM bundle (2 GB), it must be driven one 2.93 s window per turn, and it is a second runtime on top of LiteRT.
Given you already committed to Nemotron-3-Diarization, keep them separate.

## 4. Pixel 7 Pro specific risks

- **Mali GPU is the single biggest risk.** The diarizer's LiteRT card was measured only on a Galaxy S26 (Snapdragon SM8850, Adreno) and states in plain text: "other phones and GPUs are untested". The ASR LiteRT cards that do mention GPUs also only cite Adreno or the Mac Metal path. So the whole GPU story on Tensor G2 Mali-G710 is `unverified`. Budget for a CPU-only first version and treat GPU as an optimization to prove on device.
- **No Tensor G2 NPU build exists for any ASR candidate.** The liter-community builds provide AOT artifacts for MediaTek and Qualcomm, and for Google Tensor only G3 / G4 / G5 / G6 (parakeet TDT v3 has G5 and G6; moonshine and the Whisper family have no Tensor build at all; one 2.3 MB parakeet-ctc `Google_Tensor_G3` file exists but is too small to be the full model). Nothing targets Tensor G2. Plan for CPU.
- **LiteRT NPU path requires API 31+ and arm64-v8a only, and Google Tensor NPU is AOT-only (no on-device JIT) in beta** (from the LiteRT NPU docs). Even if a G2 build appeared, it would be an AOT-only, beta path.
- **Thermals under back-to-back work.** The diarizer card measured that continuous streaming heats the phone GPU until the governor drops the clock (1300 to 500 MHz) and per-step latency roughly doubles (135 ms to 288 ms). A 30 min meeting transcribed in one burst will hit this. Mitigations: transcribe in chunks with pauses, prefer the offline diarizer graph over streaming for files, and do ASR then diarization sequentially instead of concurrently.
- **12 GB RAM ceiling.** The diarizer's two graphs are ~400 MB, Parakeet int8 is ~614 MB, and a LiteRT-LM model (if you add one) is 1 to 2 GB. Loading diarizer plus a Whisper large tier plus an LLM at once will not fit comfortably. Parakeet TDT v3 int8 plus the diarizer is the safe resident set.
- **30 s window chunking for Whisper.** Every Whisper candidate uses fixed 30 s windows; long meetings need chunking with overlap, which creates duplicate or dropped words at boundaries and complicates word-to-speaker alignment. Parakeet TDT and Granite have shorter or pause-based chunking stories that are easier to align.
- **Undocumented exports.** The LiteRT Parakeet TDT v3 and Qwen3-ASR cards are essentially empty, so their Android integration, timestamp API, and real-device speed are unverified. The sherpa-onnx route has documentation and samples, which is why it is the runner-up.

## 5. Newer 2026 releases to watch

These exist on Hugging Face today but do not yet have a litert-community Android conversion as of 2026-09-25.

| Model | Downloads | Likes | Languages | License | Notes |
| --- | --- | --- | --- | --- | --- |
| `nvidia/nemotron-3.5-asr-streaming-0.6b` | 828,281 | 1,136 | 35 languages incl. en, es, de, fr, ja, ko, zh, hi, ar | other | Newer than the Parakeet TDT v3 given in the brief. Cache-aware streaming. No LiteRT build yet. `unverified` for Android. |
| `nvidia/canary-1b-v2` | 54,640 | 424 | 25 European languages | cc-by-4.0 | FastConformer, ASR plus translation. No LiteRT build. |
| `nvidia/canary-qwen-2.5b` | 35,174 | 463 | English | cc-by-4.0 | High accuracy, 2.5B, too heavy for this phone. |
| `nvidia/parakeet-unified-en-0.6b` | 1,530 | 63 | English | other | Unified offline plus streaming, RNNT. No LiteRT build. |
| `moonshine-ai/moonshine-streaming-medium` | 21,490 | 32 | English | mit | Moonshine v2 streaming family. GGUF and ONNX community builds exist; no LiteRT build yet. |
| `moonshine-ai/moonshine-streaming-small` | 20,108 | 12 | English | mit | Same family, smaller. |

MediaPipe did not surface an Android file-transcription ASR task in this pass, so it is not recommended as a primary path; the Android on-device `SpeechRecognizer` remains the zero-download fallback but is not a file-batch, timestamp-rich engine.

## 6. Concrete recommendation

1. Ship v1 with `litert-community/parakeet-tdt-0.6b-v3` int8 on LiteRT CPU, using its native word plus segment timestamps to align against Nemotron-3-Diarization.
2. Keep `sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8` as the fallback if the undocumented LiteRT export misbehaves on Mali. The weights are identical, so accuracy will not regress.
3. For very short clips or battery-sensitive capture, offer `litert-community/moonshine-tiny` int8 as a fast tier, accepting English-only and unverified timestamps.
4. Prove the GPU path on a real Pixel 7 Pro before depending on it. Until then, assume CPU for both ASR and diarization.

## 7. Sources

- LiteRT ASR collection: https://huggingface.co/collections/litert-community/asr
- LiteRT Google Tensor collection: https://huggingface.co/collections/litert-community/google-tensor
- LiteRT Audio collection: https://huggingface.co/collections/litert-community/audio
- Parakeet TDT v3 (base card, WER table, timestamps): https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3
- Parakeet TDT v3 (LiteRT export): https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3
- Parakeet CTC 0.6B (base card, leaderboard WER and RTFx): https://huggingface.co/nvidia/parakeet-ctc-0.6b
- Parakeet CTC 0.6B (LiteRT export): https://huggingface.co/litert-community/parakeet-ctc-0.6b
- Whisper large-v3-turbo (LiteRT, validation): https://huggingface.co/litert-community/whisper-large-v3-turbo
- Whisper large-v3, medium, base, tiny, ACFT (LiteRT): https://huggingface.co/litert-community/whisper-large-v3 , https://huggingface.co/litert-community/whisper-medium , https://huggingface.co/litert-community/whisper-base , https://huggingface.co/litert-community/whisper-tiny , https://huggingface.co/litert-community/whisper-acft
- Moonshine Tiny (LiteRT, NPU AOT builds): https://huggingface.co/litert-community/moonshine-tiny
- Qwen3-ASR-0.6B (base card, 30 languages + 22 dialects): https://huggingface.co/Qwen/Qwen3-ASR-0.6B
- Qwen3-ASR-0.6B (LiteRT export): https://huggingface.co/litert-community/Qwen3-ASR-0.6B
- Granite Speech 5.0 470M TurboCTC (LiteRT, CPU-only note, int8 parity): https://huggingface.co/litert-community/granite-speech-5.0-470m-turboctc
- Granite Speech 5.0 470M TurboCTC (base card): https://huggingface.co/ibm-granite/granite-speech-5.0-470m-turboctc
- VibeVoice ASR BitNet (LiteRT-LM): https://huggingface.co/litert-community/VibeVoice-ASR-BitNet
- VibeVoice ASR Streaming 1.5B (LiteRT-LM): https://huggingface.co/litert-community/VibeVoice-ASR-Streaming-1.5B
- Nemotron-3-Diarization (base card, 8 speakers, 10 ms resolution, segment output): https://huggingface.co/nvidia/Nemotron-3-Diarization
- Nemotron-3-Diarization (LiteRT, Android sample, GPU validation, thermals): https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT
- sherpa-onnx Parakeet TDT v3 int8 (files, RTF, Android): https://k2-fsa.github.io/sherpa/onnx/pretrained_models/offline-transducer/nemo-transducer-models.html
- sherpa-onnx model index: https://k2-fsa.github.io/sherpa/onnx/pretrained_models/index.html
- whisper.cpp (Vulkan build): https://github.com/ggml-org/whisper.cpp
- LiteRT-LM runtime: https://github.com/google-ai-edge/LiteRT-LM
- LiteRT NPU acceleration docs (Tensor AOT-only beta, API 31+, arm64-v8a): https://ai.google.dev/edge/litert/next/npu
- Android on-device SpeechRecognizer / RecognizerIntent: https://developer.android.com/reference/android/speech/RecognizerIntent
- Open ASR Leaderboard space: https://huggingface.co/spaces/hf-audio/open_asr_leaderboard
- Newer 2026 releases checked: https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b , https://huggingface.co/nvidia/canary-1b-v2 , https://huggingface.co/nvidia/canary-qwen-2.5b , https://huggingface.co/moonshine-ai/moonshine-streaming-medium , https://huggingface.co/moonshine-ai/moonshine-streaming-small
