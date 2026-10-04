# Sharing candidate - independent critic review v2

Critic: independent, read-only on app/core/domain. Owned artifact: this file plus isolated repro under
`build/gauntlet/` (gitignored). Candidate: **da2e1cc** (fix commit **35e8ac8**), builder PR #17, worktree
`.../personal-assistant-4ce813/9/personal-assistant`, branch `docs/share-candidate-gauntlet-v2`.
Reference: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` section 9 (approved decisions) and
`docs/gauntlet/ACCEPTANCE_GATES.md` Track B (commit 24cfb45). Prior critic:
`git show 3a83916:docs/gauntlet/SHARING_CANDIDATE_REVIEW.md`. Markdown-only baseline: 95b2dfa.

Verdict: **software PASS** on every demonstrated prior blocker, with one LOW latent defect and one
claim-accuracy defect. **Physical/dependency gates remain PENDING.** No blind UI verdict is given.

## What I actually executed (not the builder's fixtures)

Independent Java harness `build/gauntlet/ShareCriticV2.java`, compiled against the REAL compiled candidate
classes from this build:

- `app/android/core/build/intermediates/runtime_library_classes_dir/debug/.../NoteShareExport, NoteSharePlanner, ShareFileStager`
- `app/android/domain/build/classes/kotlin/main/...` (Note, Transcript, enums)
- `app/android/app/build/intermediates/built_in_kotlinc/liveDebug/classes/...ShareSheetState`

Result: **53 pass / 1 fail** (the 1 fail is my harness's over-strict expectation, analysed below, plus a
deliberate probe set). Generated an 8 kHz/16-bit PCM WAV fixture and a Unicode/spoofed-secret note.

Gradle (required representative smoke + full unit suite, JAVA_HOME zulu-17, ANDROID_HOME set,
`--max-workers=1`):

- `:core:testDebugUnitTest` -> **178 tests, 0 failures, 0 errors, 2 skipped** (pre-existing probe skips).
- `:app:testLiveDebugUnitTest` -> **19 tests, 0 failures** (`ShareSheetStateTest` 9, `ShareCandidateSmokeTest` 3, `DayGroupingTest` 7).
- `:app:assembleLiveDebug` -> **BUILD SUCCESSFUL**; `app/build/outputs/apk/live/debug/app-live-debug.apk` produced.

Share-specific: `NoteShareExportTest` 21, `NoteSharePlanTest` 13, `ShareExportSmokeTest` 4, all pass.

## Prior blockers retested against the compiled fix

| Prior blocker | Retest result | Evidence |
|---|---|---|
| BLOCKER-1 (B7): mid-pipeline partial ASR presented as complete | **FIXED** | `hasCompleteTranscript` / `isTranscriptStatusComplete` in `NoteShareExport.kt:117-135` key on status. Harness drove all 9 `NoteStatus` values: only READY/SUGGESTING complete. Planner returns `blockedReason != null`, `audioOnly=false` for TRANSCRIBING/DIARIZING/QUEUED/FAILED/ON_DEVICE/TRANSFERRING. |
| BLOCKER-2 (B6): appendix labels PENDING as applied | **FIXED** | `NoteShareExport.kt:318-331` filters applied to ACCEPTED/MANUAL/BULK_ACCEPTED; PENDING gets its own `Proposed corrections (not applied, unreviewed)` section; REJECTED hidden. Harness confirmed accepted/manual/bulk present, rejected absent, pending only under proposed. |
| BLOCKER-3 (B4): ZIP choice lost / sticky confirmation | **FIXED** | `ShareSheetState.kt:98-110` stateless `request` returns `ConfirmUnreviewed(ZIP_FALLBACK)`; `ShareNoteSheet.kt:93-98,166-182` stores `pendingMode` and launches the exact chosen mode. Harness confirmed ZIP survives for both stateless and instance flows. |
| Biggest gap: audio-only unreachable (share gated on `note.transcript != null`) | **FIXED** | Toolbar (`NoteDetailScreen.kt:320`) and MoreSheet (`:656`) now gate on `hasStableAudio`; sheet offers explicit audio-only row (`ShareNoteSheet.kt:146-154`). Harness confirmed audio-only launches for a pending note with stable audio. |
| Stale confirmation carrying to changed/failed note | **HANDLED, but via different code than claimed** | see Finding 2. |
| B1-DEP: recording context unwired | **PENDING (deliberate)** | `ShareContext` is a documented seam; callers pass null; renderer emits `Recorded: unknown`; no fabricated coordinates. Not a false pass. |

Preserved passes re-verified: audio byte-identical to fixture (SHA-256 match), full Unicode round-trip in
both `.txt` and ZIP entry, ZIP exactly two entries, no `person-*`, embedding-model or embedding-value leak
in any reader-facing artifact, Markdown-only baseline `MarkdownExport.kt` unchanged since 95b2dfa (`git diff`
empty).

## Findings

### Finding 1 (LOW, latent): `hasStableAudio` is status+path only, not "a verified, complete WAV"
`NoteShareExport.kt:146-147`:
```kotlin
fun hasStableAudio(note: Note): Boolean =
    !note.audioPath.isNullOrBlank() && note.status != NoteStatus.RECORDING
