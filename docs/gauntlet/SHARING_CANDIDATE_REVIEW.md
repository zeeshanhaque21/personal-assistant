# Sharing candidate - independent critic review

Critic: independent, read-only on app/core. Owned artifact: this file.
Candidate: ed3dfa9 (implementation 009f1fd, tests 68cf47a), builder PR #17, parent #14/PR #15.
Worktree: .../personal-assistant-4ce813/2/personal-assistant, branch docs/share-candidate-gauntlet.
Reference: docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md section 9 (approved decisions) + docs/gauntlet/ACCEPTANCE_GATES.md Track B (commit 24cfb45).
Baseline regressed against: 95b2dfa existing Markdown share path.

Verdict: software gates PARTIAL. Core export software is real and works; audio/transcript/ZIP/leak/fileprovider
foundations PASS. Three demonstrated software blockers and one dependency blocker. Physical gates PENDING.

## Evidence actually executed (not builder's tests alone)

Independent JVM harness (`build/gauntlet/ShareCritic*.java`) driving the REAL compiled candidate classes
(`app/android/core/build/intermediates/.../NoteShareExport.class`, `NoteSharePlanner`, `ShareFileStager`) with
a generated 16-bit PCM WAV fixture and a Unicode/spoofed-secret note. Verified by reading generated artifacts back:

- Audio byte-identical: fixture SHA-256 `14dc60fece31e996100633a7ff887354c99021bcd1c93b8949d6805ddfcbd602` == copied
  `.../share-exports/<id>/<title>.wav` SHA; `Arrays.equals` true. ZIP audio entry also byte-identical.
- Transcript UTF-8: full `Café — 日本語のテスト — naïve résumé — 👩‍💻🚀 — Zoë` round-trips in both .txt and ZIP entry.
- Leak probe: `person-7f3a-secret`, `campplus-secret`, `0.1234`, `-0.5678` all ABSENT from every reader-facing artifact.
- ZIP has exactly two entries (audio .wav + transcript .txt).
- Filename traversal: `../etc/passwd` -> `.._etc_passwd`; `../../evil` -> `.._.._evil.txt`. No separators survive.
- Plan rules: missing/empty audio -> blockedReason (not silent audio-only); no transcript + no opt-in -> blockedReason;
  ZIP only on explicit mode; unreviewed -> requiresUnreviewedConfirmation=true.

Gradle: `:core:testDebugUnitTest :app:assembleLiveDebug` -> BUILD SUCCESSFUL.
Core suite: 168 tests, 2 skipped, 0 failures, 0 errors. Share-specific: NoteShareExportTest 15, NoteSharePlanTest 9,
ShareExportSmokeTest 4 - all pass. I independently re-derived the artifact-level claims above rather than trusting them.

## Gate B - binary judgement

| Gate | Verdict | Basis |
|------|---------|-------|
| B1 real WhatsApp receipt | PENDING | physical device; and preview: context (time/coords/address) never present - see B1-DEP |
| B2 ZIP compatibility fallback | PASS (software) | explicit labeled option; 2-entry ZIP read back byte-exact |
| B3 FileProvider grants / no private path | PASS (software) | exported=false, cache-path share-exports only, content:// URIs, FLAG_GRANT_READ_URI_PERMISSION + ClipData per-item |
| B4 unreviewed warning + Unreviewed label | PARTIAL | label+warning correct; confirmation copy is stale/wrong in two paths - see BLOCKER-3 |
| B5 no voiceprint/credentials leak | PASS | independent leak probe on real artifacts; share path never serializes the Note |
| B6 corrected default + optional appendix | FAIL | appendix lists PENDING corrections as "applied" - see BLOCKER-2 |
| B7 pending-transcription handling | FAIL | status ignored; mid-pipeline partial text shares as "complete" - see BLOCKER-1 |
| B8 real A/B UI evidence | PENDING | no equal-viewport screenshots exist; no blind-UI claim made here |

## SOFTWARE BLOCKERS (demonstrated, with repro + minimum fix)

### BLOCKER-1 - Pending transcription is presented as a complete audio+transcript share
`app/android/core/src/main/kotlin/app/notebuddy/core/store/NoteShareExport.kt:92-103` (`shareableTranscript`,
`hasCompleteTranscript`, `transcriptPending`).

`hasCompleteTranscript` keys only on `text.isBlank() && segments.isEmpty()`. `status` is never consulted.
Repro (real code, harness): a `NoteStatus.TRANSCRIBING` note carrying an early partial ASR string returns
`hasCompleteTranscript=true`, `transcriptPending=false`, so the sheet shows "Share audio and transcript"
and the rendered doc says `Note status: transcribing` under a headline implying a complete record.
Also true for `DIARIZING`, `QUEUED`, `FAILED`.
Violates Gate B7 and approved decision "If transcription is still pending, explain that a full combined share is
not ready and offer audio-only explicitly."
Minimum fix: in `hasCompleteTranscript`/`transcriptPending`, require a terminal status
(`status == NoteStatus.READY`), or gate the complete-share branch on `status == READY && !transcriptPending`.
The existing blocked-reason branch already produces the correct "not ready / share audio alone" message once
`hasCompleteTranscript` is false.

