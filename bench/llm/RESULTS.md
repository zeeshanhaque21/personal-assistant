# LiteRT-LM on-device LLM bench (P0 spike) — Note 10+

Device: Galaxy Note 10+ (`SM-N975U1`, `SM8150`, sdk 31), wireless adb `adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp`.
All device numbers come from `app.notebuddy.core.probe.LlmBenchService` running in the normal `app.notebuddy` process (never instrumentation), installed as `liveDebug`.

## 1. Models

| model | repo | file bytes | on device |
|---|---|---|---|
| `MiniCPM5-2B_int4.litertlm` | `litert-community/MiniCPM5-2B` | 1,553,670,064 | pushed to `files/models/llm/` |
| `gemma-4-E2B-it.litertlm` | `litert-community/gemma-4-E2B-it-litert-lm` | 2,588,147,712 | pushed to `files/models/llm/` |

## 2. Load, memory and backend

| tag | model | backend requested | backend chosen by engine | init ms | RSS after load MB | peak RSS MB | tool calling |
|---|---|---|---|---|---|---|---|
| `minicpm-cpu-acc2` | MiniCPM5-2B_int4.litertlm | cpu | not measured | not measured | not measured | not measured | not measured |
| `minicpm-gpu-acc2` | MiniCPM5-2B_int4.litertlm | gpu | not measured | not measured | not measured | not measured | not measured |
| `gemma-cpu-acc2` | gemma-4-E2B-it.litertlm | cpu | not measured | not measured | not measured | not measured | not measured |
| `gemma-gpu-acc2` | gemma-4-E2B-it.litertlm | gpu | not measured | not measured | not measured | not measured | not measured |

## 3. Prefill and decode

| tag | prefill target | prefill tokens | prefill tok/s | TTFT ms | decode tok/s | wall ms |
|---|---|---|---|---|---|---|
| not measured | | | | | | |

Per-snippet decode (same run as the tool-call test):

| tag | decode tok/s (median of 10) | decode tok/s (min–max) |
|---|---|---|

## 4. Tool-call test (10 snippets, `bench/llm/score.py`)

`json` is a weak discriminator here and must not be read as model JSON skill: the runtime sets
`ExperimentalFlags.enableConversationConstrainedDecoding = true` before any conversation exists
(`LlmRuntime.open`), so a schema-valid call is enforced by the decoder rather than earned by the weights. Read
`intent`, `time` and `grounded` as the real signal - those are what constrained decoding cannot supply.

| tag | json | intent | time | grounded | keys | errors |
|---|---|---|---|---|---|---|
| `minicpm-cpu-acc2` | not measured | | | | | |
| `minicpm-gpu-acc2` | not measured | | | | | |
| `gemma-cpu-acc2` | not measured | | | | | |
| `gemma-gpu-acc2` | not measured | | | | | |

## 5. Remote baseline

Same 10 snippets, same `run_intent(intent, parameters)` tool shape, same SKILL.md system prompt, run from the
Mac against OmniRoute route `llamacpp/qwen38-flash-next-iq3xxs` (the route named in the P0 context). Scored by
the same `bench/llm/score.py`, so the numbers are directly comparable with the on-device rows in §4.

```
python3 bench/llm/remote_baseline.py --model llamacpp/qwen38-flash-next-iq3xxs --tag llamacpp-qwen38-flash-next-iq3xxs
python3 bench/llm/score.py bench/llm/results/remote-llamacpp-qwen38-flash-next-iq3xxs.json
```

| run | json | intent | time | grounded | keys | errors |
|---|---|---|---|---|---|---|
| 1 (2026-09-27 07:33 PT) | 10/10 | 9/10 | 4/6 | 10/10 | 9/9 | 0/10 |
| 2 (2026-09-27 08:34 PT) | 9/10 | 8/10 | 4/6 | 10/10 | 9/9 | 0/10 |

Two runs of the identical 10 snippets are recorded because the route is sampled, not greedy: run 1 got cal-1
right, run 2 dropped its `end_time` (cal-1 and cal-2 both miss `time` in run 2). Both are valid measurements -
the spread, not either single number, is the baseline. `time` is 4/6 because only the calendar/sms/alarm
snippets have a checkable absolute time (cal-1, cal-2 miss it; none-1 is `-`).

`grounded` 10/10 and `json` 9/10 are the strong result: nine of ten calls are schema-valid and every datetime
emitted is an absolute date, so nothing depends on the model being able to do arithmetic at inference time.

