# LLM Actions, Long Recordings, In-App Recording — Plan

Status: **confirmed 2026-09-27**.
Scope: `app/android` (`:domain`, `:core`, `:app`), `firmware/note-buddy`, `bench/actions/`.

## Goals

1. After each recording is processed, an LLM summarizes it and suggests phone actions.
2. Recordings of arbitrary length (design target 3 h, no hard app cap).
3. Transcriber and diarizer never load a whole file into memory.
4. Record conversations in the app itself, with live transcript.
5. Optional Google built-in transcribers.

## Decisions

### Actions and LLM

| # | Decision |
|---|---|
| Q1/Q16 | Autonomy tiers. **Auto (no tap):** summary, share-ready text, drafted email/SMS text stored in-app. **One tap → prefilled UI:** calendar event, Gmail compose, SMS, contact, maps, share. **One tap → silent execute:** alarm/timer (`AlarmClock` + `EXTRA_SKIP_UI`, `SET_ALARM`). No direct Provider writes, no Gmail API in v1. |
| Q2 | New `ProcessingStage.SUGGEST` in `ProcessingQueueImpl` after `READY` upsert; manual "Re-suggest" button. No WorkManager. |
| Q3/Q14 | Two backends behind one interface: on-device (default) and remote. Global setting on-device / remote / auto; per-note "re-run on remote". |
| Q4 | Actions: summarize, calendar event, Gmail draft, reminder/task, add contact, SMS draft, alarm/timer, maps, share. |
| Q5 | Port runtime wrapper, tool schema, prompts closely; rewrite UI/glue to app conventions. Per-project license check before copying. |
| Q6 | Runtime: **LiteRT-LM**. |
| Q7/Q12 | **Pinned: Gemma 4 E2B** (`gemma-4-E2B-it.litertlm`) default on-device model (user call, 2026-09-27: stop benchmarking). Native tool tokens, no template/metadata patches, Gallery's own pairing; cold load 1.08 s vs MiniCPM5 15.6 s on Note 10+ (CPU). **MiniCPM5-2B int4** stays selectable. On-device accuracy/tok/s/RSS unmeasured; the P3 eval-set run supplies them. |
| Q11 | Jev / mini-jev router (`nicolasembleton/mini-jev-minicpm5-2b-function-router-v0-choice-onnx`) deferred; add as stage-1 action picker only if P0 shows MiniCPM5 action selection too slow on SD855. |
| Q8 | Weights: adb sideload via existing `devModelDir` first; HF download later. |
| Q9 | LLM loaded per batch (drain pending notes), then unloaded. |
| Q10 | `:domain` edits approved directly; logged in `app/android/docs/CONTRACT_REQUESTS.md`. Suggestions in `suggestions.json` in the note dir. |
| Q13 | Long transcripts: map-reduce over ~10-min windows cut at speaker turns; final merge + dedupe of actions. |
| Q15/Q42 | Remote backend: OpenAI-compatible `/v1/chat/completions` with `tools`; configurable base URL / key (Keystore-backed) / model ID. Default OmniRoute over tailnet, model `llamacpp/qwen38-flash-next-iq3xxs` (local-only route). |
| Q17 | Gmail "draft" = Gmail compose intent (`setPackage("com.google.android.gm")`, chooser fallback). |
| Q18 | `READ_CONTACTS`: resolve recipient only on a unique match, post-LLM; contacts never enter the prompt. |
| Q19 | Reminder = in-app `AlarmManager` notification (port Gallery `schedule_notification`) **and** a calendar event suggestion. |
| Q25 | Surface via notification (top action as button) + note detail screen. |

### Long recordings and streaming

