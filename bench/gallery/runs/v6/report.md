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