```
It never checks file existence, size, or that the path is a finalized WAV. Harness probe output:
```
PROBE .part path status=TRANSFERRING hasStableAudio=true
PROBE real path status=TRANSFERRING hasStableAudio=true
PROBE real path status=ON_DEVICE  hasStableAudio=true
```
Reachability today is LOW: `NoteTransfer.kt:30-45` publishes the WAV with `renameTo` only after a verified
full download and then creates the Note as `QUEUED`; `TRANSFERRING`/`ON_DEVICE` are set only in the demo
build (`DemoServices`) and those demo notes carry `audioPath = null`. So no live path currently shares a
growing `.part`. But the predicate violates the approved decision "keep the verified WAV" and the method's own
KDoc ("the WAV is not still being written") once any real device-transfer state sets a path before publish.
Minimum fix: require a finalized file, e.g.
`!note.audioPath.isNullOrBlank() && note.status != RECORDING && File(note.audioPath).let { it.isFile && it.length() > 44 }`,
or (cleaner) gate on a non-recording, non-transferring status set. Note the predicate is used for the share
ENTRY gate, so file-existence here also fixes Finding 2.

### Finding 2 (LOW, reachable): audio-only plan can carry zero attachments with no blocked reason
`NoteSharePlan.kt:95` blocks only when `mode != AUDIO_ONLY`; `:109` early-returns an AUDIO_ONLY plan built from
`listOfNotNull(audioAttachment)`. If the audio file vanishes while the sheet is open (external deletion, cache
eviction, a reprocess that rewrites the file), `hasStableAudio` still reads true (path-based), the user taps
"Share audio only", the planner returns `blockedReason=null, attachments=[]`, and `ShareFileStager.stage`
throws the generic "Nothing to share for this note." -> user sees "Could not prepare this share". Harness repro:
```
PROBE .part planner audioExists=false blockedReason=null mode=AUDIO_ONLY attachments=0
```
This is the harness's single FAIL (my assertion expected a block). `.part`/missing makes it deterministic.
Minimum fix: in the AUDIO_ONLY branch require `audioAttachment != null` (block with the existing
"Audio for this note is missing or empty" reason), or make `hasStableAudio` file-aware (Finding 1 fix).

### Finding 3 (MEDIUM, claim accuracy / dead code): the `ShareSheetState` instance and `syncState` are unused in production
`ShareSheetState.kt` defines an instance class with `requestShare`/`confirm`/`cancel`/`syncState`; the commit
message (35e8ac8) and `docs/handoffs/sharing.md` claim "`ShareNoteSheet` delegates to it" and that
"stale confirmations [are dropped] via `syncState`". Grep of all `*.kt`:
```
syncState        -> only ShareSheetState.kt (def) + ShareSheetStateTest.kt
ShareSheetState( -> only tests
requestShare     -> only tests
.confirm()       -> only tests
```
`ShareNoteSheet.kt:93` calls only the **stateless companion** `ShareSheetState.request(...)`; staleness is
actually handled by the inline recomposition guard at `ShareNoteSheet.kt:83-84` plus `remember(note.uid)`.
The behaviour the tests assert for the instance path is therefore **not** what ships. Functionally the UI is
correct (the inline guard is equivalent to `syncState` for the loss/failure cases), but the shipped path has
zero test coverage of its own and the docs overstate delegation. Minimum fix (pick one): (a) actually use the
instance in `ShareNoteSheet` and call `syncState(note)` on recomposition, or (b) move the stale-confirmation
tests onto the stateless `request` facts and correct the commit/handoff wording. Note `ShareSheetState.confirm()`
is never called by production either.

## Biggest gap

The share ENTRY and audio-only gates trust a path string, not a verified file or a terminal-ish status:
`hasStableAudio` returns true for `ON_DEVICE`/`TRANSFERRING` and for a `.part` path, and the audio-only plan
can yield an empty attachment set with no blocked reason (Findings 1+2). Live exposure is currently low only
because the transfer pipeline publishes atomically and the two risky statuses are demo-only with null paths.
That is an invariant held by another module, not by the sharing code the gates test. Fix `hasStableAudio` to
require a real, complete file (or a safe status set) and require a non-null audio attachment in the AUDIO_ONLY
branch; then add one status/file-matrix test.

## Gate B - binary judgement (software only)

| Gate | Verdict | Basis |
|------|---------|-------|
| B1 real WhatsApp receipt | PENDING (physical) | no device; context still unwired (B1-DEP) |
| B2 ZIP compatibility fallback | PASS | explicit labeled ZIP; 2-entry read-back byte-identical |
| B3 FileProvider grants / no private path | PASS (prior, unchanged) | exported=false, cache-path exports, content:// + FLAG_GRANT_READ + ClipData |
| B4 unreviewed warning + label | PASS (software) | warning + Unreviewed label; mode-safe confirmation verified; see Finding 3 on claimed wiring |
| B5 no voiceprint/credentials leak | PASS | independent leak probe on real artifacts; note JSON never serialized into share |
| B6 corrected default + optional appendix | PASS | applied-only appendix; pending/rejected excluded |
| B7 pending-transcription handling | PASS | status-aware completeness; explicit audio-only reachable |
| B8 real A/B UI evidence | PENDING | no equal-viewport artifacts; no blind verdict given |

## Physical / dependency gates still PENDING (lead must execute; intent does not prove them)

- B1 actual WhatsApp receipt of both attachments, on-device audio playback, readable UTF-8 transcript.
- B3 live runtime grant to a real receiving app and denied-recipient inspection of the intent.
- B8 two real share UIs at an equal viewport, labels stripped.
- B1-DEP recording context (time/coords/address) once the context track wires `ShareContext`.

## Notes / limitations

- misakanet is configured as MCP plus local stdio only; no `misakanet` CLI is on PATH, so no CLI preflight
  was run. No remote misakanet call was made.
- `ShareContext` wiring is deliberately dependency-PENDING; I did not fabricate a verdict for it.
- WhatsApp/device/screenshot behaviour is out of scope here and not inferred.

## Verification recipe

```
cd app/android
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug \
  --console=plain --max-workers=1
# independent harness (build/gauntlet is gitignored):
#   javac -cp <core classes dir>:<domain classes dir>:<app classes dir>:<kotlin-stdlib> \
#         -d build/gauntlet/classes build/gauntlet/ShareCriticV2.java
#   java -cp <same>:build/gauntlet/classes ShareCriticV2 build/gauntlet/artifacts
```
