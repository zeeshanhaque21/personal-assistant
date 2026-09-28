# bench/actions source data, licences and provenance

Every file under `bench/actions/data/` is gitignored (`/bench/*/data/` in the root
`.gitignore`). Nothing here is redistributed; scripts download from the original
hosts and record the licence below so the generated eval set can be audited.

Download everything with:

```sh
cd bench/actions
uv run --with pyarrow --with numpy python fetch_data.py        # or: python3 fetch_data.py
```

## Corpora

| Key in `fetch_data.py` | Dataset | Used for | Licence | Notes |
|---|---|---|---|---|
| `meetingbank` | [huuuyeah/meetingbank](https://huggingface.co/datasets/huuuyeah/meetingbank) | text cases (meeting transcripts + reference summaries) | CC-BY-NC-SA-4.0 | `train.json`, 88 MB. Non-commercial: bench-only, never ship. |
| `qmsum` | [pszemraj/qmsum-cleaned](https://huggingface.co/datasets/pszemraj/qmsum-cleaned) | text cases (query-focused meeting summaries) | CC-BY-4.0 (dialogue: QMSum MIT) | parquet, 29 MB. |
| `mobile_actions` | [google/mobile-actions](https://huggingface.co/datasets/google/mobile-actions) | action-phrase vocabulary used by the injector (utterance templates + slot values) | Apache-2.0 | `dataset.jsonl`, 26 MB. Same family as the Gallery skills ported by the app. |
| `slurp_audio_0/1` | [yhfang/slurp_dataset_audio_subset](https://huggingface.co/datasets/yhfang/slurp_dataset_audio_subset) | audio cases: spoken request clips spliced into meeting audio | CC-BY-4.0 | test split, 2×350 MB parquet with 16 kHz FLAC audio. |
| `slurp_text_0/1` | [qmeeus/slurp](https://huggingface.co/datasets/qmeeus/slurp) | labels (sentence, annotation, intent) joined to the audio clips by `slurp_id` | CC-BY-4.0 | test split, 2×350 MB parquet. |
| `when2call` | [nvidia/When2Call](https://huggingface.co/datasets/nvidia/When2Call) | distractor / negative mining (utterances that should *not* fire an action) | CC-BY-4.0 | `test/when2call_test_llm_judge.jsonl`, 1.8 MB. |
| `meetingbank_audio` | [huuuyeah/MeetingBank_Audio](https://huggingface.co/datasets/huuuyeah/MeetingBank_Audio) | audio beds: real meeting recordings to splice requests into | CC-BY-NC-SA-4.0 | Seattle `Seattle-mp3-1.zip`, 1.36 GB; MP3s extracted on demand to `data/raw/mp3/`. |
| `ami_annotations` | [AMI corpus annotations](https://groups.inf.ed.ac.uk/ami/corpus/) | speaker turns + recording dates for the audio beds | CC-BY-4.0 | `ami_public_manual_1.6.2.zip`. |
| `ami_audio_<meeting>` | [AMI corpus audio](https://groups.inf.ed.ac.uk/ami/corpus/) (`Mix-Headset.wav`) | audio beds for nine AMI meetings | CC-BY-4.0 | 30–170 MB per meeting. |

## Derived data

- `data/extracted/slurp_clips/*.wav` — SLURP clips decoded to 16 kHz mono PCM once,
  then cached (2 292 action clips + 2 751 distractor clips in the test split).
- `data/audio/*.wav` — generated audio cases (bed window + spliced SLURP requests).
- `data/raw/mp3/*.mp3` — MP3s extracted from the Seattle ZIP on first use.

## Pipeline

```sh
cd bench/actions

# 1. download corpora (resumable; skips files already present)
uv run --with pyarrow --with numpy python fetch_data.py

# 2. generate the eval set: 120 text + 30 audio cases -> cases.jsonl
uv run --with pyarrow python generate.py --text 120 --audio 30

# 3. independent verifier (text cases only; audio ground truth is SLURP's)
#    -> flagged.jsonl, verify_results.json, SPOT_CHECK.md
uv run --with jsonschema python verify.py --workers 16

# 4. score predictions (or the trivial baseline)
uv run --with jsonschema python score.py --empty
uv run --with jsonschema python score.py --predictions preds.jsonl \
    --anchor-date 2026-09-27 --report score_report.json
```

`generate.py` is idempotent: re-running keeps the existing cases (text by id, audio
by source bed + window) and only adds what is missing, so a second run writes the
same 150 cases and no duplicates.

## Ground truth and independence

- **Text cases** — the generator injects a request utterance and records its own
  resolution (type + arguments + ISO datetime) as ground truth. The reference
  summary key points come from the corpus's own summary (MeetingBank/QMSum).
- **Audio cases** — ground truth is the SLURP intent label resolved against the
  case's `recording_datetime`. Splice offsets do **not** shift the date anchor:
  the model is told the recording started at `recording_datetime`, and every
  spliced request is resolved against that same instant.
- **Licence caution** — MeetingBank and MeetingBank_Audio are CC-BY-NC-SA-4.0
  (non-commercial). The generated cases inherit that restriction for anything
  derived from those beds; keep `bench/actions/data/` and the audio cases
  out of shipped artifacts.

## Model routes

| Role | Route | Fallbacks |
|---|---|---|
| Generator | `wbuddy/deepseek-v4.1-flash` | — |
| Verifier | `aihubmix/mimo-v2.6-flash` | `cc/claude-sonnet-5`, `cx/gpt-6-luna` |

Base URL `https://moonscapenas.time-mora.ts.net/v1`, key from `OMNIROUTE_API_KEY`
or `OPENAI_API_KEY` (this machine sets only `OPENAI_API_KEY`/`OPENAI_BASE_URL`).

Measured route health (2026-09-27, `/chat/completions`):

| Route | Streaming | Tool calls | Verdict |
|---|---|---|---|
| `wbuddy/deepseek-v4.1-flash` | ok | ok | generator — works |
| `aihubmix/mimo-v2.6-flash` | ok | ok | verifier — works |
| `cc/claude-sonnet-5` | ok | ok | fallback — works |
| `cx/gpt-6-luna` | — | — | **HTTP 400**: not in the live model catalog for this key |