| # | Decision |
|---|---|
| Q20/Q32 | Device writes one WAV per note. `MAX_REC_MS` raised to 12 h. Firmware repairs stale WAV header from file size on boot; phone reader trusts file size over header. |
| Q21/Q27 | Streaming diarization: keep **OFFLINE graph**, fed chunk-by-chunk from disk, steps emitted incrementally, bounded `SpeakerCache` state. P0 spike verifies cross-call state; fallback LOW_LATENCY graph in FP32. |
| Q28 | Final ASR stays **Parakeet** windowed (15 s / 2.5 s overlap) over a streaming reader; VAD run incrementally. VibeVoice rejected. |
| Q29 | Checkpoint per window (STT words, diar runs, speaker-cache state, cursor); resume after crash/kill. |
| Q22 | Design for 3 h, no cap. Partial transcripts per window with progress. No thermal gating (user decision). |
| Q30 | STT engine setting: **Parakeet** (default) / **Google on-device `SpeechRecognizer`** file input (`EXTRA_AUDIO_SOURCE` + `EXTRA_SEGMENTED_SESSION` + word timing, API 33+, hidden below) / **ML Kit GenAI Speech Recognition Basic** (API 31+, alpha, segment-level speaker attribution). Nemotron diarizer runs in all cases. |

### In-app recording

| # | Decision |
|---|---|
| Q23 | Phone-mic in-person recording; background with screen off (microphone FGS + ongoing notification with stop/pause); pause/resume within one note. No bookmarks. |
| Q24 | `Note.deviceMac` → sealed `origin: NoteOrigin { Device(mac) \| Phone }`; phone notes flow `RECORDING → QUEUED → …`; one-time `NoteCodec` migration on read; keys `phone_<uid>`. |
| Q31/Q37 | Live transcript while recording via sherpa-onnx **streaming Zipformer** (`OnlineRecognizer`, ~128 MB, Apache-2.0) + LOW_LATENCY diarizer graph. |
| Q38 | Live output is a preview; on stop, the final pipeline (Parakeet + OFFLINE diar) replaces it. |
| Q39 | Thermal (`THERMAL_STATUS_MODERATE`+): pause live diar first, then live ASR; recording never stops. |
| Q33 | Record to WAV; optional "archive audio as Opus after processing" setting, default off. |

### Testing and evaluation

| # | Decision |
|---|---|
| Q34/Q40 | Agents may use Pixel 7 Pro **only** for the Google STT path: separate `applicationIdSuffix ".agenttest"` flavor, `adb -s <pixel-serial>`, never `pm clear`/uninstall/settings outside that package. Rules recorded in `app/android/README.md`. All other agent testing on Note 10+. |
| Q26/Q35/Q41 | Eval set in `bench/actions/`, ~150 cases: 120 text (MeetingBank / AMI / QMSum excerpts, 10 min–3 h, all 9 actions + negatives, relative dates anchored to a fixed recording date) + 30 end-to-end audio (SLURP clips spliced into MeetingBank/AMI audio). Generator `wbuddy/deepseek-v4.1-flash`; independent verifier `aihubmix/mimo-v2.6-flash`, fallback `cc/claude-sonnet-5` then `cx/gpt-6-luna`. User spot-checks 15 flagged cases. Metrics: tool-call validity, action type, argument/date accuracy, false-action rate, summary rubric. |

Source datasets: MeetingBank (CC-BY-4.0), QMSum (MIT), AMI (CC-BY-4.0), ELITR (CC-BY-NC-SA, eval-only), `google/mobile-actions` (CC-BY-4.0), SLURP (CC-BY-4.0), `nvidia/When2Call` (CC-BY-4.0), Earnings-21 / CHiME-6 (CC-BY-SA-4.0, STT/diar stress only).

## Port sources

From `google-ai-edge/gallery` (Apache-2.0; keep license header + NOTICE attribution):

- `intents/IntentHandler.kt` — `IntentAction` enum + intent dispatch (email, SMS, calendar insert, date/time, notification). Extend for contact, alarm/timer, maps, share.
- `tools/RunIntentTool.kt` — `run_intent(intent, parameters)` LiteRT-LM tool with permission callback.
- `assets/skills/*/SKILL.md` — prompt templates incl. date-grounding pattern (get date → write arithmetic → absolute ISO datetimes).
- `customtasks/mobileactions/*` — reference only for FunctionGemma fallback.

From `litert-community/Nemotron-3-Diarization-LiteRT` Android sample — streaming driver reference for `Nemotron3Diarizer` / `SpeakerCache` / `MelFrontend`.

