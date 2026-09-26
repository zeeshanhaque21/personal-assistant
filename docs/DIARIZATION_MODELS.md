# Speaker Diarization Models for Fully On-Device Android Use (Pixel 7 Pro)

Research date: 2026-09-25.
Target device: Google Pixel 7 Pro, Tensor G2, Mali-G710 MP7 GPU, Edge TPU, 12 GB RAM, arm64.
Use case: pocket voice-note recorder sends 16 kHz mono WAV clips (5 s to 30 min) to the phone.
The phone runs ASR and diarization locally, then merges into a speaker-labelled transcript.
Batch per file is fine; streaming is a bonus.
Every figure below cites its source, and anything I could not verify is explicitly labelled "unverified".

## TL;DR ranked recommendation

1. Top pick for Pixel 7 Pro: **litert-community/Speaker-Diarization-LiteRT** (pyannote segmentation-3.0 + WeSpeaker ResNet34, on-device Kotlin sample).
   It is the only diarization stack verified end to end on a Google Tensor phone (Pixel 8a, Tensor G3, Mali-G715-class GPU) and its speed is documented per device.
2. Most accurate: **NVIDIA Nemotron-3-Diarization** (100 M, 8 speakers) - lowest DER on AMI, DIHARD III, CALLHOME and VoxConverse of everything compared here, but the on-device LiteRT port is unverified on Mali.
3. Lightest: **sherpa-onnx pyannote-segmentation-3-0 + 3D-Speaker/WeSpeaker** (~6 MB segmentation tarball + a small embedding model, arm64 Android APK shipped).
4. Streaming: **litert-community/Nemotron-3-Diarization-LiteRT** in `low_latency` mode (1.04 s look-ahead), if and only if you accept the Mali GPU risk and validate it on the actual Pixel 7 Pro first.

The pragmatic answer for a shipping Pixel 7 Pro app is to use **Speaker-Diarization-LiteRT** as the default and treat **Nemotron-3-Diarization-LiteRT** as an upgrade to validate on real hardware.

## Ranked recommendation table

| Rank | Candidate | Why | Runtime + accelerator | Android sample | Verdict for Pixel 7 Pro |
| --- | --- | --- | --- | --- | --- |
| 1 | litert-community/Speaker-Diarization-LiteRT | Only diarization stack verified on a Google Tensor phone (Pixel 8a / Tensor G3); GPU-resident embedding, tiny models, MIT | WeSpeaker ResNet34 (6.6 M) on LiteRT CompiledModel GPU (LITERT_CL); pyannote segmentation-3.0 (1.5 M) on onnxruntime CPU | Yes (Kotlin sample, source referenced in card) | Recommended default; low risk, good speed, all pieces small |
| 2 | NVIDIA Nemotron-3-Diarization (as LiteRT port) | Best accuracy; 100 M params; up to 8 speakers; streaming and offline | LiteRT CompiledModel GPU (Adreno verified only); CPU/Metal on Mac | Yes (Kotlin sample app in repo) | Best quality but Mali untested; 400 MB of fp16 graphs; validate before committing |
| 3 | sherpa-onnx pyannote 3.0 + 3D-Speaker/WeSpeaker/NeMo TitaNet | Mature, ships an Android diarization APK; multiple embedding choices; offline | onnxruntime (CPU by default; no GPU delegate documented for diarization) | Yes (Android APKs in docs) | Safe fallback, fully offline, but slower and lower accuracy than Nemotron |
| 4 | pyannote community-1 (or 3.1) via ONNX mobile ports | SOTA open pipeline; also the basis of the LiteRT port | PyTorch (server) or ONNX (mobile, CPU) | No official Android sample (only LiteRT community port) | Use only through the LiteRT port; raw ONNX-BiLSTM segmentation has no mobile-GPU kernel |
| 5 | DiariZen (WavLM-based) | Strong DER, but non-commercial license | PyTorch only | No | Rejected for a product: CC BY-NC 4.0 weights |
| 6 | VibeVoice-ASR / Qwen3-ASR | ASR with possible built-in diarization | LiteRT-LM, LM on GPU but audio encoder on CPU | No dedicated diarization sample | Cannot confirm diarization output; needs verification |

## Full comparison table

DER numbers are only comparable within the same reference-label protocol.
Nemotron and the pyannote table use different labels and collars, so do not rank them against each other without re-scoring.