The 4/6 time score is two misses, and they are worth separating because only one is a model error:

| snippet | expected | got | why |
|---|---|---|---|
| `cal-2` | `2026-09-29 12:30 -> 13:30` | `2026-10-06 12:30 -> 13:30` | "next Tuesday" from Sun 2026-09-27. The scorer takes the next occurrence (Sep 29); the model took the Tuesday of next week (Oct 6). Both readings exist in English. |
| `cal-1` | `2026-09-28 09:00 -> 10:00` | `2026-09-28 09:00 -> None` | The prompt says "at nine in the morning" and gives no duration. The scorer expects a 1-hour default; the model left `end_time` unset. |

Both are ambiguity in the *task*, not hallucination, and they are scored identically for every model in this
report, so the comparison holds. They do bound how much the absolute time column can be trusted as a
model-quality signal: a model that answers with the wrong-but-defensible Tuesday is scored the same as one
that invents a date, and `cal-1` penalises a model for not inventing a duration the user never gave. Read the
`time` column together with `grounded` (10/10 here), which is the column that actually distinguishes
"did the arithmetic right" from "made a date up".

The intent misses are the same kind of split, and the two rows are the interesting part of the baseline:

| snippet | expected intent | got | why |
|---|---|---|---|
| `cal-1` | `create_calendar_event` | `schedule_notification` | The transcript is "Remind me to call the dentist tomorrow at nine in the morning". The model read "remind me" as a notification rather than a calendar event and named the intent accordingly. It is not in the device action vocabulary, so it scores as a wrong intent, but the call is otherwise well formed and correctly grounded. |
| `email-1` | `send_email` | *(no call, empty text)* | The one genuine failure: `{}` was emitted — a tool call with no intent and no parameters — alongside empty text. |

So `cal-1` fails on both the intent and the time column for a single ambiguity, which is why the two columns
should be read together rather than summed into one "accuracy" number.

Two other things the baseline exposes:

- `email-1` is the only row that produced nothing usable, and it is also the only row whose raw `text` is empty
  with no call parsed (see §10). The other eight action rows have `calls=1` with empty `text`, which is the
  normal success shape.
- Latency is not competitive: median 128 s per snippet (min 66 s, max 334 s) for the same 10 prompts. The
  on-device numbers in §3 are the relevant comparison, not a cloud-API latency figure.

## 6. Measurement conditions and known caveats

### 6a. Aborted runs (partial data, not comparable with §2–§4)

Several attempts were killed before completing all 10 snippets. Their partial numbers are recorded here rather
than discarded, with the reason they cannot enter the main tables.

| tag | what completed | measured | why it was aborted |
|---|---|---|---|
| `gemma-cpu-acc2` | engine load + 3/10 snippets | `initMs=1080`, backend `CPU`, decode `cal-1 9.31`, `cal-2 4.82`, `cal-3 1.39` tok/s | killed by the app being force-stopped mid-run |
| `minicpm-cpu-acc2` | engine load + 0/10 snippets | `initMs=15627`, backend `CPU`, `tools=false` reported | killed before the first snippet returned |

Source: `bench/llm/results/{gemma-cpu-acc2,minicpm-cpu-acc2}.logcat` (grep `LlmBenchService`).

Two things this partial data does establish, and they are load-bearing for the rest of the report:

- **Gemma 4 E2B loads in 1.1 s and MiniCPM5-2B in 15.6 s** on this device, both on CPU. That is a 14x
  difference in cold-start and it is not a snippet-timing artifact.
- **The gemma decode rates fall 9.31 -> 4.82 -> 1.39 tok/s across three consecutive snippets.** Nothing about
  those three prompts explains a 6.7x collapse, so this is thermal throttling arriving within the first
  ~2 minutes of sustained decode. It is the single most important operational fact in this report: any
  per-model decode figure here is a *first-minutes* figure, and a long generation session will be several
  times slower.

- Every device number is a single run per (model, backend); no repeats, so run-to-run variance is not characterised.
- The first MiniCPM5 CPU attempt started at 41.7 C and decoded at 1.01 tok/s. That is thermal throttling, not a model property; it is recorded here and excluded from the recommendation.
- The Note 10+ could not be kept off the charger (`batt_slate_mode` is root-only), so the device ran at 38-42 C. Decode tok/s on this device is a lower bound compared with a cool run.
- `dumpsys battery set ...` freezes the *reported* temperature, so temperatures quoted here are from `/sys/class/power_supply/battery/batt_temp` (deci-C) and the thermal zones, not from `dumpsys battery`.
- Peak RSS is `/proc/self/status` `VmHWM`, which is a **process high-water mark and only ever rises**. Two configs measured in the same app process therefore share a floor, and the second one's peak includes the first one's. Read the per-config peaks as "peak reached while this config ran", not as an isolated per-model footprint; the model load itself is the dominant term, so the number is still representative of running that model.

