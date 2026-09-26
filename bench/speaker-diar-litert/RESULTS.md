# Speaker Diarization LiteRT - on-phone benchmark (Pixel 7 Pro)

## Model and provenance

- Model: `litert-community/Speaker-Diarization-LiteRT`, MIT (HF card), pipeline_tag `automatic-speech-recognition`.
- Base recipe: `pyannote/speaker-diarization-3.1` (MIT).
- Card README: 9824 bytes, mentions Pixel 8a / Tensor G3 and Adreno. Verified.
- Files in the HF repo (HF JSON API, `?blobs=true`, lfs sha256 checked after download):
  - `pyannote_seg30.onnx` 5924521 bytes, sha256 `4c96c9adfae4ef83c07909cac98630c886255f8866b5807db39cf3e46572a8a2`, segmentation, MIT.
  - `wespeaker_emb_fp16.tflite` 13352192 bytes, sha256 `4853c284fdb3e39bd41f692d0bc3fd5068bf78782792d8ef02a3283c9d97554d`, embedding, weights CC-BY-4.0.
  - `README.md`, `assets/hero.png`, `samples/sample.png` (docs only).
- The prior research note was incomplete: it only named the tflite. The card's **segmentation model `pyannote_seg30.onnx` also lives in the same repo**, and both files are needed for the pipeline.
- Sample app is **not** in `google-ai-edge/litert-samples` (checked the full recursive tree for `diariz|speaker|wespeaker|pyannote|fbank`; only unrelated Qwen TTS hits). It lives in **`john-rocky/LiteRT-Models/diarization/`** (cloned `--depth 1`). The card's reference to "`Fbank.kt` in the speaker_diarization LiteRT sample" resolves to `diarization/app/src/main/java/com/diarization/Fbank.kt`.

## Full pipeline (from the card and the sample source)

Simplified pyannote 3.1, three stages plus a Kotlin host:

1. **Segmentation** - `pyannote_seg30.onnx` (PyanNet SincNet + BiLSTM, 1.5 M), onnxruntime **CPU**. Input `[1,1,160000]` (10 s @ 16 kHz mono, [-1,1]); output `[1,589,7]` log-probs over the powerset classes `{, s1, s2, s3, s1s2, s1s3, s2s3}`. No Mali GPU kernel for the BiLSTM, so CPU only.
2. **Sliding windows** - 10 s windows, 5 s hop (`Diarizer.HOP = WINDOW/2`). Powerset argmax gives per-frame binary activity for up to 3 local speakers, up to 2 concurrent (= overlapping speech is modelled locally).
3. **Embedding** - `wespeaker_emb_fp16.tflite` (WeSpeaker ResNet34, 6.6 M), LiteRT `CompiledModel`. Input `[1,500,80]` CMN'd kaldi log-mel fbank (25/10 ms hamming, 80 bins, dither 0, waveform x2^15); output `[1,256]` L2-normalized. One unit per (window, local speaker) with at least 1 s of solo speech; unit audio is concatenated solo frames, tile-padded to 80240 samples (5.015 s).
4. **Clustering + stitching** - host Kotlin: agglomerative clustering, centroid linkage, cosine distance, stop at **threshold 0.7046**. Windows own their central region (2.5 s .. 7.5 s into the window); same-speaker segments with <=0.15 s gap merged; segments <0.30 s dropped.

**Max speakers:** powerset allows up to 3 local speakers per 10 s window (2 concurrent). Global speaker count is unbounded (driven by clustering), but the model card and sample are tuned for 2-speaker conversations.

## Modify-to-benchmark (see `logs/patch.diff`)

- `Diarizer.kt`: added a `Timing` data class and `lastTiming` populated at the end of `diarize()` (`segMs`, `embMs`, `clusterMs`, `totalMs`). Constructor now takes `accelerator` and `numThreads` and forwards them to the embedder. No behaviour change.
- `SpeakerEmbedder.kt`: accepts `accelerator` and optional `numThreads` (via `CompiledModel.CpuOptions`) instead of hardcoding GPU.
- `BenchActivity.kt` (new): loads `files/bench.wav`, runs a config passed as an intent extra (`--es accel gpu|cpu`), 1 first run + 3 warm runs, writes `files/<config>.rttm` and `files/bench_<config>.txt` (logcat was unreliable under concurrent load), then exits.
- `AndroidManifest.xml`: registers `.BenchActivity`.

Build: no Gradle wrapper script in the clone, so system Gradle was used. AGP 8.7.3 rejects Gradle 8.7 (min 8.9), so **Gradle 9.1.0** (cached) was used, `JAVA_HOME` = zulu-17. `./gradlew :app:assembleDebug` is not runnable as-is.

## Results (Pixel 7 Pro, Android 17, Tensor G2, Mali-G710)

Timed under the phone lock, cool-down before each config, battery 37 %, temp 30.0 C, thermal status 0, charging, before and after both configs. Clip `bench/data/pyannote_sample.wav` (30.0 s, 16 kHz mono s16).

