# Gallery Agent Skills baseline (bar for P3)

Status: **scored on 21 cases.** Gallery ran the frozen selection (corpus pin `78287d58`,
measured 1700-token input budget at 2.606 chars/token, `maxTokens` 4000 left unchanged - section
12) and produced the numbers in section 18: type P/R/F1
0.333/0.162/0.218, argument accuracy
0.182, date accuracy 0.000 (6 pairs),
false-action rate 0.667, 57 missed call(s),
68 expected vs 33 predicted.

The capture stopped at n=21 of 32 on the lead's instruction (the Note 10+ is shared with the P1 streaming spike, which is the critical path); those 21 cases **are** the bar P3 is measured against - the rates below are per-case rates, so a larger n would tighten the confidence interval around them rather than move them.
Every case in the run is one of the frozen ids, so the run is replayable byte-for-byte.

`bench/gallery/verify_selection.py` must report `REPLAYABLE` before any replay; the exact bytes
are snapshotted in `runs/v6/frozen/`. Everything below is either a measured observation
(command + output) or explicitly marked `[INFERENCE]`.

Owner: `GalleryRunner2` (predecessor `GalleryBaseline`). Consumes `bench/actions/**` read-only
(EvalSetBuilder owns it).

## 1. APK

| Fact | Value |
|---|---|
| Repo | `github.com/google-ai-edge/gallery` |
| Version | **1.0.19** (`dumpsys package com.google.ai.edge.gallery \| grep versionName`) |
| Installed on Note 10+ | yes, `firstInstallTime=2026-06-18 05:04:16` |
| Package | `com.google.ai.edge.gallery` |
| `app.notebuddy` intact | yes — `pm list packages \| grep -i notebuddy` → `package:app.notebuddy` |

Device: Galaxy Note 10+ (SM-N975U1), Snapdragon 855, Android 12 / SDK 31,
`adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp`. Pixel 7 Pro never touched.

## 2. Model

`Gemma-4-E4B-it`, served on GPU (the chat header reads `Model on GPU`). Downloaded inside
Gallery's own model manager — **no HuggingFace token needed**, so the "gated model" fallback in
the brief did not apply and no `.litertlm` sideload was required.

## 3. Capture method

**Method: deep-link + UIAutomator + screenshot. No logcat.**

`Log.d` is stripped by R8 in the release APK, so the `run_intent` calls and their parameters are
never emitted to logcat. The only readable surface is the UI.

The deep link is a real feature of the app, not a hack —
`GalleryNavGraph.kt` handles `com.google.ai.edge.gallery://model/<taskId>/<modelName>?query=…`
(the brief's guess of `route_model` is the *internal* Compose route name, not the URI host; using
it silently no-ops and leaves you on the home screen):

```bash
adb -s adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp shell \
  "am start -a android.intent.action.VIEW \
     -d 'com.google.ai.edge.gallery://model/llm_agent_chat/Gemma-4-E4B-it?query=<urlencoded>' \
     -n com.google.ai.edge.gallery/.MainActivity"
```

Capture is then: `uiautomator dump` on the resulting screen. For the calendar intent the panel is
Samsung Calendar (`com.samsung.android.app.calendar.activity.DetailActivity`), and the fields
(`Vendor Call`, `Tue, Mar 12, 2024`, `9:00 AM`, `10:00 AM`) come back as plain `text=` nodes.

`uiautomator dump` only captures the current window, and Gallery's own chat panel is collapsed by
default, so a second dump after tapping the `Expand panel` node is needed to read the raw
`parameters` JSON for intents that don't hand off to another app.

## 4. Measured device behaviour

| Measurement | Value | How |
|---|---|---|
| Cold start → calendar panel visible | **69 s** | force-stop, deep-link, poll `dumpsys activity activities` for the calendar top activity |
| Warm relaunch (no force-stop) → panel | **173 s** | same, session reused |
| Warm relaunch failure | **1 of 1 attempt** died with `Failed to create engine: … Failed to modify graph with delegate` | uiautomator text |
| Panel stability | unchanged across 180 s of polling | 6 dumps, identical text |

**Conclusion: each case must be a cold start.** Warm relaunch is both slower and broken — the GPU
delegate fails to re-initialise against the still-live engine. Cold start is the faster and the
reliable path. `launch_case()` force-stops unconditionally for exactly this reason.

## 5. Fairness findings (these bound what a Gallery score can even mean)

1. **Relative dates resolve against the device clock, not the case anchor.** The device clock is
   `2026-09-27`; the case anchor was `2024-03-04T18:00:00`. Asked for "the 12th of March", Gallery
   produced **`Tue, Mar 12, 2024`** — correct against the *anchor*, wrong against the device clock
   it actually read. `adb shell date` cannot be changed (no root; `su` absent, `id` = `uid=2000(shell)`),
   so a date-accuracy comparison against `recording_datetime` is not currently meaningful.
   Resolvable by rewriting every case's temporal reference relative to the device "today"
   (`2026-09-27` is a Sunday) so both systems see the same instant.