| Model | Params | Android artifact size | Runtime + accelerator | Max speakers | Reported DER (source) | Phone speed (source) | Streaming / offline | Overlap handling | License | Android sample | Gotchas |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| **Nemotron-3-Diarization** (upstream) | 100 M | n/a (server NeMo) | PyTorch / NeMo | 8 | AMI Test MHM 9.25 (30.4 s latency), 9.48 (1.04 s); DIHARD III full 12.73 (30.4 s), 13.18 (1.04 s); DIHARD III 5-9 spk 27.58 (30.4 s); CALLHOME part2 2spk 6.65, 3spk 11.25, 4spk 13.35 (upstream card) | n/a | Both (streaming + offline) | Trained "include overlapping speech"; DIHARD eval includes overlap (upstream card) | openmdw-1.1 | No (server) | n/a |
| **Nemotron-3-Diarization-LiteRT** | 100 M | 198.7 MB low_latency encoder + 198.7 MB offline encoder + 2.1 MB frontend (+ KB assets) | LiteRT CompiledModel GPU (LITERT_CL); two graphs + host streaming state | 8 | Not re-measured in LiteRT card; defers to upstream ("DER was not measured here") | Galaxy S26 (Adreno): 171 ms per 0.72 s step, real-time streaming; Mac CPU and Mac Metal tested. Mali untested (card limitations) | Both (`low_latency` 1.04 s and `offline`); 0.64 s and 0.32 s modes not exported | Inherits Sortformer overlap modelling; FP16 changes segment boundaries | openmdw-1.1 | Yes (Kotlin app in repo) | Untested on Mali/Tensor; 400 MB fp16; FP16 drifts vs reference; no upstream very/ultra-low-latency modes |
| **diar_streaming_sortformer_4spk-v2.1** | unverified (not stated on card) | n/a | NeMo / PyTorch | 4 | AMI Test MHM 15.81 (30.4 s), 16.36 (1.04 s), 17.77 (0.32 s); DIHARD III full 19.09 (30.4 s), 19.60 (1.04 s); DIHARD III 1-4 spk 13.98 (30.4 s); CALLHOME part2 2spk 6.65 (sortformer card + Nemotron baseline table) | n/a | Both | Includes overlap; DIHARD eval includes overlap | NVIDIA Open Model License | No | 4-speaker cap; weaker than Nemotron-3 |
| **diar_streaming_sortformer_4spk-v2** | unverified | n/a | NeMo / PyTorch | 4 | Not fetched (card only shows license/datasets header in this pass) | n/a | Both | unverified | CC-BY-4.0 (per v2 card front-matter) | No | Superseded by v2.1 and Nemotron-3 |
| **litert-community/Speaker-Diarization-LiteRT** (pyannote 3.1 recipe) | WeSpeaker ResNet34 6.6 M + pyannote segmentation-3.0 1.5 M | embedding fp16 13.4 MB + pyannote_seg30.onnx (size unverified); segmentation tarball for sherpa is 6 MB | WeSpeaker on LiteRT CompiledModel GPU (LITERT_CL, 108/108 nodes, 1 partition); pyannote segmentation on onnxruntime CPU | Local <= 3 per window (powerset), unlimited global via clustering | No DER published in the card (unverified for this port) | Pixel 8a (Tensor G3): embedding ~1.2 ms/window via LITERT_CL; 21.5 ms via classic TfLiteGpuDelegateV2 (floor). Snapdragon S26 GPU 6.05 ms, NPU 1.99 ms | Offline (sliding 10 s windows + global clustering) | Powerset classes include <= 2 concurrent local speakers | MIT (code + pipeline); WeSpeaker weights CC-BY-4.0 | Kotlin sample referenced (`speaker_diarization` LiteRT sample) | XNNPACK declines the fp16 embedding graph, so no CPU GPU-free path; segmentation stays CPU-only by design |
| **sherpa-onnx diarization** (pyannote-seg + 3D-Speaker / WeSpeaker / NeMo TitaNet) | embedding variants differ (unverified) | segmentation tarball 6 MB; embedding models separate (size unverified) | onnxruntime, arm64 Android supported; CPU (no documented GPU diarization delegate) | Clustering-based, many | No canonical DER table published on the docs page (unverified) | No phone benchmark published (unverified) | Offline (segmentation + embedding + clustering) | Powerset segmentation; no explicit overlap DER published | Apache-2.0 (sherpa-onnx), model licenses vary | Yes (APKs listed in docs) | Speed on Tensor not published; CPU-only path; selection of embedding model matters |
| **pyannote community-1** | unverified (not stated) | n/a (gated model) | PyTorch 4.x pipeline | Many | AMI IHM 17.0, AMI SDM 19.9, AISHELL-4 11.7, AliMeeting ch1 20.3, VoxConverse v0.3 11.2, DIHARD3 and CALLHOME present in table (pyannote README benchmark, 2025-09) | Server only; "31 s per hour of audio" AMI IHM (pyannote README) | Offline | Powerset; overlap-aware | MIT (pipeline) | No official Android sample | Model card is gated (401 without accepting user conditions); heavy for mobile |
| **pyannote 3.1 (legacy)** | unverified | n/a | PyTorch | Many | AMI IHM 18.8, AMI SDM 22.7, VoxConverse v0.3 11.2, AISHELL-4 12.2 (pyannote README benchmark, 2025-09) | Server only | Offline | Powerset; overlap-aware | MIT | No | Superseded by community-1 |
| **DiariZen-Large-s80-v2** | WavLM-based (pruned; exact count unverified) | n/a | PyTorch only | Many | AMI-SDM 13.9, AISHELL-4 10.1, AliMeeting far 10.8, NOTSOFAR-1 16.7, DIHARD3 full 14.5, RAMC 11.0, VoxConverse 9.1 (DiariZen README) | No phone benchmark | Offline | End-to-end WavLM, overlap-capable (unverified detail) | **Weights CC BY-NC 4.0 (non-commercial)**; code MIT | No | Non-commercial only; no mobile runtime |
| **VibeVoice-ASR-BitNet (LiteRT-LM)** | unverified | LiteRT-LM bundle (size unverified) | LiteRT-LM; **audio encoder must run on CPU**, LM may use GPU | n/a | n/a (ASR model) | Galaxy S26 GPU: decode 36.1 tok/s, prefill 653 tok/s, TTFT 430 ms (edge-compat card) | Streaming-capable LM | ASR-side only; diarization output not confirmed | Apache-2.0 / MIT (card shows mit) | No diarization sample | Cannot confirm that it emits speaker labels; would need a probe |
| **Qwen3-ASR-0.6B (LiteRT)** | 0.6 B | unverified | LiteRT | n/a | n/a | Unverified on Pixel | Both | ASR-side only | unverified | No diarization sample | Base model of VibeVoice-ASR-BitNet; diarization not documented |