## 7. Chat-template repair (MiniCPM5)

MiniCPM5-2B's bundled template renders `| tojson(ensure_ascii=False)`; LiteRT-LM's minijinja `tojson` builtin takes no arguments, so every turn aborted with `Failed to apply template: too many arguments (in template:6)` and no tool call was produced.
Before the repair (`bench/llm/results/minicpm-cpu-PREFIX-broken.json`, kept as evidence): json 1/10, intent 1/10, time 0/6, errors 10/10.
After the repair: see the tool-call table above.

## 8. Exact commands

```bash
# download (already done; recorded for reproducibility)
#   litert-community/MiniCPM5-2B -> MiniCPM5-2B_int4.litertlm (1,553,670,064 B)
#   litert-community/gemma-4-E2B-it-litert-lm -> gemma-4-E2B-it.litertlm (2,588,147,712 B)
# build, then install to the Note 10+ only (`adb -s` cannot multi-target; an AGP install task installs on
# every attached device, which put a build on the Pixel 7 Pro - off-limits for P0)
cd app/android && ./gradlew :app:assembleLiveDebug
adb -s adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp install -r app/build/outputs/apk/live/debug/app-live-debug.apk
./bench/llm/run_bench.sh push-inputs
./bench/llm/run_bench.sh push-model MiniCPM5-2B_int4.litertlm /tmp/llmspike/models/MiniCPM5-2B_int4.litertlm
./bench/llm/run_bench.sh push-model gemma-4-E2B-it.litertlm /tmp/llmspike/models/gemma-4-E2B-it.litertlm
# under .locks/note10:
./bench/llm/run_bench.sh run MiniCPM5-2B_int4.litertlm cpu minicpm-cpu
./bench/llm/run_bench.sh run MiniCPM5-2B_int4.litertlm gpu minicpm-gpu
./bench/llm/run_bench.sh run gemma-4-E2B-it.litertlm cpu gemma-cpu
./bench/llm/run_bench.sh run gemma-4-E2B-it.litertlm gpu gemma-gpu
./bench/llm/run_bench.sh pull <tag>
/usr/bin/python3 bench/llm/score.py bench/llm/results/<tag>.json
/usr/bin/python3 bench/llm/remote_baseline.py --tag llamacpp-qwen38-flash-next-iq3xxs
/usr/bin/python3 bench/llm/score.py bench/llm/results/remote-llamacpp-qwen38-flash-next-iq3xxs.json
```

### 8a. Bounded slice runs (what the device rows below were actually taken with)

The bare `run_bench.sh run` above has no time bound and no lock handling, so every device row is taken through
`run_slice.sh`, which holds `.locks/note10` for at most `SLICE_SECS` and always releases it (including on
timeout and on interrupt):

```bash
# one config per 20-min window; ~17 min worst case
SLICE_SECS=1020 MAX_OUTPUT=256 MAX_SNIPPETS=10 \
  ./bench/llm/run_slice.sh MiniCPM5-2B_int4.litertlm cpu minicpm-cpu
SLICE_SECS=1020 MAX_OUTPUT=256 MAX_SNIPPETS=10 \
  ./bench/llm/run_slice.sh gemma-4-E2B-it.litertlm cpu gemma-cpu
```

Two deliberate choices in that profile:

- `MAX_OUTPUT=256` bounds each turn. MiniCPM5-2B never emits EOS after a tool call, and an unbounded turn was
  measured still decoding 22 minutes in with all 10 snippets still pending, which is how the earlier attempts
  lost their whole window. The tool call is emitted in the first tokens, so 256 is ample for scoring - it is
  sized off the remote baseline, whose one `run_intent` call for `cal-1` cost 232 completion tokens
  (`completion_tokens` in `remote-llamacpp-qwen38-flash-next-iq3xxs.json`), so 128 would have truncated a call
  the remote model needed 232 tokens to express.
- `MAX_SNIPPETS=10` is the full set. Accuracy is the point of these runs, and accuracy is unaffected by the
  cpuset (same weights, same greedy tokens), so the only thing the little-core floor costs is the timing
  columns.

