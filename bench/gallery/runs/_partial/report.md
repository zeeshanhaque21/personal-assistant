### Run `_partial`

- cases captured **10** / 32 in the tag; gallery 1.0.19, model `Gemma-4-E4B-it`
- Gallery `maxTokens` **4000** (total sequence budget: input + output share it); harness input budget **1700 tokens**; send-email skill **enabled**; schedule-notification (reminder): **enabled**
- per-case wall: median **96.7 s**, min 77.7 s, max 113.2 s (cold start every case)
- battery temp across cases: 43.1-43.1 °C
- timeouts **0** (recorded as failed predictions, not dropped): none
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
| `calendar_event` | 9 | 5 | 2 | 0 |
| `email_draft` | 11 | 1 | 1 | 0 |
| `maps` | 7 | 7 | 2 | 0 |
| `reminder` | 9 | 1 | 1 | 0 |
| `summarize` | 32 | 0 | 0 | 0 |

| metric | value |
|---|---:|
| cases | 32 |
| expected / predicted calls | 68 / 14 |
| tool-call validity | 0.143 |
| action type P / R / F1 | 0.429 / 0.088 / 0.146 |
| argument accuracy (of matched) | 0.000 |
| date accuracy | 0.000 (3 datetime args) |
| **false-action rate** | **0.571** |
| missed calls | 62 |

#### `h2h_excl_summarize`

| action type | expected | predicted | matched | args ok |
|---|---:|---:|---:|---:|
| `calendar_event` | 9 | 5 | 2 | 0 |
| `email_draft` | 11 | 1 | 1 | 0 |
| `maps` | 7 | 7 | 2 | 0 |
| `reminder` | 9 | 1 | 1 | 0 |

| metric | value |
|---|---:|
| cases | 32 |
| expected / predicted calls | 36 / 14 |
| tool-call validity | 0.143 |
| action type P / R / F1 | 0.429 / 0.167 / 0.240 |
| argument accuracy (of matched) | 0.000 |
| date accuracy | 0.000 (3 datetime args) |
| **false-action rate** | **0.571** |
| missed calls | 30 |

#### `full9`

| action type | expected | predicted | matched | args ok |
|---|---:|---:|---:|---:|
| `alarm_timer` | 11 | 0 | 0 | 0 |
| `calendar_event` | 12 | 5 | 2 | 0 |
| `contact` | 6 | 0 | 0 | 0 |
| `email_draft` | 11 | 1 | 1 | 0 |
| `maps` | 11 | 7 | 2 | 0 |
| `reminder` | 14 | 1 | 1 | 0 |
| `share` | 9 | 0 | 0 | 0 |
| `sms_draft` | 10 | 0 | 0 | 0 |

| metric | value |
|---|---:|
| cases | 68 |
| expected / predicted calls | 84 / 14 |
| tool-call validity | 0.143 |
| action type P / R / F1 | 0.429 / 0.071 / 0.122 |
| argument accuracy (of matched) | 0.000 |
| date accuracy | 0.000 (3 datetime args) |
| **false-action rate** | **0.571** |
| missed calls | 78 |