## Critical assessment of Nemotron-3-Diarization-LiteRT on the Pixel 7 Pro

### Will it run on the Mali GPU via the LiteRT GPU delegate?

**Direct answer: unproven, and the current evidence points to genuine risk rather than a clean yes.**

- The model card's own Limitations section states: "Measured on the Galaxy S26 GPU (Adreno), Mac CPU and Mac GPU (Metal); other phones and GPUs are untested." (source: litert-community/Nemotron-3-Diarization-LiteRT card, Limitations).
- The only GPU verified is an Adreno GPU on a Snapdragon Galaxy S26.
- The Pixel 7 Pro ships a **Mali-G710 MP7**, a different GPU vendor with a different driver. Nothing in the repo certifies it.
- LiteRT's CompiledModel `LITERT_CL` path (the one this model uses) is not the same as the classic TFLite GPU delegate. The classic-delegate op-support list published by Google (ADD, CONV_2D, DEPTHWISE_CONV_2D, LSTM v2, etc. in 16-bit and 32-bit float) is the Interpreter-API surface, and Google's Android GPU page makes **no mention of Mali at all** (source: ai.google.dev/edge/litert/performance/gpu and /android/gpu).
- LiteRT's own repository is actively hardening exactly this area: open PRs `Check mldrift_compatibility in RegisterGpuAccelerator on Android` (#10268, #10267) and `Add IsMlDriftGpuSupportedOnThisDevice helper in mldrift_compatibility` (#10251) show that the ML Drift GPU accelerator (the CompiledModel GPU backend) has per-device compatibility gating under development (source: GitHub google-ai-edge/LiteRT issue titles, fetched 2026-09-25).
- The Hugging Face discussions tab for this repo is **empty** (`{"count":0}`), so there are no user reports of Mali or Pixel success or failure to lean on either way.