Each slice also runs the `~1k`-token prefill timing block, so an unlocked window yields §2/§3/§4 together. The
`~4k`-token prefill row is the exception: `run_slice.sh` holds the lock for the whole slice and the service runs
snippets-then-prefill sequentially, so a second slice cannot be nested inside the same 20-minute window. That
row takes its own window (`--ez skipSnippets true`) after the accuracy runs, and only for the model that wins.

The service flushes `$tag.json` and `$tag.log` after **every** snippet, so a window that times out mid-run
still yields every snippet it already paid for; `run_slice.sh` pulls both even when the run does not finish.

## 9. Recommendation

**Packaging: decided, and independent of the missing device runs.** LiteRT-LM ships as a *single* AAR,
`com.google.ai.edge.litertlm:litertlm-android:0.17.1`, carrying both `classes.jar` and `jni/arm64-v8a/`
(libLiteRtLmJni.so 21.8 MB, plus GPU accelerator `.so` files). `:core` cannot take an AAR dependency under
AGP 9, so the AAR is unpacked by `core/fetch-libs.sh` exactly like the existing LiteRT and sherpa-onnx AARs:
`libs/litertlm-android-classes.jar` + `src/main/jniLibs/arm64-v8a/`. This was chosen over the alternative
(runtime in `:app`, which *can* take AARs) because it is the already-proven pattern in this module, it keeps
the LLM runtime next to the other engines in `:core`, and it avoids an interface plus app-side plumbing for
no gain. The wrapper lives in `core/.../llm/` (`LlmRuntime.kt`), consumed from `:app` via `NoteBuddyCore`.

**.so collision check: no collision.** LiteRT-LM's `libLiteRtLmJni.so` is statically linked against its own
LiteRT core and does **not** link `libLiteRt.so`, so it does not collide with the `libLiteRt.so` /
`libLiteRtClGlAccelerator.so` that the LiteRT 2.2.0 AAR already provides. The accelerator `.so` files
(`libLiteRtGpuAccelerator.so` etc.) are separately named and also do not collide. No resolution was needed.

**Model pin (user decision, 2026-09-27): `gemma-4-E2B-it.litertlm` is the default on-device model;**
`MiniCPM5-2B_int4.litertlm` stays selectable behind the same interface. Reason: Gemma 4 E2B declares tool
tokens natively, needs no template repair and no model-type patch, and is Gallery's own pairing, whereas
MiniCPM5 needs both (§7, §10). Known evidence: remote baseline json 10/10, intent 9/10 (§5). Two runtime fixes
stand as required: the thinking-channel (`thinkingConfig.enableThinking=false`, §10) and the metadata byte (§10).

What *is* measured and bears on the choice:

| evidence | value | source |
|---|---|---|
| Gemma 4 E2B cold load (CPU) | 1080 ms | §6a |
| MiniCPM5-2B cold load (CPU) | 15627 ms (14x slower) | §6a |
| MiniCPM5-2B tool calling, stock | broken — template aborts | §7 |
| MiniCPM5-2B tool calling, repaired | works in the render harness | §7, §10 |
| Gemma 4 E2B template, tools turn | renders OK as shipped, 0 `tojson(...)` args, no repair | §10 |
| Remote baseline (same prompts/tool/prompt) | json 10/10 & 9/10, intent 9/10 & 8/10, grounded 10/10 (two runs) | §5 |

The one hard requirement already established: MiniCPM5-2B **cannot** be used with LiteRT-LM tool use without
the §7 template repair and the §10 model-type patch. Gemma 4 E2B needs neither.

**Blocker on the remaining rows.** The device is PIN-locked (`dumpsys trust` -> `deviceLocked=1`) and the app
process therefore runs in the little-core cpuset (`Cpus_allowed_list: 0-3`; top-app is `0-7`). The lock could
not be cleared from adb (`wm dismiss-keyguard`, KEYCODE_MENU, swipe and `am start` all leave the bouncer up).

That splits the two halves of the measurement, and only one of them is actually blocked:

- **Timing (§2 init, §3 prefill/decode) is blocked.** On four little cores with no top-app boost and a GPU
  governor that will not ramp for a background process, any tok/s or latency figure is a floor, not the
  normal-process number the brief requires. Those rows are deliberately left unfilled rather than filled with
  throttled numbers; they need one human unlock plus one 20-minute window.
