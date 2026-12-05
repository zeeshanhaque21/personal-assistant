# On-phone benchmark protocol

Goal: pick the speech-to-text and speaker-diarization models for the Note Buddy phone app by measuring them on the real Pixel 7 Pro.

## Device

- Pixel 7 Pro (cheetah), Tensor G2 (GS201), Mali-G710 GPU, 12 GB RAM, Android 17 (SDK 37), arm64-v8a.
- adb serial: `$ANDROID_SERIAL` (wireless debugging). The address is not stored in the repo.
- An emulator (`emulator-5554`) is also attached, so every adb command must pass `-s "$ANDROID_SERIAL"`.
- `libOpenCL.so` and `libOpenCL-pixel.so` are listed in `/vendor/etc/public.libraries.txt`, so apps may load OpenCL.
  Whether LiteRT's GPU path accepts a given graph on Mali is unknown and is one of the things being measured.
- If the phone drops off `adb devices`, run `adb connect "$ANDROID_SERIAL"` once.
  If that fails, stop and report "phone disconnected"; do not loop.

## Shared test data (`bench/data/`)

- `pyannote_sample.wav`: 30.0 s, 16 kHz, mono, s16, two speakers (telephone conversation), from pyannote-audio (MIT).
  Same format as the Note Buddy device recordings.
- `pyannote_sample.rttm`: ground-truth speaker turns for that clip (speakers `speaker90`, `speaker91`).
- `ref_openai_gpt-4o-transcribe.json`: reference transcript (machine-made, not human-verified).
- `ref_groq_whisper-large-v3.json`: second machine reference; it differs from the first by 9% WER, which is the noise floor for WER on this clip.

## Layout

- Model files: `models/<name>/` (gitignored).
- Cloned sample apps and scratch source: `bench/<name>/src/` (gitignored).
- Raw logs: `bench/<name>/logs/` (gitignored).
- Results: `bench/<name>/RESULTS.md` and `bench/<name>/results.json` (committed by the orchestrator, not by subagents).

## Phone lock

Only one agent runs timed work on the phone at a time.
Installs, model pushes and builds do not need the lock.

Acquire (single foreground command, gives up after 45 minutes):

```bash
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
for i in $(seq 1 135); do mkdir bench/.phone-lock 2>/dev/null && { echo "<name> $(date +%s)" > bench/.phone-lock/owner; echo ACQUIRED; break; }; sleep 20; done
```

If it does not print `ACQUIRED`, stop and report the contents of `bench/.phone-lock/owner`.
Never delete a lock you do not own.
Hold it for at most 25 minutes, then release with `rm -rf bench/.phone-lock`, even when a run fails.

## Before every timed configuration

1. Force-stop other benchmark apps: `adb -s "$ANDROID_SERIAL" shell am force-stop <package>` for any package you installed.
2. Wait until the phone is not throttling: `dumpsys thermalservice` `Thermal Status: 0` and `VIRTUAL-SKIN` below 38.0 C.
   Do not gate on battery temperature: this phone idles at about 34 C on battery, so a 33 C gate never passed and wasted 10 minutes per configuration.
   Poll every 15 s, at most 3 minutes, in one foreground command; record the values and run anyway if it never cools.
3. Record battery level, `VIRTUAL-SKIN`, `G3D`, `BIG` temperatures, thermal status and charging state before and after, in `results.json`.

## Fail fast

- Before any timed configuration, run one smoke run and confirm it produced the real output (text or RTTM) and that the output scores sensibly.
- Every wait loop must also exit on failure signals, not only on success or timeout: check logcat for the app's error tag and for `FATAL`/`Exception` on each poll.
- If a run shows no progress and no CPU/GPU activity for 3 minutes, stop it, record the exact error, and move on.
- Never embed JSON or quoted text in an `adb shell "..."` string: the phone shell strips the quotes.
  Pipe it over stdin (`printf '%s' "$JSON" | adb shell "run-as <pkg> sh -c 'cat > files/x.json'"`) and read it back to verify.
- Push only the model variant you would ship; a larger variant needs a stated question that the shipping variant cannot answer.

## What to measure per configuration

A configuration is one model on one accelerator at one precision (for example GPU FP32, GPU FP16, CPU 4 threads).

- Model load/compile time (ms).
- First run (ms), then at least 3 warm runs (ms each), on `pyannote_sample.wav`.
- Real-time factor = warm processing time / 30.0 s audio.
- For GPU: how many nodes ran on the GPU versus fell back to CPU, quoted verbatim from logcat.
- Peak memory if easily available (`dumpsys meminfo <package>` right after a run).
- Output: transcript text with word timestamps (ASR) or an RTTM file (diarization).

## Scoring

The orchestrator scores; you may self-check with the same command:

```bash
uv run -q --with jiwer --with pyannote.metrics bench/score.py wer bench/<name>/logs/<config>.txt
uv run -q --with jiwer --with pyannote.metrics bench/score.py der bench/<name>/logs/<config>.rttm
```

RTTM lines: `SPEAKER pyannote_sample 1 <start_s> <duration_s> <NA> <NA> <label> <NA> <NA>`.

## results.json schema

```json
{
  "model": "", "source": "", "runtime": "", "runtime_version": "",
  "configs": [
    {
      "name": "gpu_fp32", "accelerator": "gpu|cpu|npu", "precision": "", "threads": null,
      "load_ms": 0, "first_run_ms": 0, "warm_runs_ms": [], "rtf": 0.0,
      "gpu_nodes": "verbatim logcat line or null", "peak_pss_mb": null,
      "output_file": "bench/<name>/logs/<config>.txt|.rttm",
      "phone_before": {"battery": 0, "temp_c": 0.0, "thermal": 0, "charging": false},
      "phone_after": {"battery": 0, "temp_c": 0.0, "thermal": 0, "charging": false},
      "status": "ok|failed", "error": null
    }
  ],
  "notes": []
}
```