### Would it fall back to CPU, and how fast would that be?

- LiteRT CompiledModel selects an accelerator automatically; if the ML Drift GPU path is deemed incompatible on the device it will fall back. The LiteRT docs warn that when part of a graph is unsupported, split CPU/GPU execution "often results in slower performance than when the whole network is run on the CPU alone" (source: ai.google.dev/edge/litert/performance/gpu).
- On **Mac CPU** the reference implementation matched the transformer model exactly (max |dlogit| 6.9e-5, 0/78,072 flips, 37/37 identical segments) - so CPU fallback is correct, just not obviously fast enough for a 30-minute file in real time.
- No Pixel-class CPU timing is published. On a Raspberry Pi 5 the smaller WeSpeaker embedding (13.4 MB fp16) alone took **186 ms per window** on CPU with XNNPACK 4 threads (source: Speaker-Diarization-LiteRT card, Raspberry Pi 5 section), which shows how a heavy fp16 graph behaves on an ARM CPU when XNNPACK cannot delegate. The 198.7 MB Nemotron encoder is far heavier than that embedding.
- The critical trap: **XNNPACK declines these fp16 graphs.** The Speaker-Diarization-LiteRT card reports XNNPACK "failed to delegate DEPTHWISE_CONV_2D" and then failed to allocate tensors, so disabling XNNPACK falls back to reference kernels that are "about 20x slower than the GPU." If the Nemotron fp16 graphs hit the same XNNPACK limitation on Mali, a CPU fallback could be very slow.

### How fast is it where it is verified?

- Galaxy S26 (Adreno GPU): 171 ms of compute per 0.72 s streaming step, i.e. real-time with ~4x headroom; the whole network runs as one GPU partition (2,915 of 2,915 nodes) (source: card header).
- 27.2 s per step in offline mode (whole-file batching); for a 30-minute file the offline path is chunked by design and its wall-clock on device is not published.
- Caveat from the Limitations section: "Continuous back-to-back streaming heats the S26 GPU until its clock is capped" - sustained live streaming will thermally throttle even a flagship.

### Accuracy caveats specific to the port

- FP16 changes results: "FP16 GPU precision changes which frames the speaker cache keeps and moves segment boundaries." On the 97.6 s clip, FP16 produced 149 flips and 44 segments instead of the reference 37. FP32 matched the reference exactly (source: card, Validation and Limitations).
- Only two clips (97.6 s and 21.5 s) were checked against transformers, and **DER was not measured on the LiteRT port** - it inherits the upstream card's DER, which was measured in NeMo, not in the exported graphs.
- The upstream `very_low_latency` (0.64 s) and `ultra_low_latency` (0.32 s) modes are not exported.

### Bottom line

Nemotron-3-Diarization-LiteRT is the most accurate option on paper, but on a Pixel 7 Pro it is a **validate-first** candidate, not a drop-in. The honest plan is: build the Kotlin sample, run it on the actual Mali-G710 device, and confirm (a) whether ML Drift accepts the graph on Mali, (b) the achieved per-step latency, and (c) whether sustained use throttles. If any of those fails, ship Speaker-Diarization-LiteRT instead.

## Recommended word-to-speaker alignment method

Given ASR word timestamps and a diarization timeline, align each word to a speaker with a max-overlap assignment at fixed frame resolution.

1. Pick a frame grid of **80 ms** (this matches diarization step granularity; Nemotron emits one decision per 10 ms frame and the LiteRT card notes the encoder frame is 80 ms, so 80 ms is a safe common denominator). Use 10 ms if you want the finest available timeline.
2. Convert the diarization output into a per-frame speaker matrix `A[frame][speaker]` of activity probabilities or hard labels: Nemotron gives a `[T, 8]` float tensor of per-speaker activity probabilities in [0, 1] at configurable strides (default 10 ms) (source: upstream model card Output section); the pyannote powerset gives per-frame class log-probs to argmax into `{empty, s1, s2, s3, s1s2, s1s3, s2s3}` (source: Speaker-Diarization-LiteRT card I/O).
3. For each ASR word with interval `[w_start, w_end]`, take the frames covering that interval and compute the **total activity per speaker** over those frames (sum of probabilities, or count of frames labelled that speaker). Assign the word to `argmax_speaker(overlap)`.
4. Tie-break and edge rules:
   - If the max overlap is below a floor (e.g. fewer than one full 80 ms frame of any speaker), fall back to the nearest diarization segment and inherit its speaker, or mark the word "unknown speaker."
   - On overlapping speech, assign the word to the speaker with the higher summed probability; optionally keep a secondary speaker for display as overlap.
   - Snap word boundaries outward to frame edges before summing so short words (e.g. 120 ms) still cover at least one frame; without snapping a 3-frame-grid mismatch can mislabel fast exchanges.