### BLOCKER-2 - Appendix labels PENDING corrections as applied
`NoteShareExport.kt:272` filters only `decision != REJECTED`, so `PENDING` (a proposal, not applied) is printed under
"Corrections applied".
Repro (harness): corrections `c1 ACCEPTED (origA->replA)`, `c2 REJECTED`, `c3 PENDING (origC->replC)`; with the
appendix on, output contains `- "origC" -> "replC" (pending)` beneath the `Corrections applied` heading.
Violates B6 / approved decision "clean current text default; optional original-and-corrections appendix" -
the appendix must not assert unaccepted proposals as applied.
Minimum fix: `filter { it.decision == ACCEPTED || it.decision == MANUAL || it.decision == BULK_ACCEPTED }`,
or split into "Applied" and "Pending proposals" sections.

### BLOCKER-3 - Unreviewed confirmation copy is stale (does not reflect current transcript state)
`app/android/app/src/main/kotlin/app/notebuddy/ui/note/ShareNoteSheet.kt:98-143` + `:155-172`, and toolbar gate
`NoteDetailScreen.kt:320` / `:655`.

Two defects, both reachable:
(a) The confirmation dialog's "Share unreviewed" button hard-codes
`val mode = if (hasTranscript) AUDIO_AND_TRANSCRIPT else AUDIO_ONLY` (line 168). If the user tapped the ZIP row
(line 127) while unreviewed, they confirm and get an AUDIO_AND_TRANSCRIPT share, not the ZIP they chose - the
chosen mode is discarded. Repro: read line 122-128 then line 165-170; the ZIP branch sets `confirmUnreviewed=true`
and does not remember which action was requested.
(b) More broadly, `confirmUnreviewed` is a sticky boolean: once the user confirms one action, later actions in the
same sheet skip the warning. It does not re-derive from current transcript state.
Minimum fix: store the requested `ShareMode` (`var pendingMode by remember { mutableStateOf<ShareMode?>(null) }`),
set it in each `onClick`, and have the confirm button launch `pendingMode ?: AUDIO_AND_TRANSCRIPT`, clearing it after.
Re-evaluate `unreviewed` at launch from the note passed in (already the case).

No automatic 'approved' from null review was found: `isUnreviewed` = `review?.approved != true`; a null review and a
null `transcript.review` both yield unreviewed=true (harness-confirmed). That part is correct.

## DEPENDENCY BLOCKER (not falsely passed)

### B1-DEP - Recording context is an unwired seam; default share carries no time/coords/address
`ShareContext` is defined (`NoteShareExport.kt:23-45`) but has NO producer. Both call sites pass the default null:
`ShareNoteSheet.kt:65` (`context: ShareContext? = null`) and the two `ShareNoteSheet(note, sheets)` invocations in
`NoteDetailScreen.kt:320,657`. `grep ShareContext` across app/core finds only these definitions/usages.
Consequence: the approved "include recording time, coordinates, location freshness/accuracy and nearby address in
the default combined export" cannot be met at runtime. The renderer's fallback emits `Recorded:` from
`note.createdAt` (harness-confirmed), but coordinates/accuracy/fix-age/nearby address are necessarily absent.
Classified PENDING dependency (context track owns persistence) - NOT scored as a software pass.

## What genuinely passes (evidence-first, no praise)

- Audio integrity: byte-complete or the stage fails; empty source throws (harness + ShareExportSmokeTest).
- Unicode: CJK, emoji ZWJ, accents, combining marks survive in .txt and inside the ZIP.
- FileProvider scope: `exported=false`, `grantUriPermissions=true`, single `cache-path` root `share-exports/`;
  private note store is never a provider root (manifest + file_paths.xml:10-13).
- Intent: ACTION_SEND_MULTIPLE for 2 attachments, ACTION_SEND for 1; `*/*` + EXTRA_MIME_TYPES; per-item ClipData
  grants; minSdk 31 so no legacy compat concern.
- Immutability/lifecycle: per-share UUID dir never overwrites an in-flight delivery; prune keeps dirs < 30 min.
- Leakage: share path reads only `note.audioPath` bytes + in-memory rendered text; never serializes the Note JSON,
  so `voiceEmbedding`/`personId`/`embeddingModel` cannot enter an export (independently probed clean).
- Markdown-only export preserved: `MarkdownExport.kt` is byte-identical between 95b2dfa and ed3dfa9 (git diff empty);
  both entries remain in `MoreSheet` (Markdown kept separate from combined share).
- Cancellation/failure: `stage` deletes the per-share dir on any throwable; UI catches ShareFailure and generic.

## Biggest remaining gap

Missing-transcript audio-only is NOT reachable in the UI (Gate B7). Share entry points are gated on
`note.transcript != null` (`NoteDetailScreen.kt:320`, `:655`), so a note whose transcription has not produced a
`Transcript` object yet - the exact pending case - can never open `ShareNoteSheet` to get the explicit audio-only row.
Combined with BLOCKER-1, a user with mid-pipeline text gets the opposite of the contract: a "complete" share instead
of "not ready / audio only". Fix both together: make `hasCompleteTranscript` status-aware AND surface the share
entry when `note.audioPath != null` regardless of transcript presence.

## Physical / dependency gates still PENDING (lead must execute; intent does not prove them)

- B1 actual WhatsApp receipt of both attachments on a device with audio playback + readable transcript.
- B3 live runtime grant to a real receiving app + denied recipient inspection of the intent.
- B4 end-to-end unreviewed confirmation flow on device.
- B6 appendix rendered and opened by the receiver.
- B8 two real share UIs at equal viewport, labels stripped (no blind-UI claim is made in this review).
- B1-DEP recording context values once the context track wires `ShareContext`.

## Verification recipe

cd app/android && JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1

Critic harness (this worktree, reproducible): see build/gauntlet/ShareCritic*.java and build/gauntlet/gradle.log.