| config | accel | load ms | first ms | warm ms (3) | RTF | DER c0.0 | DER c0.25 | speakers | peak PSS |
|---|---|---|---|---|---|---|---|---|---|
| gpu_fp16 | GPU (LITERT_CL) | 737 | 916 | 761, 755, 772 | 0.0254 | 0.5118 | 0.4839 | 1 | 123.6 MB |
| cpu_xnnpack | CPU (XNNPACK) | 68 | 7432 | 7489, 7607, 7716 | 0.2515 | 0.5118 | 0.4839 | 1 | 120.9 MB |

Per-stage (last warm run):

| config | seg (ONNX CPU) ms | emb+fbank ms | cluster ms |
|---|---|---|---|
| gpu_fp16 | 217 | 550 | 4 |
| cpu_xnnpack | 201 | 7513 | 1 |

- `emb_ms` includes the host kaldi fbank front-end plus the embedding inference; the GPU speedup is essentially all in the embedding stage (7.5 s -> 0.55 s, about 13.6x).
- Segmentation is CPU in both configs and identical (~0.2 s), which dominates the GPU pipeline (217 of 772 ms).

### GPU delegation (verbatim logcat)

```
09-25 20:47:19.xxx  <pid> <tid> I tflite  : Replacing 108 out of 108 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0.
```

This reproduces the card's Pixel 8a claim (**108 / 108 nodes LITERT_CL, 1 partition**) exactly, on a different Tensor chip (G2 / Mali-G710) and a different runtime (LiteRT 2.1.5).

CPU config line (verbatim):

```
09-25 20:48:13.xxx  <pid> <pid> I tflite  : Replacing 34 out of 108 node(s) with delegate (TfLiteXNNPackDelegate) node, yielding 34 partitions for subgraph 0.
```

## Output RTTMs

Both configs produced identical output (RTTM `SPEAKER pyannote_sample 1 <start> <dur> <NA> <NA> speakerNNN <NA> <NA>`):

```
SPEAKER pyannote_sample 1 6.689 14.839 <NA> <NA> speaker000 <NA> <NA>
SPEAKER pyannote_sample 1 21.766 8.234 <NA> <NA> speaker000 <NA> <NA>
```

Ground truth has speakers `speaker90` and `speaker91`; the pipeline found only 1 speaker, so DER is 0.5118 (collar 0) / 0.4839 (collar 0.25) fully dominated by confusion (0.409). This is a real accuracy failure, not a timing artifact.

## Overlapping speech and speaker count

- **Overlapping speech:** handled by construction. The powerset classes include `s1s2`, `s1s3`, `s2s3`, so two concurrent local speakers are representable per window. The sample, however, paints one global grid cell with one speaker id, so overlapping regions end up attributed to a single speaker in the output RTTM. Global speaker count from clustering is not capped, but the segmentation model caps local concurrency at 2 and local distinct speakers at 3.
- **Max speakers:** 3 local per window, 2 concurrent; effectively tuned for 2-speaker conversations. No global cap.

## Problems and errors (exact)

- **`reinstall -r` wipes `files/`.** After `adb install -r`, the app's private `files/` dir held only `profileInstalled`; models and clip must be re-pushed after every install. Not a model bug.
- **Gradle/AGP mismatch.** `Minimum supported Gradle version is 8.9. Current version is 8.7.` (AGP 8.7.3 vs Gradle 8.7). Resolved with Gradle 9.1.0. No wrapper script in the repo.
- **`post {}` unresolved** in `Activity` (Kotlin compile error). Fixed with `runOnUiThread {}`.
- **logcat loss under contention.** BENCH timing lines were repeatedly rotated out of the logcat buffer while other agents benchmarked on the same phone (only `DestroyAccelerator` lines survived). Worked around by writing `files/bench_<config>.txt` and `files/<config>.rttm` and pulling those as ground truth.
- **Contention outliers.** Concurrent runs gave CPU warm runs of 53222 / 37417 ms and 8654 ms first-run, versus a stable ~7.5 s when locked. All reported numbers come from clean locked runs (temp 30.0 C, thermal 0 throughout).
- **1-speaker result** on a 2-speaker clip for both accelerators: the clustering stage merged the pair (threshold 0.7046) or the solo-unit extraction failed. Unverified which; not investigated further within the timebox.

## Verified vs unverified

- Verified: model file sizes and sha256 against the HF lfs API; pipeline stages and their runtimes from the card and source; 108/108 LITERT_CL GPU delegation on the Pixel 7 Pro; both timed configs end to end with RTTMs and DER; CPU vs GPU embedding cost.
- Unverified: the card's device-vs-PyTorch cosine 0.99997 and segmentation corr 1.0 (host-side Python reference not run); the card's Galaxy S26 and Raspberry Pi numbers (quoted, not reproduced); why clustering collapses to one speaker.
