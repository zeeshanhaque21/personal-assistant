# Desktop LLM eval: MiniCPM5-2B vs Gemma 4 (LiteRT-LM on the Mac)

Run 2026-09-27, Apple M3 Max. The same `.litertlm` files the app loads, on Google's LiteRT-LM 0.17.1 macOS arm64
runtime (C API through ctypes, CPU, 8 threads). Accuracy transfers to the phone; speed does not.

## Setup

- Prompt: the app's `run_intent` skill, pinned as `skill_pinned.md` (v2, sha256[:16] `d86db32122c2b74b`, identical to
  `app/android/core/src/main/assets/skills/run_intent/SKILL.md` at 18:49). v1 results are in `out-v1/`.
- System message sent as raw text. MiniCPM's template rejects the content-parts form that Kotlin
  `Contents.of(String)` produces (`LlmRuntime.kt`), so MiniCPM would fail every case on the phone as the app sends it
  today. Gemma accepts both forms.
- Clock pinned to 2026-09-27T10:30:30-07:00 (America/Los_Angeles) in the prompt.
- Thinking disabled for all models (`enable_thinking=false`).
- MiniCPM5-2B int4 needs two patches: the model-type byte (`minicpm5`) and the template `tojson(ensure_ascii=False)`
  repair. Gemma needs none.
- The harness runs the first pass only. The app adds two steps this eval does not: a second-pass sweep that asks for
  missed action types, and `groundDates()`, which snaps event dates onto the weekday named in the transcript. Both
  mainly help Gemma E2B (missed actions, dates), so E2B in the app does better than its row here.

Models:

| Key | File | Size |
|---|---|---|
| minicpm | `MiniCPM5-2B_int4.litertlm` (litert-community) | 1.55 GB |
| minicpm8 | `MiniCPM5-2B-Mobile-INT8-16k.litertlm` (Tdamre/MiniCPM5-2B-LiteRT-LongContext) | 2.61 GB |
| gemma | `gemma-4-E2B-it.litertlm` (litert-community) | 2.59 GB |
| gemma4b | `gemma-4-E4B-it.litertlm` (litert-community) | 3.66 GB |

## Snippets (10 cases, `bench/llm/snippets.json`, scored by `bench/llm/score.py`)

| | MiniCPM int4 | MiniCPM Mobile-INT8 | Gemma E2B | Gemma E4B |
|---|---|---|---|---|
| Valid tool call | 6/10 | 9/10 | **10/10** | 9/10 |
| Right action | 6/10 | 8/10 | **9/10** | **9/10** |
| Date/time right | 1/6 | 2/6 | **3/6** | **3/6** |
| Required fields | 8/9 | 6/9 | 8/9 | 8/9 |
| Message body | 2/4 | 3/4 | **4/4** | **4/4** |
| Title | 1/3 | 2/3 | **3/3** | **3/3** |
| No invented facts | 10/10 | 10/10 | 10/10 | 10/10 |

Remote baseline (`llamacpp/qwen38-flash-next-iq3xxs`): valid 10/10, intent 9/10.

## Gallery frozen set (32 cases, corpus `78287d58`, scored by `bench/actions/score.py`)

"Excl." drops the 32 `summarize` expectations: the app's action list has no summarize tool, so no model can emit it.

| | MiniCPM int4 | MiniCPM Mobile-INT8 | Gemma E2B | Gemma E4B |
|---|---|---|---|---|
| Action F1 (all) | 0.296 | 0.520 | 0.384 | **0.660** |
| Action F1 (excl. summarize) | 0.490 | 0.765 | 0.567 | **0.946** |
| Argument accuracy | 0.917 | 0.769 | **0.947** | 0.771 |
| Date accuracy (n dated args) | 0.143 (7) | 0.167 (12) | **0.625 (8)** | 0.412 (17) |
| Suggested an action when none was wanted | 0.077 | 0.188 | 0.387 | 0.079 |
| Calls predicted / expected | 13/68 | 32/68 | 31/68 | 38/68 |
| Expected actions missed (excl. summarize) | 24 | 10 | 17 | **1** |
| Errors | 0 | 0 | 0 | 0 |