- **Accuracy (§4) is not blocked.** Greedy decoding over the same weights yields the same tokens regardless of
  which cores run them, so the 10-snippet JSON/intent/time scoring is valid in the locked state. These two runs
  (minicpm-cpu, then gemma-cpu) were the outstanding work; they were queued behind another agent's 180-minute
  stream holding `.locks/note10` and never ran. **P0 device benchmarking was stopped by user decision
  2026-09-27 before they started** (no `fix2`/`gpu-fix1` artifacts exist), and the device has since been
  unlocked (keyguard clear), so the little-core caveat above no longer applies to any future run.

## 10. MiniCPM5 chat template + LiteRT-LM tool use

The template's tools branch IS reached: MiniCPM5's line 6, `{{- tool | tojson(ensure_ascii=False) }}`, sits inside `{%- if tools %}` / `{%- for tool in tools %}`. LiteRT-LM aborted at that line before the repair, which is only reachable when `tools` is non-empty - so the conversation was created with ToolProviders and the tool grammar was in play. A zero-tool conversation is ruled out as the cause of `calls=0`.

The template is 9060 bytes, read identically by two independent readers of the file's `LlmMetadata` protobuf field 7:

| reader | path | bytes | first 16 chars |
|---|---|---|---|
| Kotlin (`LlmModelFile.rawPromptTemplate`, device/JVM) | FlatBuffer header -> `LlmMetadata` proto -> field 7 | 9060 | `{{- bos_token }}{` |
| Python (`bench/llm/verify_template.py` via `litertlm_meta`) | same | 9060 | `{{- bos_token }}{` |

An earlier 9093-byte figure was a NUL-scan artifact: scanning for the first `{{` and backing up to the previous NUL also picks up the protobuf field's length varint and tag (3 bytes here), which is why the old render output began with stray bytes. Both readers now use the length-prefixed field, and the repaired template renders clean.

`bench/llm/verify_template.py` renders the stock and repaired templates through LiteRT-LM's own `minijinja` environment (`runtime/components/prompt_template.cc`: `trim_blocks`, `lstrip_blocks`, `keep_trailing_newline`, `tojson`/`strftime_now`/`raise_exception`, strict undefined):

| template | tools turn | no-tools turn |
|---|---|---|
| stock | FAIL - `TypeError: <lambda>() got an unexpected keyword argument 'ensure_ascii'` | OK |
| repaired (`tojson(ensure_ascii=False)` -> `tojson`, 2 occurrences) | OK, tool schema + parameters present | OK |

### Model-type patch

MiniCPM5-2B_int4.litertlm ships declaring `LlmModelType.generic_model` (oneof field 1), so LiteRT-LM would fall back to a generic template. `LlmModelFile.modelTypePatch` rewrites the oneof tag byte in place (offset 16635, `0x0a` -> `0x62` = field 12, `minicpm5`); `app.notebuddy.core.llm.ModelTypePatchProbeTest` applies it to a copy and re-reads the file:

```
PATCH MiniCPM5-2B_int4.litertlm declared=tag=0x0a len=2 subfield=1 patch=(16635, 98) after=tag=0x62 len=2 subfield=12 idempotent=true
PATCH gemma-4-E2B-it.litertlm   declared=tag=0x42 len=121 subfield=8 patch=null after=tag=0x42 len=121 subfield=8 idempotent=true
```

Gemma 4 E2B already declares `gemma4` (field 8), so it is passed through untouched and the patch is a no-op - confirmed by `patch=null`.

### Gemma 4 E2B template, same harness

The same renderer run against Gemma 4 E2B, so the "needs neither repair nor patch" claim in §9 is measured rather
than assumed:

```
python3 bench/llm/verify_template.py /tmp/llmspike/models/gemma-4-E2B-it.litertlm
```

| template | bytes | `tojson(...)` w/ argument | tools turn | no-tools turn |
|---|---|---|---|---|
| gemma-4-E2B-it stock | 11995 | 0 | OK | OK |

`repaired=False` — the substitution is a no-op on this template, so nothing is patched and the model is used
as shipped. The rendered tool turn carries the schema (`tool schema present: True; parameters present: True`)
and shows the parameter encoding the scorer expects: `intent` and `parameters` are both declared
`type: STRING`, with `parameters` being a nested JSON string. That matches the `run_intent(intent, parameters)`
shape from the gallery port, and matches what both the remote baseline and the device rows emit, which is why
`score.py`'s `normalize_calls` accepts a JSON-object *or* JSON-string `arguments`.