## Contract requests (`:domain`)

- `NoteOrigin` sealed type replacing `Note.deviceMac`; `NoteStatus.RECORDING`.
- `ProcessingStage.SUGGEST`.
- `Note.summary`, `SuggestedAction` (type, arguments JSON, tier, state), `Note.suggestions`.
- Partial-progress fields for per-window transcripts.
- `SttEngineChoice` (Parakeet / GoogleOnDevice / MlKitBasic), `LlmBackendChoice` (OnDevice / Remote / Auto).
- Recorder service interface (start / pause / resume / stop, live transcript flow).

## Phases

Each phase gated by a Note 10+ benchmark (Pixel only for P4 Google path).

| Phase | Work | Gate |
|---|---|---|
| **P0 spikes** (done) | (1) OFFLINE diar graph fed incrementally: `DiarStreamSession` output identical to whole-file. (2) Model: Gemma 4 E2B pinned (see Q7/Q12); remote baseline `llamacpp/qwen38-flash-next-iq3xxs` json 10/10, intent 9/10 (rerun 9/10, 8/10); two runtime fixes required: `enableThinking=false`, MiniCPM metadata byte. Gallery Agent Skills baseline on frozen corpus `78287d58`: n=21/32, action-type F1 0.218, arg acc 0.182, dates 0/6 (bar for P3). (3) LiteRT-LM 0.17.1 packaged via `core/fetch-libs.sh`, no `.so` clash. Details: `bench/llm/RESULTS.md`, `bench/gallery/RESULTS.md`. | Done. |
| **P1 streaming** | Fix empty ASR chunks first (P0 found 4 of 23 chunks on a 5-min Kokoro clip decode to 0 words over −22 to −25 dBFS speech; 143/248 errors, WER 23.9% → 10.1% without them), plus the overlap-dedup duplication. Then windowed `WavReader`, streaming `ChunkedTranscriber` + VAD, streaming diarizer (`DiarStreamSession`, proven in P0) + incremental run tracker, per-window checkpoint/resume, header-repair, firmware `MAX_REC_MS` 12 h. | Kokoro 5-min files: no empty chunks, WER beats the P0 baseline. 1 h file: bounded RSS, resume after kill. (3 h run dropped by user.) |
| **P2 in-app recording** | `NoteOrigin`, recorder FGS (microphone), record UI + route, pause/resume, live Zipformer + LOW_LATENCY diar preview, thermal policy, Opus archive setting. | 1 h screen-off recording; live preview; final pass replaces preview. |
| **P3 LLM actions** | LLM backend interface (LiteRT-LM + OpenAI-compatible remote), SUGGEST stage with map-reduce, ported `IntentHandler`/`RunIntentTool`/skills, contact resolution, reminder notifications, notification + detail UI, settings. | Eval-set scores on device and remote. |
| **P4 Google STT** | `SpeechRecognizer` file engine (API 33+), ML Kit GenAI Basic engine, engine setting. | Pixel `.agenttest` run; Note 10+ ML Kit run. |
| **Eval** | `bench/actions/` generation + verification + spot-check, alongside P0–P3. | User spot-check done. |

## Known risks

- On-device LLM tok/s and RSS on Snapdragon 855 still unmeasured (P0 stopped by user); P3 eval run measures.
- Nemotron diarizer untested on Mali-G710 (Pixel); FP16 speaker flips reported upstream.
- ML Kit GenAI speech is alpha; `SpeechRecognizer` file input API 33+ only.
- Samsung Device Health (`com.sec.android.sdhms`) can force-stop a background app under sustained CPU load. Processing runs in a foreground service and resumes from its per-window checkpoint after any kill; no thermal gating (user decision).
- **Keyguard demotes app processes (measured in P0):** on the lock screen every app process, foreground services included, is pinned to cpuset `/abnormal` (little cores 0–3). Background processing while locked runs roughly 20× slower [INFERENCE from Kokoro STT RTF 2.57 locked vs 0.12 on the Pixel]; design progress and ETA reporting for this.
- Remote backend: a cloud model ID would send transcripts off-network; default route is local-only.
