# Note Buddy implementation gauntlet

## Reference and exit conditions

The approved reference is [the full plan on dev](https://github.com/zeeshanhaque21/personal-assistant/blob/dev/docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md), merged through PR #16.
The regression reference is the existing Note Buddy implementation at `95b2dfa` and its reproducible software/device behavior.
The implementation lives in draft PR #15 and must not be merged solely because builders report successful compilation.
Each completed candidate requires an independent fresh-context critic, runnable acceptance evidence and explicit remaining physical gates.
Blind UI comparisons require actual comparable screenshots or recordings; no inferred or simulated verdicts count as physical proof.

## Parallel workers

All workers use `omniroute/wbuddy/deepseek-v4.1-flash` in separate Treehouse-leased worktrees.
Every spawn carries explicit context-mode, codebase-memory-mcp, rtk, caveman ultra and ponytail full rules.

| Track | Branch | State | Owned outcome |
| --- | --- | --- | --- |
| Review and learning | `feat/note-review-learning` | Builder launched | Required review, inline correction decisions, raw preservation, local correction memory and its UI |
| Combined sharing | `feat/note-share-audio-transcript` | Builder launched | Audio plus complete transcript/metadata, safe URI grants, unreviewed warning and explicit ZIP fallback |
| Recording context | `feat/note-recording-context` | Builder launched | Firmware/phone recording-start time/location snapshots, transfer metadata and native reverse geocoding |
| Global speakers | `feat/note-speaker-library-ui` | Builder launched | Local enrollment, provisional identity matching, unknown-speaker prompts, forget/deletion lifecycle |
| Independent gates | `docs/notebuddy-gauntlet-gates` | Critic launched | Concrete pass/fail acceptance matrix and immutable-scaffold critique |

## Integration policy

The lead integrates candidate commits into `feat/note-context-speaker-library`, preserving changes from every track.
Workers must not install apps, flash firmware, change phone permissions or run competing device workloads.
Software checks do not establish real WhatsApp receipt, speaker-identification accuracy, recording-context hardware behavior or battery savings.
After each builder finishes, send its actual candidate and artifacts to a separate critic and route demonstrated failures back to the responsible builder.
Do not declare a gate passed without its recorded evidence.

## Published decisions

The full plan is merged on `dev`.
The implementation remains in progress and no new app or firmware has been deployed.
Canonical spawn defaults are also recorded in `~/AGENTS.md`, including a literal MODE RULES preamble for new and resumed agents.