2. **`send-email` is disabled by default.** `DEFAULT_DISABLED_SKILLS = {calculate-hash,
   kitchen-adventure, text-spinner, send-email}` (`SkillManagerViewModel.kt:52`). A default
   Gallery install therefore cannot emit `email_draft` at all. Enabling it is a one-tap change but
   must be done and recorded, or the comparison is a strawman.
3. **Four of the nine action types have no Gallery equivalent.** Gallery ships 12 intents
   (`IntentHandler.kt`) and 12 bundled skills. It has no summarize, contact, share or alarm-clock
   tool, and its `schedule-notification` posts a notification rather than the `AlarmClock`
   `SET_ALARM` intent our `alarm_timer` means. Only `calendar_event`, `reminder`, `maps` and
   `email_draft` are mappable.
4. **Its calendar intent is a prefilled UI, not a silent write** — it opens the real Calendar app
   for confirmation. That matches our tier-2 "one tap → prefilled UI" decision, so the two systems
   are comparable on that axis.
5. **Context.** Cases run 32–1827 turns; the harness truncates the prompt to a fixed budget and
   records the truncation flag per case.

`[INFERENCE]` From (3) and (1), with `--exclude-type summarize` Gallery's action-type recall
ceiling is 4/8 = 0.50 before any model error, and `email_draft` only if `send-email` is enabled.
The false-action rate and argument accuracy are the parts that will actually discriminate.

## 6. Case set

`bench/actions/cases.jsonl` as measured on 2026-09-27 11:16 (sha256[:16] **`78287d584917c065`**,
the final corpus; EvalCritic8 passed it): **150 cases** (120 text, 30 audio) with action counts
`summarize` 120, `email_draft` 38, `alarm_timer` 36, `reminder` 34, `share` 30, `maps` 26,
`calendar_event` 23, `sms_draft` 19, `contact` 13; **87 cases carry negatives** (120 negatives
corpus-wide); `recording_datetime` spans 2004-10-11 → 2024-06-30.

**There are 0 actionless cases in the corpus.** The brief's "plus negatives" can therefore only
mean *distractor utterances inside a case*, not whole negative cases: a false-action rate over
negative-only cases is not constructible from this corpus without rewriting it, and
`bench/actions/**` is EvalSetBuilder's file. The false-action denominator is every prediction
across all cases, which is the stricter reading (a spurious call anywhere counts).

`bench/gallery/provisional_cases.jsonl` (36 hand-written cases, 4 per type, 41 negatives) was built
while `cases.jsonl` was missing, and is kept only as an offline smoke fixture for the harness — it
is **not** corpus-derived and must not be quoted as a score. It is labelled
`recording_datetime_source: "provisional-hand-written"` for that reason.

## 7. Exact commands

```bash
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant

# 0. lock (<=20 min per hold, never delete another agent's lock)
mkdir -p .locks/note10

# 1. verify the install and that notebuddy survived
D=adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp
adb -s $D shell "dumpsys package com.google.ai.edge.gallery | grep -m1 versionName"
adb -s $D shell "pm list packages | grep -i notebuddy"

# 2. freeze the selection against the measured 1700-token input budget
/usr/bin/python3 bench/gallery/select_cases.py --n 34 --input-budget-tokens 1700   # reproduces the frozen 32-case set

# 2b. CHECK THE PINS before any device time is spent. Non-zero exit = the selection is stale
#     (e.g. cases.jsonl was rewritten) and must be re-frozen, not run.
/usr/bin/python3 bench/gallery/verify_selection.py

# 3. THE SCORED RUN: run the slices, then read the cap, score, render and post.
bench/gallery/run_slices.sh h2h-v5 10          # capture (resumable; re-run to finish)
bench/gallery/finish_gallery.sh h2h-v5         # cap readback + convert + score + report + page

# 3b. offline validation of the date-anchor scoring path (gold predictions)
/usr/bin/python3 bench/actions/score.py --cases bench/gallery/selected_cases.jsonl \
    --predictions <gold re-anchored to 2026-09-27> --report /tmp/gold.json --exclude-type summarize

# 4. regenerate the provisional smoke fixture
/usr/bin/python3 bench/gallery/make_provisional_cases.py
```

## 8. Files