5. Merge per-file: diarization speaker indices are only consistent within one file. The LiteRT/upstream models order channels by first-arrival time, so speaker numbering is stable within a clip but not across clips; relabel globally afterwards with speaker embeddings and clustering if you need cross-file identity.

Why 80 ms: it is the encoder frame for both LiteRT stacks and it is coarse enough that word-level (typically 100 to 400 ms) boundaries are not dominated by frame jitter, while still resolving turn-taking in normal conversation.

## Sources

- litert-community/Nemotron-3-Diarization-LiteRT: https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT
- nvidia/Nemotron-3-Diarization: https://huggingface.co/nvidia/Nemotron-3-Diarization
- NVIDIA Nemotron diarization blog: https://huggingface.co/blog/nvidia/nemotron-diarization
- nvidia/diar_streaming_sortformer_4spk-v2.1: https://huggingface.co/nvidia/diar_streaming_sortformer_4spk-v2.1
- nvidia/diar_streaming_sortformer_4spk-v2: https://huggingface.co/nvidia/diar_streaming_sortformer_4spk-v2
- litert-community/Speaker-Diarization-LiteRT: https://huggingface.co/litert-community/Speaker-Diarization-LiteRT
- pyannote.audio README (benchmark table, 2025-09): https://raw.githubusercontent.com/pyannote/pyannote-audio/develop/README.md
- pyannote/speaker-diarization-community-1: https://huggingface.co/pyannote/speaker-diarization-community-1
- pyannote/speaker-diarization-3.1: https://huggingface.co/pyannote/speaker-diarization-3.1
- pyannote/segmentation-3.0: https://huggingface.co/pyannote/segmentation-3.0
- pyannote/wespeaker-voxceleb-resnet34-LM: https://huggingface.co/pyannote/wespeaker-voxceleb-resnet34-LM
- DiariZen README (benchmark + license): https://raw.githubusercontent.com/BUTSpeechFIT/DiariZen/main/README.md
- sherpa-onnx README (platforms): https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/master/README.md
- sherpa-onnx speaker diarization docs: https://k2-fsa.github.io/sherpa/onnx/speaker-diarization/index.html
- sherpa-onnx speaker-segmentation-models release: https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-segmentation-models
- sherpa-onnx speaker-recognition-models release: https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models
- LiteRT GPU delegates (op support + split-execution warning): https://ai.google.dev/edge/litert/performance/gpu
- LiteRT Android GPU guide: https://ai.google.dev/edge/litert/android/gpu
- LiteRT repository (ML Drift compatibility PRs): https://github.com/google-ai-edge/LiteRT/issues
- litert-community/VibeVoice-ASR-BitNet: https://huggingface.co/litert-community/VibeVoice-ASR-BitNet
- litert-community/Qwen3-ASR-0.6B: https://huggingface.co/litert-community/Qwen3-ASR-0.6B
- litert-community/parakeet-tdt-0.6b-v3: https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3

## Open items to verify on real hardware (unverified today)

- Whether LiteRT ML Drift registers the Nemotron fp16 encoder as GPU-compatible on Mali-G710 (Pixel 7 Pro).
- The actual wall-clock time of the Nemotron offline mode on a 30-minute file on Pixel-class hardware.
- Whether the Nemotron fp16 graphs trip the same XNNPACK delegation failure seen on the WeSpeaker fp16 graph, and the resulting CPU-fallback speed.
- Whether any LiteRT ASR candidate (VibeVoice-ASR-BitNet, Qwen3-ASR) emits speaker labels natively, which would remove the need for a separate diarization model.
- Published DER for the LiteRT Speaker-Diarization-LiteRT port and for sherpa-onnx on any standard set (neither publishes one).