For reference, Gallery 1.0.19's own Agent Skills (same frozen cases; see `bench/gallery/RESULTS.md`) scored date
accuracy 0.000.

## Speed on the Mac (not the phone)

Uncontended, one model at a time (v1 prompt, Gallery set):

| | MiniCPM int4 | MiniCPM Mobile-INT8 | Gemma E2B | Gemma E4B |
|---|---|---|---|---|
| Seconds per case | 16.5 | 25.6 | **5.7** | 9.5 |
| Decode tok/s | 27.9 | 17.6 | **39.5** | 24.3 |

The v2 numbers in `/tmp/desktop-eval/table.json` came from 4 workers in parallel on 16 cores and are contended; don't
compare them with the table above.

## Phone: Gemma E4B vs E2B (Note 10+, Snapdragon 855, CPU)

Same build, same 10 snippets, `run_slice.sh` with `MAX_OUTPUT=256`, taken back to back (E4B first, starting from a
cool phone). Results in `bench/llm/results/gemma4b-cpu.*` and `gemma2b-cpu-v2.*`.

| | Gemma E2B | Gemma E4B |
|---|---|---|
| Model load | **1.1 s** | 16.3 s |
| Memory after load / peak | **0.6 / 4.1 GB** | 3.1 / 8.4 GB |
| Seconds per snippet (median) | **20.5** | 34.5 |
| Prefill tok/s | **101** | 41 |
| Decode tok/s | **13.9** | 10.3 |
| Time to first token, 2.6k-token prompt | **25.0 s** | 62.4 s |
| Right action | 9/10 | 9/10 |
| Date/time right | 2/6 | **4/6** |
| Required fields | **9/9** | 8/9 |

The full SUGGEST step takes about 42 s with E2B. The prompt is mostly prefill, so E4B would take roughly 1.5-2.5x
that plus a 16 s load, about 1.5-2 minutes per note [INFERENCE, not run through SUGGEST]. It also peaks at 8.4 GB on a
12 GB phone.

**Decision: Gemma E2B stays the default.** E4B finds more actions (desktop F1 0.946 vs 0.567), but on this phone it is
too slow and too heavy for automatic runs after every note. It would suit an opt-in "better suggestions" setting,
which isn't built.

## Conclusion

- **MiniCPM5-2B is out**, in both builds. int4 often answers in prose instead of calling the tool (13 of 68 expected
  calls). Mobile-INT8-16k calls tools reliably but gets dates wrong (0.167), is the slowest, and would need the
  system-message fix in the app.
- **Gemma 4 E4B finds the most actions:** F1 0.946 against 0.567 for E2B, only 1 missed action, and rarely suggests an
  action nobody asked for (0.079 against 0.387). Its weaknesses are dates and arguments, and `groundDates()` corrects
  the dates in the app.
- **Gemma 4 E2B stays the default for now.** It's the most accurate on dates and arguments, the fastest, and 1 GB
  smaller. The app's sweep covers much of its missed-action gap. Switching to E4B depends on how long it takes on
  the Note 10+, which hasn't been measured.

## Commands

```sh
# one model, one set (resumable by case id)
/usr/bin/python3 bench/llm/desktop/litertlm_desktop.py --model gemma --set gallery --system-form text \
  --skill bench/llm/desktop/skill_pinned.md --out bench/llm/desktop/out/gemma-gallery-text.jsonl
# all models, both sets, sequentially
MODELS="minicpm gemma minicpm8 gemma4b" bash bench/llm/desktop/run_all.sh
# score everything
/usr/bin/python3 bench/llm/desktop/aggregate.py   # writes /tmp/desktop-eval/table.json
```

Two workers on the same model share one XNNPACK cache file and collide. Run at most one worker per model.