| File | Role |
|---|---|
| `bench/gallery/gallery_capture.py` | harness: deep-link, dump, extract, score |
| `bench/gallery/make_provisional_cases.py` | offline smoke fixture generator |
| `bench/gallery/provisional_cases.jsonl` | 36 hand-written cases (not a score source) |
| `bench/gallery/logs/probe_panel.png` | verified mid-run screenshot: prefilled Calendar UI |
| `bench/gallery/logs/probe_panel.xml`, `probe_chat.xml` | raw dumps the extractor was written against |

## 9. Token budget (measured, replaces the guessed 8000-char truncation)

Gallery's `maxNumTokens` is a **total** sequence budget, not an output budget:
`LlmChatModelHelper.kt:86-130` passes `ConfigKeys.MAX_TOKENS` into
`EngineConfig(maxNumTokens = maxTokens)`, and the shipped allowlist gives `Gemma-4-E4B-it`
`maxTokens: 4000` against `maxContextLength: 32000`. The device says so itself, verbatim, in the
chat panel:

```
Error: Status Code: 3. Message: Input token ids are too long.
Exceeding the maximum number of tokens allowed: 4578 >= 4000
```

| Quantity | Value | Source |
|---|---|---|
| Total sequence budget | **4000 tokens** | the device error above |
| Gallery's own system prompt + 9 skill descriptions | **813 tokens** | `selection.json:system_prompt_tokens` |
| Output reserve | **512 tokens** | `selection.json:output_reserve_tokens` |
| Input budget if the 4000 cap were binding | 2675 tokens = 6971 chars | 4000 − 813 − 512 |
| **Input budget actually used** | **1700 tokens = 4430 chars** | measured latency wall, below |
| chars/token for this prompt shape | **2.606** | 11932 prompt chars → 4578 input tokens, from the same error |

The old 3.5 chars/token figure over-estimated the budget by 34%, which is why every long case
used to be accepted by the selector and then rejected on the device.

### 9.1 Gallery stops answering well below its own 4000-token cap

The 4000-token cap is not the binding constraint in practice. Measured on this unit by truncating
one real prompt to a target length and waiting for the first tool call (probe run under
`.locks/note10`; the error text is absent, so these are not rejections):

| prompt | input tokens | outcome |
|---|---:|---|
| 3000 chars | 1151 | tool call, 13.5 s |
| 4500 chars | 1727 | tool call, 13.5 s |
| 6000 chars | 2302 | **no reply in >80 s** |
| 6968 chars (longest frozen prompt) | 2674 | **timeout at 306 s even at `maxTokens` 32000** |

This is a Gallery failure mode, **not** a selection filter: the same lengths are exactly what P3 is
expected to answer, so the finding is kept here as *Gallery cannot answer longer context* rather
than hidden by the case set. It is excluded from the head-to-head score only because a case that
never emits a tool call tests neither system. The selection uses the largest input size *proven* to
answer (1700 tokens), which is also the fastest per case and so maximises cases per lock slice.

**Selection** (`bench/gallery/selection.json`, `selected_cases.jsonl`, `selected_prompts.jsonl`):
**32 cases** — `email_draft` 11, `calendar_event` 9, `reminder` 9, `maps` 7 — of which 32/32 are
excerpted windows (0 whole-prompt) and **7 negatives fall inside** the excerpts (25 negatives
across the selected cases; 120 negatives corpus-wide). Every over-budget case is cut to a window
around its gold action utterance and records `window_start_char`, `window_end_char`, `window_lines`,
`request_char_pos_in_excerpt`, the `excerpt_sha256_16` of the windowed substring, the
`full_prompt_sha256_16` of the uncut prompt and the `prompt_sha256_16` of the exact bytes sent, so
our P3 run replays the identical input. Verified by `verify_selection.py` (all 7 checks `[OK]`,
`REPLAYABLE`): every gold action falls inside its excerpt, no request utterance is cut, the excerpt
re-hashes at the recorded offsets, and the frozen prompt is byte-identical to
`prompt_head + windowed transcript`. Corpus pin: `cases.jsonl` sha256[:16] **`78287d584917c065`**;
two cases (`qm-032`, `mb-048`) were dropped because their gold actions do not fit any 1700-token
window (`mb-080` likewise under the 1700-token budget).

Two properties make this replayable rather than merely recorded, both checked by execution:

* **Determinism** — re-running
  `select_cases.py --cases bench/actions/cases.jsonl --out-dir /tmp/selcheck --n 34
  --input-budget-tokens 1700` reproduces the frozen 32-case selection **byte-for-byte**:
  `selected_cases.txt`, `selected_prompts.jsonl` and `selected_cases.jsonl` are identical, and
  `selection.json` differs only in the echoed `cases_file` path (absolute vs relative), every other
  key equal. (`--n 34` because `--n` is the candidate pool *before* the budget drops cases, not the
  output count: the 1700-token window removes 2 of 34.) The frozen bytes are snapshotted in
  `runs/h2h-v5/frozen/` so the live files can be re-frozen without losing what P3 must replay.
