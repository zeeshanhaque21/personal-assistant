# Gap repairs - independent critic review

Critic: fresh-context, read-only on source, config and tests.
Owned artifact: this file only.
Scratch harnesses live in the gitignored `build/gauntlet/` (`GapCriticHarness.java`, `DateCriticHarness.java`).
Commits under review: `a24d090`, `86c604d`, `a22ccef` (HEAD `a22ccef`).
Bar: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` approved decisions and sections 4, 5, 6, 8, 9, plus `docs/gauntlet/ACCEPTANCE_GATES.md`.
The gates file is scaffold-era (its statuses are stale), so I grade against its gate intent and the plan contracts.
No blind comparison is claimed anywhere; the applicable bar is contract invariants.

## Verdict

**FAIL (software).**
Four of the six requested areas contain reproduced or source-proven contract violations.
The repairs do close the specific gaps they name: shared learning eligibility, backup path for the correction store, persisted-context export wiring, native-library presence gate, SSE assembly.
But three of them introduce or expose a defect that the builder's tests structurally cannot see.
All physical gates remain UNVERIFIED.
Unit probes and the 320 core plus 29 app passing tests do not pass any physical gate.

## What I actually executed

I did not run Gradle, Android, adb or firmware tooling.
I ran two plain-JVM harnesses against class directories already compiled in this worktree.
Classpath: `core/build/intermediates/built_in_kotlinc/debugUnitTest/...`, `core/build/intermediates/runtime_library_classes_dir/...`, `domain/build/classes/kotlin/main`, kotlin-stdlib 2.4.0, coroutines 1.10.2, org.json 20250517.
The compiled classes are dated Oct 2 19:40, between `a24d090` and `86c604d`.
The hint output shape (contexts array) shows the class already contains the `86c604d` hint logic.
The `learn`, `removeSource`, journal and date code paths I exercise are identical to the HEAD source I read at the cited lines.
`GapCriticHarness` drives the real `NotesRepositoryImpl` and `CorrectionMemory` through the repository flow of the builder's own `ReviewLearningFlowTest`, but on one long-lived memory instance as the app does.
`DateCriticHarness` calls the real `ActionSuggester.groundDates` with three device default timezones.
The native gate task, UI composition and every device behavior were not executed by me.

## Findings, highest severity first

### F1 (HIGH, privacy contract) Deleted-note excerpts persist and resurrect

Plan sections 4 and 9 and gate A8 require excerpts and source-specific evidence to be removed on note deletion.
Location: `CorrectionMemory.kt:85-86`, `:132-155`, `:180`, `:298`.
Root cause: `learn` stages new evidence in a transient `newEvidence` key (`:85`) that `save` strips (`:180`).
The evidence array in memory and in the snapshot therefore never receives the excerpt.
The excerpt lives only in the journal record appended at `:86`.
`removeSource` then finds no evidence in the in-memory row (`:143-149`), sets `dropped=false`, appends no `forget-source` record, and never saves.
The journal line with the raw excerpt stays on disk and is replayed on the next process start.
Reproduced with the real classes (shared, unconfirmed-speaker variant):
- After learn and delete in one process, `correction-memory.log` still contains `{"op":"evidence","context":"We need teh report.",...,"source":"phone:u1"}`.
- A fresh `CorrectionMemory(memoryDir)` after the note was deleted returns `[{"approved":"the","contexts":["We need teh report."],"heard":"teh"}]` for the next note's text.
- That hint, including the deleted note's excerpt, is placed in the correction prompt (`TranscriptEnricher.kt:145-147`), which goes to the remote backend when one is selected.
The person-scoped variant reproduces the same log retention and resurrects the excerpt once the person is confirmed on a later note.
The builder's test does not detect this.
`ReviewLearningFlowTest.kt:55-57` asserts on `correction-memory.json` only (never the `.log`) and reads wording through `entries()`, which does not expose contexts.
The snapshot never contained the excerpt, so that assertion passes even if `removeSource` is deleted.
Trigger window: learn and delete within one app process, which is a normal foreground review-then-delete session.
After a restart the journal replay loads the evidence into memory and a later delete does clean it.
Simplest regression proof: in the same test, after `repository.delete`, assert `File(memoryDir,"correction-memory.log").readText()` does not contain the excerpt, and that `CorrectionMemory(memoryDir).hints("Please send teh report", emptySet())` does not contain it.
Minimal fix: in `learn`, build the journal record once, `append(record)` and call `apply(rows, record.toString())` instead of the `newEvidence` key, so memory, snapshot and journal agree.
Scope: all correction-memory evidence, shared and person-scoped.

### F2 (HIGH, correctness) Contextual gating of shared hints fails in the running process, and evidence is silently lost

Plan section 4 and the checklist claim ("Shared examples require surrounding subject-token overlap when evidence exists") depend on evidence being present in the instance that serves hints.
Same root cause as F1, three more reproduced symptoms.
1. In-process shared hint is ungated.
   Harness, unconfirmed speaker, one memory instance: `hints("Put teh wrench in the toolbox", emptySet())` returns `[{"approved":"the","contexts":[],"heard":"teh"}]`.
   The approved contract and the builder's own test expectation (`ReviewLearningFlowTest.kt:54`) is `[]`.
   The test passes only because it reads from a fresh `reloaded` instance, never from the instance the app actually uses.
   Production: `NoteBuddyCore.kt:127` creates one `CorrectionMemory` and `ProcessingQueueImpl.kt:253` calls `hints` on it.
2. Evidence from an earlier note is permanently dropped.
   Harness, two notes reviewed in one process: after the second `finishTranscriptReview` the log contains only `phone:u2`; the `phone:u1` record is gone and the snapshot has `"evidence":[]`.
   Cause: `append` sets `journalOffset = journal.size()` when it is 0 (`:298`), then `save` truncates that many leading bytes (`:187`), removing a record that was never in any snapshot.
   Effect after restart: the first note's excerpt context is lost, so that row has no contexts and becomes an ungated shared hint (`:110` treats empty contexts as contextual).
3. `Journal.truncateLeading` (`Journal.kt:39`) mixes a byte count with a char index.
   For non-ASCII transcripts it over-truncates into later records and can leave a partial line.
   No data is lost there because the snapshot is written first, but it is wrong.
Simplest regression proof: one `CorrectionMemory` instance, learn note A and note B for the same shared pattern, assert `hints(unrelatedText)` is `[]` before any reload, then reload and assert both sources' evidence survive.
Same minimal fix as F1.

### F3 (HIGH, plan decision "flag past dates or uncertain time") The date flag is invisible and a past reminder executes immediately

`ActionSuggester.flagActionDates` (`ActionSuggester.kt:201-213`) only writes a `Review date:` string into `SuggestedAction.evidence`.
The in-app card never renders `evidence`: `Suggestions.kt:265-272` builds the card from arguments only, and no UI file reads `.evidence` (the only UI hit is a comment in `LearnedCorrectionsScreen.kt:63`).
`ActionRunnerImpl.scheduleReminder` (`ActionRunnerImpl.kt:210-228`) passes the past `begin_time` straight to `setExactAndAllowWhileIdle`, so a reminder anchored to a recording from days ago fires at once with no guard.
The flag does reach the shared transcript (`NoteShareExport.kt:362`) and nothing else.
The unit test (`RecordingDateGroundingTest.kt:35-43`) asserts only that the string is in `evidence`.
Gate result: the plan requires flagging; data-level flag PASS, user-visible flag FAIL.
Simplest regression proof: a UI or pure-helper test that a card with a past `begin_time` exposes a visible warning, plus a runner test that a past reminder is not scheduled silently.
Fix: render `evidence` warnings on the card and require confirmation, or refuse to schedule past reminders.

### F4 (HIGH, correctness) Recording-zone date grounding corrupts time of day when the device zone differs

`groundDates` reads the model's wall-clock `begin_time` with a default-timezone parser (`ActionSuggester.kt:347-349`, no `timeZone` set) but rebuilds the date in the recording zone (`:329-338`) and stamps in that zone (`:342-345`).
`a24d090` made the grounding zone differ from the default for the first time (`:196-197`), exposing the mismatch.
`flagActionDates` uses the same default-zone parser for the "in the past" test (`:205`), so the past check is skewed by the zone difference as well.
Reproduced with the real class: anchor 2026-09-20T14:30Z, recording zone America/Los_Angeles, model `2026-10-03T10:00:00`, text "Meet tomorrow at ten".
- Device default America/Los_Angeles: `2026-09-21T10:00:00` (correct).
- Device default UTC: `2026-09-21T03:00:00`.
- Device default Asia/Tokyo: `2026-09-21T18:00:00`.
This is exactly the delayed-processing or travel case the repair targets.
The builder's test asserts only `startsWith("2026-09-21")` (`RecordingDateGroundingTest.kt:23`), which cannot see the hour change.
Simplest regression proof: the same test with `TimeZone.setDefault(UTC)` and `assertEquals("2026-09-21T10:00:00", ...)`.
Minimal fix: pass the grounding `zone` into `parse`, and into `flagActionDates`.
Residual: `ActionRunnerImpl.kt:211-212` still reads the offset-less string in the device zone, so a travelling user still gets the wrong instant; emitting an offset in the stamped string closes that.

### F5 (MEDIUM, privacy) Voiceprint quarantine file is not excluded from backup or transfer

`SpeakerLibrary.kt:231` quarantines a damaged library as `speaker-library.json.corrupt-<ts>` in the files root.
`backup_rules.xml` and `data_extraction_rules.xml` exclude only the exact path `speaker-library.json`; Android exclusion paths do not glob.
A quarantined file holds the same voice embeddings and is eligible for cloud backup and device transfer.
`CorrectionBackupPolicyTest` only asserts that a `learned-corrections` element exists in each transport, so it cannot see this.
The `learned-corrections` fix itself is correct and PASS: the directory exclusion covers the journal, snapshot and any `correction-memory.corrupt-*` file.
This finding is source-proven, not executed.
Fix: keep the speaker library and its quarantine files inside one excluded directory.
Regression proof: a test that lists every file name `SpeakerLibrary` can create and asserts each is under an excluded path.

### F6 (MEDIUM, privacy) Hints now ship other notes' raw excerpts, including from unnamed speakers, to the selected LLM

`86c604d` adds shared rows from unconfirmed speakers (`CorrectionMemory.kt:74-79`) and adds `contexts.take(3)` to every hint (`:113-119`).
Each context is up to about 120 characters of raw transcript from an earlier recording, any speaker, including third parties.
It is inserted into the correction system prompt (`TranscriptEnricher.kt:145-147`) for a different note, and goes over the remote backend when that is selected.
The plan says to keep audio and voiceprints local and to make remote transmission clear.
I found no disclosure of this cross-note excerpt flow.
Status: UNVERIFIED against the UI, but a design hazard.
Fix: use contexts locally for the overlap test and send only `heard` and `approved` to a remote backend.

### F7 (MEDIUM, honesty of the export) Legacy and unknown-freshness cases are presented as known

`NoteShareExport.kt:312-314` prints `Recorded: <createdAt>` with no caveat when the note has no recording context.
The comment at `:311` says it must "never pretend it is the recording start", and `ActionSuggester` treats the same case as uncertain.
The share can therefore label a transfer or import time as the recording time (gate C9: no guessed date).
`NoteShareExport.kt:340-342` prints the fix line only when an age exists, and `recordingContextOf` (`:84-90`) drops the age when the fix timestamp is missing or after the start.
Coordinates then appear with no freshness statement at all (gate C7: never present an unknown-age fix as current).
`NoteShareExport.kt:305` also falls through to `Recorded: unknown` when a valid persisted start exists but `createdAt` is epoch.
The persisted-context projection itself and the share-sheet wiring (`ShareNoteSheet.kt:65`) are correct, and the new test covers the happy path.
Real receiver readback (gate B1) remains UNVERIFIED.
Simplest regression proof: render a note with `recordingContext = null` and one with coordinates but no fix time, and assert an explicit uncertainty line.

### F8 (MEDIUM-LOW, UX, issue #21) Voice-fallback message is not actionable and the sheet header goes stale

`voiceEnrollmentFeedback` (`IdentifySpeakerSheet.kt:66-69`) gives one cause-agnostic message for every non-confirmed outcome, including a veto from a concurrent forget or delete.
It tells the user to use "a longer, clear single-speaker sample", but this sheet has no way to supply or choose a sample.
Repeating Save recomputes from the same recording.
After the fallback the sheet stays open but `identityNote(speaker)` (`:142`) still renders the old `speaker` parameter, so the header does not show the new "Named on this note only" state until reopened.
The test (`VoiceEnrollmentFeedbackTest.kt`) covers only the pure function, not that `assign` shows the message, keeps the sheet open or clears `busy`.
The name-only save and the end of the silent label-only outcome are real improvements.
Gate D4 prompt: PARTIAL.
Physical rendering: UNVERIFIED.
Fix: return a typed reason from `rememberSpeakerVoice` and show a reason-specific message with a real action.

### F9 (LOW-MEDIUM) Native packaging gate: correct in intent, weak in proof and coverage

`verifyLiveNativeRuntime` (`app/build.gradle.kts:50-71`) rejects missing or zero-length files before `mergeLive*NativeLibs`.
It checks source presence only, not the pinned SHA-256 that `fetch-libs.sh` verifies, so a truncated `.so` passes.
It checks sources, not the merged output, so a packaging exclude or path change would still ship an APK with no JNI libraries.
There is no regression test for the gate.
`.github/workflows/` contains only `firmware-*.yml`, so no CI job builds or tests the Android app and the PR "build" checks say nothing about it.
The statement that `assembleLiveDebug` failed at the gate before provisioning is the builder's claim; I did not execute it.
Gate E1 for this item: PASS by source inspection only, UNVERIFIED by execution.

### F10 (LOW) SSE parser: sound assembly, narrow compatibility and test coverage

Verified by reading and by the four tests: UTF-8 content, fragmented arguments, required `finish_reason`, `length`, mid-stream `error`, and disconnect all fail closed.
Gaps:
- `fragment.getInt("index")` (`RemoteLlmBackend.kt:95`) throws for providers that omit `index` on tool-call deltas.
- The function name is appended per fragment (`:98`), so a provider that repeats the name on each chunk yields a corrupted name.
- The whole body is buffered with `string()` (`:49`) on `Http.streaming`, which has no read or call timeout (`Http.kt:17-19`, pre-existing), so a stalled stream blocks the suggest stage with no deadline.
- There is no test for a JSON error body with HTTP 200, `content_filter`, missing index, or error after partial content.
Real-endpoint acceptance is UNVERIFIED: `PIXEL_NATIVE_RUNTIME_REPAIR.md:45` itself records that the persisted enrichment warning had not cleared after 95 seconds.

### F11 (LOW) Smaller items

- `CorrectionMemory.edit` mutates the in-memory row before the `writable` check (`:170-171`), so a fail-closed store still serves an unpersisted edit.
- `hints` matches `original` as a bare substring (`:102`), so a short original matches inside other words; with F2 present this is unfiltered noise.
- `FINAL_CHECKLIST.md` line 17 reports 316 core tests while `PIXEL_NATIVE_RUNTIME_REPAIR.md` line 71 reports 320.
- `FINAL_CHECKLIST.md` lines 3-5 say the firmware upload succeeded and the Pixel has the new APK, while line 28 says no flash occurred and lines 83-87 say neither app nor firmware changed.
  The top note says it supersedes, but the stale sections remain.

## Gate table (binary; physical gates UNVERIFIED)

| Area | Item | Result |
| --- | --- | --- |
| Correction memory | A5 eligibility: approved review only, ACCEPTED or MANUAL, bulk excluded, label-only manual learned | PASS (unit and harness) |
| Correction memory | Shared hint contextual gating in the serving instance | FAIL (F2) |
| Correction memory | A8 evidence removal on note deletion | FAIL (F1) |
| Correction memory | Evidence durability across consecutive reviews | FAIL (F2) |
| Correction memory | Excerpts to remote LLM disclosed or minimized | UNVERIFIED (F6) |
| Backup | Correction store excluded from cloud and device transfer | PASS (source plus parsed XML test) |
| Backup | Voiceprint quarantine file excluded | FAIL (F5) |
| Voice fallback | Name-only outcome explained | PASS (helper level) |
| Voice fallback | Actionable guidance, current header, wired behavior | FAIL (F8), UI UNVERIFIED |
| Date grounding | Anchor to recording start and zone, legacy marked uncertain | PASS only when device zone equals recording zone |
| Date grounding | Time of day preserved across zones | FAIL (F4) |
| Date grounding | Past or uncertain date flagged to the user | FAIL (F3); data-level flag PASS |
| Persisted context export | Projection wired into the real share sheet and renderer | PASS (unit) |
| Persisted context export | No guessed date or unknown-age fix presented as known | FAIL (F7) |
| Persisted context export | B1 real receiver, playback, readback | UNVERIFIED |
| Native gate | Rejects missing or empty libraries before packaging | PASS by source, not executed |
| Native gate | Integrity, packaged-output check, CI coverage | FAIL (F9) |
| Remote LLM stream | Assembly and fail-closed behavior | PASS (unit) |
| Remote LLM stream | Real endpoint enrichment accepted on device | UNVERIFIED |
| Physical | Receiver sharing, speaker identity across real recordings, capture and standby, device context roundtrip | UNVERIFIED |

## Required before this can be called gap-complete

1. Fix F1 and F2 together (merge staged evidence into the row), and add the same-instance tests described above.
2. Fix F4 (parse in the grounding zone) and tighten the existing date test to assert the hour.
3. Make the F3 flag visible and stop past reminders from firing silently.
4. Resolve F5 and F7, and decide F6 explicitly.
5. Leave every physical gate open until real device evidence exists.