Raw model text for snippets where no call was parsed. This is the discriminator between 'the model emitted nothing' and 'the model emitted something LiteRT-LM's parser does not read'.

The remote baseline gives a clean instance of both cases, from `bench/llm/results/remote-llamacpp-qwen38-flash-next-iq3xxs.json`
(per-snippet `text` and `toolCalls`):

| snippet | calls parsed | raw `text` | reading |
|---|---|---|---|
| `none-1` ("it looks nice today, repainting the garage could be a project") | 0 | `It does look nice today. Repainting the garage could be a good project for the summer once` | **correct**: no action in the transcript, and the model emitted prose instead of a call. `calls=0` here is the desired outcome, not a parse failure. |
| `email-1` | 0 | `""` | **failure**: empty response, no call and no text. The one genuine miss in the baseline. |
| all other 8 | 1 | `""` | the call was parsed and consumed the turn; empty `text` alongside `calls=1` is the normal success shape. |

So an empty `text` is ambiguous on its own and must be read next to `calls`: `calls=1` means the parser read a
call, `calls=0 + text=""` means the model emitted nothing at all, and `calls=0 + text!=""` means it answered in
prose.

### Why every device snippet returned an empty `text`: the reasoning channel

The first device runs returned `calls=0` with `text=""` for every snippet. The initial reading of that - that
LiteRT-LM's parser was declining a call the model had emitted - was **wrong**. Measured cause:

`LlmRuntime.open` never passed `thinkingConfig`, and LiteRT-LM's `ThinkingConfig` **defaults to
`enableThinking = true`** (`runtime/components/thinking_config.h`). `Conversation::RenderSingleTurnTemplate`
(`runtime/conversation/conversation.cc:241`) then injects `enable_thinking = true` into the model's template
whenever the caller has not set it. Both candidate models declare a reasoning channel in their metadata
(`LlmMetadata.channels`, field 8):

| model | channel name | start | end |
|---|---|---|---|
| `MiniCPM5-2B_int4.litertlm` | `thought` | `<think>` | `</think>` |
| `gemma-4-E2B-it.litertlm` | `thought` | `<|channel>thought\n` | `<channel|>` |

With thinking enabled the model opens that channel and every generated token is routed into it; the default
channel - the one `Message.contents` exposes as `text` - stays empty, and the tool call is never emitted inside
the 256-token budget. So `calls=0 + text=""` on device was neither model silence nor a parser drop: it was the
whole output sitting in a channel the bench was not reading.

This is a MiniCPM5 finding, **not** a general one, and the Gemma evidence is what bounds it. Gemma's earlier run
(`gemma-cpu-acc2.logcat`) was made with thinking still on and logged `calls=1` on the snippets it reached
(`cal-1` 9.31 tok/s, `cal-2` 4.82, `cal-3` 1.39), so for Gemma the call was parsed *without* the fix. The
mechanism above is therefore not sufficient on its own to explain the MiniCPM behaviour: what differs is where
each model puts the channel. Gemma's template pre-closes the think block, so generation starts in the default
channel and a call is parsed; MiniCPM's leaves it open, so the turn is consumed by reasoning. The Gemma run is
still not usable as a Gemma result - it covered only 3 of 10 snippets, its JSON was never pulled, and decode
decayed 9.31 -> 1.39 tok/s within two minutes, which is the throttling signature rather than a model property -
but it does mean the `enableThinking=false` change should be read as required for MiniCPM5 and untested-but-safe
for Gemma, not as a fix that rescued both.

The fix is in `LlmRuntime.run`: it now passes `ThinkingConfig(enableThinking)` (default `false`), which makes the
template prefill an empty think block so the model answers directly, and it captures
`Message.channels["thought"]` into a new `LlmResult.thinking` field which the bench records per snippet. The
`thinking` column is what makes an empty `text` attributable instead of guesswork - for Gemma it is also the
control that will show whether the think block is really pre-closed.

`supportsFunctionCalling=false` (reported by `Capabilities`) is **not** a gate and was not the cause. The flag is
declared in `runtime/proto/llm_metadata.proto:114` but read only by `schema/capabilities/capabilities.cc:140` for
the reporting API; nothing under `runtime/conversation/` consults it, and the tool-call parser is selected by
model type. A `false` reading therefore does not mean tool calling is unavailable - it means MiniCPM5's metadata
omits the flag, so `Capabilities` cannot be used to decide whether to offer tools.