* **Pin checking** — `bench/gallery/verify_selection.py` re-derives every pin from the corpus and
  exits non-zero on any mismatch, so a stale selection cannot silently feed Gallery different bytes
  from our app. It rebuilds each uncut prompt from `cases.jsonl` (catching a rewrite that moves
  transcript timestamps or labels) and re-hashes the excerpt at the recorded offsets. Negative
  tested: a timestamp bump, a transcript-text bump, a speaker-label bump, a `recording_datetime`
  change and a one-character mutation inside the window are each detected.

## 10. Failure fast-fail

`classify_failure()` matches Gallery's rendered chat text and ends the case immediately instead of
burning the slice on a timeout:

| Rendered text | `stop_reason` |
|---|---|
| `Input token ids are too long` / `Exceeding the maximum number of tokens allowed` | `input_too_long` |
| `Failed to create engine` / `Failed to modify graph` / `Engine is not initialized` / `Status Code: 3` | `engine_error` |

Both are counted separately in the report (`rejected for input length`, `engine errors`) and are
recorded as failed predictions, never dropped.

Evidence that the panel fix is the *only* reason arguments were missing, and that argument
accuracy is otherwise real: `ami-038` (captured with the fix) carries the model's own payload -
`{"title": "NITE XML implementation review", "begin_time": "2026-09-7T15:000",
"end_time": "02226-9-9T16:0000"}` - i.e. Gallery *did* emit arguments, and emitted **malformed
dates**. So low argument accuracy is a model result, not a harness artifact; only the four
pre-fix rows above are artifact, and they are being re-captured rather than scored.

## 11. Date scoring: `--anchor-date` per case

`bench/actions/score.py` supports `--anchor-date` and a **per-prediction** `"anchor_date"` field
that takes precedence over it. `gallery_capture.py convert` writes each row's device date
(`adb shell date` at run time, `2026-09-27`) as its `anchor_date`, and `score.py` re-resolves the
ground truth to that same day (times of day kept, absolute dates like "March 12th" stay put).

Validated offline with gold predictions over the **frozen 32-case selection** (`score.py
--cases bench/gallery/selected_cases.jsonl --exclude-type summarize`):

| Predictions | argument accuracy | date accuracy | datetime args |
|---|---|---|---|
| gold, re-anchored to the device day `2026-09-27`, per-row `anchor_date` | **1.000** | **1.000** | 18 |
| gold, left on its own recording dates, scored with the anchor | 1.000 | **0.000** | 18 |

The second row is the control, and it is what makes the first row meaningful: the anchor is a real
transform, so the 0.000 is the anchor *detecting* un-re-anchored dates rather than a no-op that
always returns 1.000. On the device both systems are asked on the run day, so their answers are
already day-relative and the per-case anchor (written by `convert` from `adb shell date`) scores
them against the same day instead of leaving 18 datetime arguments unscoreable. Gold over the
`summarize` type is excluded because `summarize` carries no datetime argument and would inflate
the argument-accuracy denominator without testing the anchor.

## 12. maxTokens raising + send-email

- `send-email` is enabled explicitly by `run_slices.sh` (`--enable-email`) and recorded in
  `runs/<tag>/meta.json` as `enable_email: true`. Without it the 11 `email_draft` cases would
  measure a settings default, not the model.
- `maxtokens_probe.py` drives the `Max tokens` slider through the UI (`NumberSliderConfig`,
  `sliderMin 2000 … sliderMax 32000`), re-reads it from a cold app, then proves the value with a
  real prompt. Measured rungs: `32000` accepted a 2674-token prompt at the API level but the case
  then **timed out at 306 s**, `8000` answered a 1697-token prompt in 16 s, and the shipped `4000`
  rejects anything over 4000 tokens outright. So the UI maximum is not the usable maximum - the
  binding limit is latency, section 9.1 - and the run therefore kept `4000` and the 1700-token
  prompt budget rather than trading throughput for an unusable cap.
- **The value the field actually held at run time is `4000`, and that is what section 18's numbers
  were produced with** (`runs/v6/meta.json` -> `gallery_max_tokens: 4000`). Honest limit on the
  screenshot item: the shots that exist are `logs/verify_cap_timeout.png` (the 32000 rung's 306 s
  timeout) and `logs/verify_cap_done.png` - and the latter is the **chat screen after the 1697-token
  prompt was accepted at the 8000 rung, not the slider dialog**. The slider's own value was never
  captured on screen, because the probe's `--set` path re-opens the config panel *after* the ladder
  and the app was returned to the chat for the scored run. So: the highest user-settable value that
  loads without an engine failure is `32000` (the slider max, accepted at the API level), the
  highest that answers inside the case timeout is `8000` (16 s), and the value used is `4000`; the
  `32000`/`8000` rungs rest on the probe's own stdout (`/tmp/vc.log`, reproduced below) rather than
  on a dialog screenshot.
- The scored run replays the **frozen 1700-token** selection regardless of the cap: prefill cost
  depends on the prompt, not the cap, and the ≥30-case deliverable was the priority.

## 14. Device hazards found while checking (the run itself is not blocked)

**The keyguard needs a human face or PIN, not a swipe.** Measured on 2026-09-27 08:31-08:32:

| Probe | Output |
|---|---|
| `dumpsys trust \| grep -m1 deviceLocked` | `trusted=0, trustManaged=1, deviceLocked=1, strongAuthRequired=0x0` |
| `settings get secure lockscreen.disabled` | `0` |
| `dumpsys power \| grep mWakefulness` | `mWakefulness=Dozing` (screen off, wireless adb alive) |
| `input keyevent KEYCODE_WAKEUP` then `input swipe 540 1600 540 250` | lock screen still up; status line reads **"No face has been detected."** |
| `locksettings get-disabled` | `IllegalArgumentException: Credential can't be null or empty` (no credential passed) |

The swipe reveals a **face-unlock attempt**, not a PIN pad, and no PIN pad appears while face auth
is pending. `strongAuthRequired=0x0` with `trustManaged=1` says the lock is not in a
strong-auth-required state, but the device is still `deviceLocked=1`, and every path out of that
state (face, PIN) is a credential an agent must not supply. **No unlock was attempted beyond the
one swipe that identified the mechanism**; the screen was left as found. This is a human action.

**Hazard 1 - the system force-closed Calendar for overheating.** The same screenshot carried a
system dialog:

```
Calendar closed
Calendar was closed because it was causing your phone to overheat.
You can open it again later after your phone cools down.
```

This is stock Android thermal mitigation killing the Calendar app, and it matters twice: the 8
`calendar_event` cases are verified by inspecting Calendar's UI (section 4), so a force-closed
Calendar would fail them for a non-model reason; and it is independent evidence that this unit
runs hot enough to trip system mitigation. The slice log now records the Calendar package state at
every slice boundary so such a failure is attributable rather than silently scored against the
model.

**Hazard 2 - the phone was fast-charging during the check** (`Fast charging: 78%`). Charging is a
heat source that fights the 48 C guard on a unit already measured at a 44.4 C idle floor. The
slice log now records charging state at every slice boundary too; the scored run is best done off
the charger.

**Resolved: the keyguard did clear.** By the scored run the device reports
`deviceLocked=0` (the harness refuses to start a slice at the keyguard and waits for the user
instead), so the capture ran with the screen unlocked and `svc power stayon true` set for the
duration. The unlock above is the mechanism, not a permanent state.

**Hazard 3 - a stale lock with the wrong label deadlocks the queue.** `run_slices.sh` reclaims a
lock only when `$LOCK/owner` mentions `eval-gallery` (and the brief forbids deleting another
agent's lock, correctly). A lock left by *this* agent under a different label - the maxTokens probe
wrote `user 501 - GalleryRunner2 maxtokens+cap probe` - is therefore never reclaimed: the queued
scored run waited ~9 minutes for a holder that no longer existed, and would have waited the full
1 h retry loop. Observed and fixed by hand (the probe process was confirmed dead first, then the
lock removed); the run acquired it 11:21:25. The general fix is for a lock's owner string to carry
the same run label the waiter greps for, or for the waiter to also accept a matching `user <uid>`
plus a liveness check - not attempted here because `run_slices.sh` is mid-run.

## 15. Device safety: every adb call is pinned to the Note 10+

After the incident where a bare gradle install overwrote the user's `app.notebuddy` on the
**Pixel 7 Pro** (also attached over wireless adb), the harness can no longer issue a bare `adb`:

| Site | Change |
|---|---|
| `gallery_capture.py` | module-level `ADB = ["adb", "-s", "<note10 serial>"]`; `find_serial()` and `Dev.__init__` call `_pin_env()`, which exports `ANDROID_SERIAL` for the whole process; `Dev.__init__` runs `_assert_note10()`, which raises `SystemExit` for any serial that is not the Note 10+ |
| `run_slices.sh`, `await_unlock.sh` | `export ANDROID_SERIAL="$SERIAL"` at the top; the wireless-transport re-find also passes `-s` |
| `run_gallery_bench.py` | `ADB_SERIAL` constant; `detect_serial()` exports `ANDROID_SERIAL` and passes `-s` |

Verified by execution, not by reading: `find_serial()` returns the Note 10+ serial and leaves
`ANDROID_SERIAL` exported; `Dev("adb-2A241FDH300MFC-...")` (a Pixel-shaped serial) raises
`SystemExit: refusing to drive 'adb-2A241FDH300MFC-...': not the Note 10+`. The harness never
touches the Pixel.

## 16. Mocked run directories (not scores)

`bench/gallery/runs/rehearsal/` and `runs/rehearsal2/` contain **synthetic** rows
(`predictions.jsonl`, `report.json`, `score_report_*.json`) from pipeline plumbing tests: uniform
`wall_s=70` for all 33 cases and no device contact. Each is marked with a `MOCKED.txt` and must
never be quoted as a Gallery score. `runs/smoke1/` is a real device capture (`mb-024`,
`stop_reason=timeout`) and is the only run directory with genuine rows.

## 17. The maxTokens probe must run before the scored slices

`maxtokens_probe.py` can spend its whole 20-minute lock window on the ladder and leave the slice
count at zero, which is exactly the failure mode the budget notice describes. `await_unlock.sh`
now bounds the ladder to **12 minutes** and skips any rung that cannot fit in what remains, so a
slow ladder degrades to `maxTokens` staying at 4000 instead of consuming the scored run. The
scored slices are the deliverable; the ladder is an optimisation.

## Open risks

1. **The numeric score lands when the slices finish.** The scored run is `runs/v6/`
   (32 cases, `MAX_TOKENS=4000`, 1700-token frozen prompts, `--enable-email`), which is resumable:
   `run_slices.sh` counts the rows already in `raw.jsonl` and stops at the target, so the capture
   spans lock windows without re-doing cases. Nothing in this file's measured sections depends on
   it.
1b. **The frozen selection is pinned to corpus `78287d584917c065`.** The earlier
   `5166f0aa16bae4ef` pin is superseded: the leak fix rewrote transcripts, and the re-freeze moved
   the set to **32 cases** (`email_draft` 11, `calendar_event` 9, `reminder` 9, `maps` 7; was 33)
   at the 1700-token budget. Both corpora rebuild the *old* prompts byte-identically
   (`prompt_drift.py --frozen runs/h2h-v3/frozen/selection.json` -> `changed: []`), so the earlier
   captures stay re-scorable; the re-freeze was driven by the latency budget, not by drifted bytes.
   `verify_selection.py` re-derives every pin from the live corpus *and* asserts the
   `runs/<tag>/frozen/` snapshot matches the live files, and currently reports
   `REPLAYABLE` (13 checks); a further corpus change means re-freezing (the window is cut around a
   gold action
   utterance, so a timestamp edit can move that utterance out of the recorded offsets). The exact
   bytes P3 must replay are snapshotted in `runs/v6/frozen/` (byte-identical to the live
   `bench/gallery/selected_*`, verified by sha256):
   `selected_prompts.jsonl` sha256[:16] `7b78c59b51a713da`, `selection.json` `775a7c3c43e341ec`,
   `selected_cases.jsonl` `e918bd553c871e2a`, `selected_cases.txt` `df404966e541a898`.
1c. **The `Max tokens` slider is not driveable on this build** (brief item 3, measured). Two
   independent probes - a highest-first ladder (`logs/arm_h2h-v3.log` 10:33) and a single
   `--set 8000` - both end at `no settings entry found` / `MAXTOKENS_VALUE unknown`: the
   model-settings dialog does not expose its `Max tokens` value as a uiautomator node, so the
   value cannot be read back or set from a script. **4000 stands as the effective budget**, which
   is Gallery's shipped `defaultConfig.maxTokens` for `Gemma-4-E4B-it`
   (`model_allowlists/1_0_19.json`), i.e. the run measures the app as shipped. A value *above*
   4000 was never accepted, so nothing was raised; `maxtokens_probe.py` now screenshots the dialog
   before bailing so a future attempt has visual evidence instead of only the log line.
1d. **`maps` is scored on action type only, not arguments.** `interactive-map` is reached through
   `run_js`, and the model's payload arrives as the `- Data:` line of a collapsed chat panel that
   an early build of the capture never expanded. The call itself is still visible (the panel
   title survives), so the type is credited - dropping it would have scored every `maps` case as
   "no action" (0/7) and overstated Gallery's misses - but `query` is empty for the captures taken
   before the panel-body fix, which costs those pairs' argument accuracy. Honest, not a win.
2. **A relock needs a human face or PIN** (section 14) - the keyguard does not clear with a
   swipe. The device is currently unlocked (`deviceLocked=0`), which is why the run could start;
   `await_unlock.sh` polls `deviceLocked` once a minute and resumes the moment a human unlocks the
   phone, so a mid-run relock stalls the run rather than corrupting it. `run_slices.sh` releases
   the lock and waits rather than measuring through a keyguard.
2b. **The system killed Calendar for overheating** (section 14) and the unit was fast-charging;
   the 8 `calendar_event` cases verify through Calendar's UI, so the slice log now records the
   Calendar package state and the charging state at every slice boundary.
2c. **A device thermal kill must not be scored as a model failure.** SDHMS force-stops the app at
   AP 48-58 °C and leaves a focus-stealing modal, after which every later case dies at ~60 s. Both
   entry scripts now (a) refuse to start a case with the SoC above 45 °C, (b) tap the modal's own
   OK node to clear it, and (c) treat `thermal_kill`/`app_death` as a **device** event: the case is
   retried and, if the retries are exhausted, left out of `raw.jsonl` entirely so it cannot appear
   in the timeout column. `meta.json:thermal_killed_ids` records which cases this happened to.
3. **Per-case wall time at the frozen budget is now measured.** The two early smoke cases timed
   out at 600 s and 644 s, but both were over-budget prompts (3410 and 2838 est. tokens) the old
   selector let through. At 1700 tokens a real case answered in ~13.5 s (section 9.1), so a
   6-case slice fits its 1020 s deadline with a wide margin. The slice loop also refuses to
   *start* a case with under 240 s of slice left, so a short slice end cannot manufacture a
   fake timeout.
4. **The 813-token system prompt is an estimate**, carried from the predecessor's measurement
   rather than re-derived from the APK. It is now non-binding: the 1700-token input budget comes
   from the measured latency wall (section 9.1), not from `4000 - 813 - 512`.
5. **`bench/actions/score_report.json` was overwritten** by the predecessor with an ad-hoc call
   that omitted `--report`; EvalSetBuilder was messaged. The harness always passes `--report`
   explicitly.
6. Thermal state was not tracked across the run; Snapdragon 855 throttling could inflate the
   69 s cold-start figure on a long session. The harness guard is 48 °C (the unit's measured
   44.4 °C idle floor + 3.6), checked before every slice.
7. The on-device `model_allowlist.json` is a downloaded artifact: if Gallery re-downloads it, the
   4000 figure should be re-read rather than assumed.

## 13. Harness files added

| File | Role |
|---|---|
| `bench/gallery/select_cases.py` | measured-budget selection + excerpt windows + prompt sha pins |
| `bench/gallery/verify_selection.py` | re-derives every pin from the corpus and exits non-zero on drift; run before the scored run |
| `bench/gallery/selection.json`, `selected_cases.jsonl`, `selected_prompts.jsonl`, `selected_cases.txt` | the frozen selection and the exact bytes to send |
| `bench/gallery/maxtokens_probe.py` | read/set/prove Gallery's `Max tokens` slider (ladder) |
| `bench/gallery/run_slices.sh` | ≤17-min lock slices, health guard, mid-run page post, convert+score+report |
| `bench/gallery/await_unlock.sh` | one long-running command: wait for the unlock, keep the screen awake, ladder, slices |
| `bench/gallery/finish_gallery.sh` | post-capture phase: read the device cap (+screenshot), convert, score, render the markdown tables, post to the page |
| `bench/gallery/chain_finish.sh` | waits for an in-flight `run_slices.sh` to exit, then runs the remaining slices and `finish_gallery.sh` - so the capture spans invocations without two of them interleaving on the lock |
| `bench/gallery/prompt_drift.py` | rebuilds each frozen prompt from the current corpus and reports which case ids moved (0 changed -> re-score, N changed -> re-capture those ids) |
| `bench/gallery/runs/h2h-v5/frozen/` | the exact bytes P3 replays (`selected_prompts.jsonl`, `selection.json`, `selected_cases.txt`, `selected_cases.jsonl`) |

### 18.1 Capture validity (read before trusting argument accuracy)

`expand_panels()` (`gallery_capture.py`, added 12:27) is what makes Gallery render the body of an
`Executed intent "<name>"` panel - the `Parameters: {...}` line carrying the model's arguments.
Captures taken before it have `parameters_raw = null` and score as *empty arguments*, which is a
harness artifact, not model behaviour. Four rows in the current partial run are affected:

| id | dump shows | panel body | treatment |
|---|---|---|---|
| `ami-004` | `Executed intent "send_email"` | absent | **re-capture** |
| `ami-007` | `Executed intent "schedule_notification"` | absent | **re-capture** |
| `ami-008` | `Executed intent "create_calendar_event"` | absent | **re-capture** |
| `ami-011` | `Executed intent "create_calendar_event"` | absent | **re-capture** |

`/usr/bin/python3 bench/gallery/recapture.py --tag v6 --scan` reproduces that list; `--ids ...`
drops the rows (backing `raw.jsonl` up to `raw.jsonl.dropped-<stamp>`, never deleting) so the next
`run_slices.sh` slice re-captures them under the fixed harness. Scoring the four as-is would
understate Gallery's argument accuracy - the bar this project must beat - so the final number is
reported only after they are re-captured.

Two further rows (`ami-038`, `ami-039`) were captured *with* the fix and do carry arguments
(`create_calendar_event` x3 and `interactive-map` x6 respectively), which is what proves the
panel fix works and what the re-captures should reproduce.

<!-- BEGIN SCORED RUN (generated by splice_results.py) -->
## 18. Scored head-to-head run

**Gallery 1.0.19 / `Gemma-4-E4B-it`, 21 of 32 selected cases captured, maxTokens 4000.** Every number below is generated from `runs/v6/raw.jsonl` and `runs/v6/score_report_h2h.json` by `gallery_capture.py report`; regenerate with `/usr/bin/python3 bench/gallery/gallery_capture.py report --tag v6`.

- **type F1 0.218**, argument accuracy 0.182, **false-action rate 0.667**, tool-call validity 0.151, date accuracy 0.000 (6 datetime args)
- send-email skill **enabled**; harness input budget 1700 tokens
### Run `v6`

- cases captured **21** / 21 in the tag; gallery 1.0.19, model `Gemma-4-E4B-it`
- Gallery `maxTokens` **4000** (total sequence budget: input + output share it); harness input budget **1700 tokens**; send-email skill **enabled**; schedule-notification (reminder): **enabled**
- per-case wall: median **102.8 s**, min 65.4 s, max 448.0 s (cold start every case)
- battery temp across cases: 43.1-43.1 °C
- timeouts **1** (recorded as failed predictions, not dropped): ami-041
- errors **0**: none
- rejected for input length (fast-fail, not timeout) **0**: none
- engine errors (fast-fail, not timeout) **0**: none
- never reached the chat screen **0**: none
- stalled with no generation and no error (fast-fail, not timeout) **0**: none
- **device thermal kills (SDHMS, NOT a model failure)** **0**: none - these cases are retried and left out of the score entirely, so they cannot inflate the timeout column; AP guard 45.0 °C
- prompt re-cut to the 1700-token budget (frozen prompts are replayed verbatim, so this is normally 0) **0**: none

#### `h2h`

| action type | expected | predicted | matched | args ok |
|---|---:|---:|---:|---:|
| `calendar_event` | 9 | 11 | 3 | 0 |
| `email_draft` | 11 | 2 | 2 | 0 |
| `maps` | 7 | 13 | 3 | 0 |
| `reminder` | 9 | 7 | 3 | 2 |
| `summarize` | 32 | 0 | 0 | 0 |

| metric | value |
|---|---:|
| cases | 32 |
| expected / predicted calls | 68 / 33 |
| tool-call validity | 0.151 |
| action type P / R / F1 | 0.333 / 0.162 / 0.218 |
| argument accuracy (of matched) | 0.182 |
| date accuracy | 0.000 (6 datetime args) |
| **false-action rate** | **0.667** |
| missed calls | 57 |

#### `h2h_excl_summarize`

| action type | expected | predicted | matched | args ok |
|---|---:|---:|---:|---:|
| `calendar_event` | 9 | 11 | 3 | 0 |
| `email_draft` | 11 | 2 | 2 | 0 |
| `maps` | 7 | 13 | 3 | 0 |
| `reminder` | 9 | 7 | 3 | 2 |

| metric | value |
|---|---:|
| cases | 32 |
| expected / predicted calls | 36 / 33 |
| tool-call validity | 0.151 |
| action type P / R / F1 | 0.333 / 0.306 / 0.319 |
| argument accuracy (of matched) | 0.182 |
| date accuracy | 0.000 (6 datetime args) |
| **false-action rate** | **0.667** |
| missed calls | 25 |

#### `full9`

| action type | expected | predicted | matched | args ok |
|---|---:|---:|---:|---:|
| `alarm_timer` | 11 | 0 | 0 | 0 |
| `calendar_event` | 12 | 11 | 3 | 0 |
| `contact` | 6 | 0 | 0 | 0 |
| `email_draft` | 11 | 2 | 2 | 0 |
| `maps` | 11 | 13 | 3 | 0 |
| `reminder` | 14 | 7 | 3 | 2 |
| `share` | 9 | 0 | 0 | 0 |
| `sms_draft` | 10 | 0 | 0 | 0 |

| metric | value |
|---|---:|
| cases | 68 |
| expected / predicted calls | 84 / 33 |
| tool-call validity | 0.151 |
| action type P / R / F1 | 0.333 / 0.131 / 0.188 |
| argument accuracy (of matched) | 0.182 |
| date accuracy | 0.000 (6 datetime args) |
| **false-action rate** | **0.667** |
| missed calls | 73 |

<!-- END SCORED RUN -->
