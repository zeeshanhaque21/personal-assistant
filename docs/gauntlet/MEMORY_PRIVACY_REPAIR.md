# Correction memory privacy and durability repair

## Independent software acceptance

Round-nine independent review passes the named memory privacy and recovery scope with all six unchanged harnesses green.
The lead verified the critic's three source hashes match the tested candidate committed in `2ba5f1d`.
Full lead Gradle validation already passed 386 core tests with two skips and 33 app tests, zero failures/errors and fresh XML.
Physical review/delete/restart remains open.
Post-rename readback mismatch is outside executed fault coverage; no universal original-retention claim is made.
See `MEMORY_PRIVACY_CRITIC_ROUND_9.md` for evidence and limits.

## Lead selective quarantine-copy failure repair

Round-eight independent review reproduced failed quarantine-copy creation while live atomic replacement remained healthy.
The lead reproduced all four assertions failing in the unchanged Falsify8 harness before applying the one-line replacement short circuit.
After repair, Falsify8 passes 59/59; previous assertion sets of 156, 52, 42, 36 and 27 remain passing.
Forced full Gradle execution passes 386 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips, with all XML files fresh.
Independent round-nine confirmation is running.
This closes the lead reproduction, not physical acceptance or proof of every post-rename I/O fault.

## Lead round-eight integrated validation

Forced full Gradle execution completed successfully on the round-eight memory candidate.
Core results: 386 tests, zero failures/errors and two skips, with all 45 result XML files fresh.
App results: 33 tests, zero failures/errors/skips, with all six result XML files fresh.
Independent round-eight review is running against the prior failed canonical rewrite and recovery-copy verification ordering.
The writeLive failure seam tests live replacement failure; selective quarantine-copy verification failure must be distinguished from that case in the independent evidence.
Physical review/delete/restart remains unverified.

## Lead forced validation of atomic recovery repair

The initial Gradle check was up to date, so the lead forced both full test tasks to execute with rerun-tasks.
Fresh results pass: 383 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app result XML files were refreshed.
Independent round-seven review is running against the actual temporary-path write failure and original-copy preservation.
Physical review/delete/restart remains unverified.

## Lead full-suite validation of memory round six

Actual integrated Gradle validation passes 379 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All result XML files are fresh; totals include the latest date candidate as well as memory changes.
Independent round-six memory review is running against blocked-store deletion, marker typing, stable recovery files and atomic transition behavior.
Physical review/delete/restart remains unverified.

## Lead integrated validation of simplified recovery

Actual full Gradle core and app unit-test tasks completed successfully on the integration working tree after round-five memory changes.
Fresh results report 368 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app XML result files were refreshed during this run.
The suite count includes the integration tree's current tests and is not a count of new memory tests alone.
Independent round-five verification is pending.
The recovery contract intentionally does not retain raw bytes or guessed vocabulary from unparseable snapshots.
No new candidate APK was deployed, and physical review/delete/restart remains unverified.

## Lead integrated validation of round four

Actual full Gradle core and app unit-test tasks completed successfully on the round-four candidate.
The fresh XML results report 357 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app XML files were refreshed during this run.
The worker separately reports 156 critic-harness assertions passing versus seven failures on the round-three baseline, with 22 focused JUnit tests passing.
Those isolated results remain worker-reported pending independent round-four recheck.
No new APK was installed and physical review, delete and restart remains unverified.

## Lead integrated validation of round three

The lead executed the actual full core and app Gradle unit-test tasks on the completed round-three source.
Result: BUILD SUCCESSFUL, 352 core tests with zero failures or errors and two skips, plus 33 app tests with zero failures, errors or skips.
All 45 core and six app result XML files were freshly written during this run.
The first run exposed one legacy wrong-typed-root assertion that expected byte-identical quarantine JSON and attempted to read the relocated original file.
The assertion now requires recoverable semantic entries and non-excerpt metadata in the sanitized quarantine, and verifies that later learning does not alter that recovery copy.
It does not weaken the new excerpt-removal regressions.
Independent round-three criticism is running; device learn, delete and restart remains unverified.

## Lead integration validation

Candidate committed and pushed as `01a9fff`.
The legacy repository-flow assertion requiring a raw source excerpt in hints was changed to forbid it.
Lead ran real Gradle `:core:testDebugUnitTest` with filters for `CorrectionMemoryPrivacyDurabilityTest` and `ReviewLearningFlowTest`.
JUnit reports six memory tests and ten repository-flow tests, zero failures, errors or skips.
A fresh-context critic then raised further findings (M1, M2, quarantine, ungated hints, torn tail); those are addressed in "Critic round 2 repair" below.
A third fresh-context critic pass raised R1, R2, R3 and R4, addressed in "Critic round 3 repair" below.
The round-2 and round-3 changes are UNCOMMITTED in this tree.
Physical learn/delete/restart validation on device is still pending on the lead.

Worker: integration leased tree, owns `CorrectionMemory.kt`, `Journal.kt`, `CorrectionMemoryPrivacyDurabilityTest.kt`, this document.
Bar: `docs/NOTE_CONTEXT_AND_SPEAKERS_FULL_PLAN.md` sections 4 and 9, `docs/gauntlet/ACCEPTANCE_GATES.md` gate A5 and A8, and `docs/gauntlet/GAP_REPAIRS_CRITIC.md` findings F1, F2, F6.
Source under test: working tree at HEAD plus these repairs, freshly compiled. No Gradle run in this shared tree.

## What was wrong

### F1 (HIGH, privacy contract): deleted-note excerpts persisted and resurrected

`learn` staged new evidence under a transient `newEvidence` key that `save` stripped before writing.
The evidence array in memory and in the snapshot never received the excerpt.
The excerpt lived only in the journal record appended at the old line 86.
`removeSource` then found no evidence in the in-memory row, set `dropped = false`, appended no `forget-source` record, and never saved.
The journal line with the raw excerpt stayed on disk and was replayed on the next process start.

Trigger window: learn and delete within one app process, which is a normal foreground review-then-delete session.

### F2 (HIGH, correctness): contextual gating failed in the serving instance

Same root cause.
`hints` reads evidence from the in-memory rows to decide shared-context overlap.
Because the running instance never held the evidence, a shared hint was offered even for an unrelated note.
Evidence was also effectively lost until a restart.

### F6 (MEDIUM, privacy): hints shipped other notes' raw excerpts to the selected LLM

`hints` serialized up to three stored `context` excerpts per entry under a `contexts` field.
`TranscriptEnricher.correctionSystem` embeds the whole hint string into the correction prompt, which goes to the remote backend when one is selected.
Raw excerpts from other notes, including unnamed speakers, left the device in the prompt.

### Unicode byte/char compaction

`Journal.truncateLeading(bytes)` received a byte count (`size()` returns `file.length()`) but cut the on-disk text by character offset.
With any multi-byte UTF-8 the remainder started mid-sequence, leaving a torn leading line that the next `read()` surfaced as a bogus record replayed into memory.

## The repair

`app/android/core/src/main/kotlin/app/notebuddy/core/llm/CorrectionMemory.kt`

- `learn`: build the journal record once, `append(record)`, then `apply(rows, record.toString())` so memory, snapshot and journal all carry the same evidence.
- `hints`: compute contextual overlap locally against the stored excerpts, then serialize only `heard` and `approved`. The `contexts` field is gone. Person consent scope and contextual gating are unchanged.
- `save`: the now-dead `newEvidence` strip is removed.

`app/android/core/src/main/kotlin/app/notebuddy/core/util/Journal.kt`

- `truncateLeading`: cut by byte count, then advance to a record boundary only if the cut landed inside a record, so a boundary cut never drops a complete record and a mid-record cut never surfaces a torn line.

## Differential regression evidence

Harness: `build/gauntlet-memory-only/MemoryHarness.kt` (gitignored).
Compiled fresh with kotlinc over the real domain model and the changed source into `build/gauntlet-memory-only/classes`; run with the same harness against the HEAD source in `head-src/` for the baseline.

Command: `bash build/gauntlet-memory-only/run-harness.sh` and `bash build/gauntlet-memory-only/run-harness-head.sh`.

Result on repaired source: 34 of 34 checks pass.
Result on HEAD source: 7 checks fail, reproducing each defect.

HEAD failures:

- `F1 shared: excerpt absent from journal after in-process delete` -> journal still holds `{"op":"evidence","context":"We need teh report.",...}`.
- `F1 shared: deleted excerpt cannot resurrect after restart` -> fresh instance returns `[{"approved":"the","contexts":["We need teh report."],"heard":"teh"}]`.
- `F1 person: excerpt absent from journal after delete` -> journal still holds `{"op":"evidence","context":"We need tehm report.",...}`.
- `same-instance: contextual unrelated hints EMPTY immediately` -> unrelated note still gets a hint, while after reload it is empty (the in-process/after-reload asymmetry that defines F2).
- `F6: hint does NOT carry contexts field` -> hint includes `"contexts":[]`/`["We need teh report."]`.
- `unicode: cut does not leave a torn leading fragment` -> remainder is `["n":"日本語のメモ"}, {"n":"naïve"}]`.
- `durability: consecutive reviews leave no resurrectable excerpt` -> hint still carries `"contexts":["We need tehm report."]`.

JUnit: `CorrectionMemoryPrivacyDurabilityTest.kt` compiles fresh and passes 6 of 6 in the isolated classpath.

## Gate status after this repair

- A8 (evidence removal on deletion, vocabulary retained): the same-instance learn-then-delete path now removes the excerpt from the journal and the snapshot and cannot resurrect it; the approved vocabulary entry survives. Still open until the lead runs the full Gradle suite and a device review-then-delete.
- A5 (only approved individual/manual feed learning): unchanged and still passing in the harness.
- F6 (excerpts to remote LLM): minimized. Hints now carry only approved/confused vocabulary; excerpts stay local for gating. `TranscriptEnricher` already documents hints as guidance only, so no prompt change is needed.

## Required action outside this worker's ownership

`app/android/core/src/test/kotlin/app/notebuddy/core/notes/ReviewLearningFlowTest.kt` line 53 asserts the old leaky behaviour:

```
assertTrue(reloaded.hints("Please send teh report", emptySet()).contains("We need teh report."))
```

That line asserted the raw excerpt IS present in the serialized hint, which is exactly the F6 leak.
With F6 fixed it must assert the opposite, for example `assertFalse(reloaded.hints("Please send teh report", emptySet()).contains("We need teh report."))`, and keep the existing approved-vocabulary assertion on line 52.
This worker does not own that file and has not edited it.

## Remaining checks for the lead

- Run the core and app Gradle suites (Gradle was not run in this shared tree).
- Confirm `ReviewLearningFlowTest` is updated as above, then re-run.
- Device: approve a correction, learn, delete the note in the same session, then restart and confirm no excerpt resurfaces and vocabulary remains.
- No hardware or network LLM calls were made in producing this evidence.

## Critic round 2 repair (M1, M2, quarantine, ungated hints, torn tail)

A fresh-context critic re-ran the contracts and raised findings beyond F1/F2/F6.
Each was first reproduced with a falsifiable spike (`build/gauntlet-memory-only/CriticHarness.kt`, `M3Probe*.kt`) before any fix.

### M1 (HIGH, durability + privacy): the journal evidence record was not self-contained

`apply` for an `evidence` record returned early when the referenced row was absent from the snapshot.
`save` writes the snapshot, then truncates the journal. A crash between the two leaves a journal line whose row is not in the snapshot.
On replay that line was ignored, so the excerpt survived in the journal and `removeSource` could never reach it (there was no live row to strip).

Fix: the `evidence` record now carries the row's wording and person scope (`original`, `replacement`, `personId`), and `apply` reconstructs the row when the snapshot does not hold it.
`removeSource` then always has a row to strip.

### M2 (HIGH, privacy): a late learn could re-add a deleted source

`NotesRepositoryImpl.finishTranscriptReview` upserts the note and then calls `learn`; `delete` removes the source.
A queued enrichment can finish after the delete and call `learn` for the same source, re-adding the raw excerpt to a note the user removed.

Fix: `removeSource` records a durable tombstone for the source key in the journal (even when no live row references it), and `learn` rejects any source whose tombstone is live.
The tombstone replays on load, so the rejection survives a restart.
A note key is `<origin>:<uid>` and a deleted note's uid is not reused, so the tombstone does not block a legitimate future note.

### Damaged-snapshot quarantine retained the excerpt

`quarantineSnapshot` moved the damaged snapshot aside byte-for-byte, so a deleted source's excerpt survived in `correction-memory.corrupt-*`.

Fix: the quarantined copy is written with every `context` excerpt stripped.
Parseable JSON has its `evidence` arrays removed; unparseable bytes have their `"context":"..."` values textually blanked.
The approved vocabulary, ids and person scope are kept, so the copy is still a recovery record.
The sanitized copy is written and verified before the original is removed; the original is never deleted without a verified copy.
(Backup and transfer exclusion already covers the `correction-memory.corrupt-*` name per `GAP_REPAIRS_CRITIC.md` F5.)

### Ungated shared hints after the last source was removed

`hints` treated a shared row with no evidence as contextual, so deleting the only source promoted the row to an arbitrary global substitute for every caller.

Fix: a shared row is served only when it has a context that actually overlaps the query text.
A person-scoped row is still served to its confirmed person.
After the only source is removed the shared row goes quiet, so an unrelated query returns `[]`.
The approved vocabulary entry is retained (`entries()` still lists it) and remains usable once new contextual evidence exists.

### Torn journal tail merged into the next record

A kill mid-write can leave the journal without a trailing newline; the next `append` merged the two records into one unparseable line and lost both.

Fix: `Journal.append` writes a leading newline when the existing file does not end in one.

### M3 (not reproduced; no change made)

The critic predicted a pre-truncation snapshot could replay a stale `forget-source` over re-learned evidence.
Three faithful reproductions (`M3Probe.kt`, `M3Probe3.kt`, `M3Probe4.kt`) with the damaging journal/snapshot residues all kept the re-learned evidence.
The protocol is append-ordered and every destructive op is journaled, so the stale forget always precedes the new evidence in replay.
No speculative "consumed offset" rewrite was added for a bug that could not be demonstrated.

## Critic round 2 differential evidence

Harness: `build/gauntlet-memory-only/CriticHarness.kt` (gitignored), run with `build/gauntlet-memory-only/run-critic.sh`.
Compiled fresh over the real domain model and the working-tree source.

- Repaired source: 14 of 14 critic checks pass; the original 34-check harness still passes 34 of 34.
- HEAD source (`01a9fff`): 8 of 14 critic checks fail, reproducing M1, M2, the quarantine leak, the ungated hint and the torn tail.
  M3 and mid-record truncation pass on HEAD too, confirming they were not live defects.

JUnit: the six new regressions (`journalOnlyEvidenceReplaysToARowAndDeleteReachesIt`, `lateLearnForADeletedSourceCannotReAddEvidence`, `quarantinedSnapshotKeepsNoRawExcerpt`, `quarantinedUnparseableSnapshotBlanksContexts`, `sharedHintIsNotPromotedWhenItsOnlySourceIsDeleted`, `tornJournalTailDoesNotMergeWithTheNextRecord`) fail 6 of 6 against HEAD and pass against the repair, for 13 of 13 on the repaired source in the isolated classpath.

## Critic round 3 repair (R1, R2, R3, R4)

A second fresh-context critic pass raised four more findings on the round-2 state.
Each was reproduced first with a real-derived spike over the working-tree source; the baseline failures below were produced by compiling the identical spike against the HEAD source (`01a9fff`).

### R2 (HIGH, durability + privacy): the tombstone lived only in the journal and was lost on the next unrelated save

Round 2 recorded the deleted-source tombstone in the journal and in memory, but not in the snapshot.
An unrelated later `learn` calls `save`, which truncates the journal; after a restart the tombstone was gone and a late `learn` for the deleted source re-added its excerpt.

Fix: `save` persists the validated tombstone source keys in the snapshot (`deletedSources`), and `readSnapshot` seeds them on load.
The in-memory set and the journal record remain, so the rejection is durable whether the journal survives or not.

### R1 (HIGH, privacy): a crash residue left the excerpt on disk, and a blank-id tombstone did not strip rows

Two shapes.
A crash between the snapshot write and the journal truncation leaves the snapshot carrying an evidence row whose source the journal has already tombstoned; the excerpt survived because the snapshot was written before the delete.
Separately, `apply` on a blank-id `forget-source` registered the tombstone and returned without stripping, so a row reconstructed from a self-contained evidence line kept the excerpt.

Fix: `apply`'s `forget-source` branch strips the source from EVERY row, and `load` strips every known tombstone's evidence after replay.
When a strip removes something, or replay learns a tombstone the snapshot did not yet carry, `load` rewrites the snapshot so no raw excerpt remains in ANY file, not merely suppressed in memory.

### R3 (MEDIUM, privacy): the quarantine scrub missed whole JSON shapes

`stripExcerpts` only walked `entries[].evidence` and returned the bytes unchanged whenever `entries` was not an array (an object, an unknown shape), so a damaged snapshot in that shape was copied aside with its excerpts intact.

Fix: a recursive scrub removes every `context` value and every `evidence` array at any depth, and the unparseable fallback textually blanks `"context":"..."` values and any residual `"evidence":[...]` block.

### R4 (MEDIUM, correctness + privacy): an edit permanently muted a shared row, then promoted it to a global substitute

`edit` cleared the row's evidence.
A shared row with its contexts dropped is never served via the contextual path, so the edit silently disabled a hint the user can still see in the Learned list; on a baseline that treated empty contexts as contextual, the same edit made the row an ungated global substitute.

Fix: `edit` changes the approved wording only and keeps the contextual evidence, so the row stays served exactly where its stored context overlaps and is not served for text that merely contains the confused token.
`apply`'s `edit` branch matches this.

## Critic round 3 differential evidence

Spikes (gitignored, under `build/gauntlet-memory-only/`):
`R1R2Probe.kt` (real learn/delete bytes, three crash-residue windows), `R3R4Probe.kt` (real-derived damaged shapes and edit gating), `ConcurrencyProbe.kt` (4 coroutines x 80 learns plus a delete).

- R1R2: repair passes 7 of 7; HEAD fails 6 of 7.
- R3R4: repair passes 12 of 12; HEAD fails 4 (three R3 shapes plus the R4 global-substitute check).
- Concurrency 4x80: repair passes 5 of 5.

JUnit: four new regressions added to `CorrectionMemoryPrivacyDurabilityTest.kt` (`deletedSourceTombstoneSurvivesUnrelatedSaveAndRestart`, `crashResidueLeavesNoRawExcerptInAnyFile`, `quarantineScrubRemovesExcerptsInEveryJsonShape`, `editKeepsContextualGatingOnASharedRow`).
Against HEAD the suite reports 10 of 17 failures (all four new regressions plus the six round-2 ones); against the repair it reports 17 of 17 passing.

All spikes and the JUnit suite are compiled fresh over the working-tree source with `kotlinc` and run on a plain JVM classpath; no Gradle, device or network LLM call is made in this tree.

## Critic round 3 status

R1, R2, R3 and R4 are repaired and differentially proven.
The concurrency regression is retained and passing.
The total repaired JUnit suite is 17 tests, all passing; against HEAD, 10 fail.
Remaining outside this worker's ownership: lead runs the real Gradle core and app suites, performs the device learn/delete/restart confirmation, and commits the four owned files (currently uncommitted in the shared tree).

## Critic round 4 repair (N1, N2, N3, T1e, T1g)

A third fresh-context critic pass (156 assertions) left 7 failures. All were reproduced first with the critic's own `build/gauntlet-memory-critic-round3/Falsify3.kt` over the working-tree source; the baseline was that critic run (149 pass, 7 fail). No fifth speculation was introduced: every failure was read off the existing falsifier.

### N1 (privacy, durability): a crash residue left the excerpt in the journal on disk

In the save-to-truncate residue the snapshot already carried the tombstone, so the replay loop skipped the stale `evidence` journal line for the tombstoned source. Skipping it kept the raw excerpt bytes in the journal file until the next mutation, because nothing marked the load dirty and no save truncated the journal.

Fix: `apply` sets a `skippedTombstonedEvidence` flag when it skips an evidence line for a tombstoned source, and `load` treats that flag as a reason to rewrite the snapshot and truncate the journal. Merely opening the store (`entries()` or `hints()`) now removes the excerpt from every file, and a second open is a no-op.

### N2 (privacy): the fallback redaction leaked torn and escaped excerpts

The regex fallback required a closed quote and a balanced `evidence` array. A snapshot torn mid-excerpt, mid-escape or right after the key colon, and an excerpt inside an `evidence` array with no `context` key, all passed through with plaintext intact.

Round-4 fix: `redactExcerptText` was a single iterative `scanString`/`colonValueStart`/`skipBalanced` scanner.

Superseded in round 5: that scanner judged a string to be a key by scan position, so a damaged quote BEFORE the private key desynchronized it and the excerpt leaked again (critic P1, P2, P3). The scanner is deleted. An unparseable file now gets a fixed content-free quarantine instead of a best-effort textual redaction, see the round-5 section.

### N3 (robustness): the nested-group regex overflowed the stack on long input

The nested-bracket alternation in the `evidence` regex caused a `StackOverflowError` at roughly 4000 characters of malformed input.

Round-4 fix: the same iterative scanner replaced the regex, with only a bounded depth counter.

Superseded in round 5: the scanner is deleted along with N2. An unparseable file is no longer scanned at all, so arbitrarily long malformed input cannot overflow the stack by construction.

### T1g (privacy): an unsupported-version snapshot dropped its tombstones

A snapshot with version 2 was quarantined as a whole, and its `deletedSources` were discarded, so a late learn for a deleted source re-added the excerpt.

Fix: the tombstone keys are recovered independently of the entries. Validated string keys survive even when the entries are incompatible, so the late learn is still refused.

### T1e (privacy): a malformed, non-array `deletedSources` silently lost every deletion

A bare-string `deletedSources` was ignored, so a late learn for a deleted source re-added the excerpt.

Fix: recovery is best-effort and never loses a string key. An array contributes each string element and a bare string is itself one key, so the deletion is enforced. A `deletedSources` that is a number, object or boolean has no key to keep: the snapshot is quarantined and the store blocks learning.

Round 5 strengthened this: "fails closed" in round four meant the store was unwritable in memory only, and the block was not durable, so a restart with no mutation lifted it (critic TB4). The block is now a persisted content-free marker, see the round-5 section.

### Tombstone growth (T1f): no arbitrary cap

600 `removeSource` calls produce about 7737 snapshot bytes in about 800 ms, roughly 13 bytes per tombstone. Growth is proportional to the number of deleted notes and linear in time. No cap is applied: evicting a tombstone would silently forget a deletion and let a late enrichment re-add a deleted note's excerpt, which is the exact privacy defect these rounds fixed. A future cap would require a guarantee that no late UID reference can arrive, which is not available today. The trade-off is documented here rather than encoded as a lossy bound.

## Critic round 4 differential evidence

Falsifier: `build/gauntlet-memory-critic-round3/run.sh` over `Falsify3.kt` (gitignored), 156 assertions.

- Baseline (round-3 committed source): 149 pass, 7 fail (N1 D-residue, N2 Q5d/Q5e/Q5f/Q5g, N3 Q8/Q8b, plus the QT stack-overflow family).
- Repair: 156 pass, 0 fail. T1e and T1g `late learn accepted` flip from true to false.

Local store deliverable: `build/gauntlet-memory-only/E2EStoreProbe.kt` runs a real learn, delete, restart, unrelated save and late learn on an on-disk store and passes 11 of 11.

JUnit: five new regressions added (`openingACrashResidueScrubsTheJournalOnDisk`, `unparseableRedactionHandlesTornAndEscapedExcerpts`, `longMalformedExcerptRedactsWithoutStackOverflow`, `unsupportedVersionSnapshotRetainsTombstonesForLateLearn`, `malformedDeletedSourcesStringStillRefusesLateLearn`).
Against the round-3 committed source the five fail and the suite reports 5 of 22 failures; against the repair the suite reports 22 of 22 passing.

Prior suites re-run against the repair with no regression: full harness 34 of 34, critic round-2 harness 14 of 14, R1R2 7 of 7, R3R4 12 of 12, concurrency 4x80 5 of 5.

## Critic round 4 status

N1, N2, N3, T1e and T1g are repaired and differentially proven, with the no-cap decision documented.
N2, N3 and the "fails closed" wording of T1e are superseded by round 5.
The total repaired JUnit suite was 22 tests, all passing; against the round-3 committed source, 5 fail.
Remaining outside this worker's ownership: lead runs the real Gradle core and app suites, performs the device learn/delete/restart confirmation, and commits the owned files (currently uncommitted in the shared tree).
This is evidence from an isolated local source harness, distinct from device acceptance, and is not a self-approval.

## Critic round 5 repair (M1, M2, M3, TB2, TB4, TB6, S8 policy)

A fresh-context critic pass (`build/gauntlet-memory-critic-round4/Falsify4.kt`, 52 assertions) was run against the round-4 committed source `08503d8` before any edit: 52 assertions, 8 fail. The 156-assertion `Falsify3.kt` passed 156 of 156 at the baseline. Every failure was reproduced from the critic's own falsifier at the committed baseline first; no additional speculation was introduced.

The round-4 attempt to repair M1 by making the damaged-JSON scanner smarter was itself the defect: a positional scanner cannot be made trustworthy against adversarial quote damage. It was removed rather than enlarged. The lead set the policy for this round: a file that cannot be parsed gets a FIXED content-free quarantine diagnostic, while a file that does parse is still recursively scrubbed and keeps its vocabulary.

### M1 / P1, P2, P3 (privacy): damaged quotes desynchronized the scanner and leaked the excerpt

The round-4 scanner treated a string as a key only when a colon followed its close, judged from quote scan parity. A missing closing quote on an earlier value, a stray extra quote inside an earlier value, or a stray quote before the `evidence` key all shifted parity, so the `context` key was no longer recognized and `We need teh report.` passed through to disk verbatim.

Fix: no scanner. `stripExcerpts` parses the bytes with `JSONObject`; if that succeeds the document is walked and every `context` value and `evidence` array is removed at any depth, preserving ids, person scope and approved vocabulary. If parsing fails the quarantine receives the fixed constant `UNPARSEABLE_QUARANTINE`, a content-free v1 document with an empty `entries` and a `quarantine` marker. Quote parity and escape handling cannot leak a field that is never textually interpreted.

### N2, N3 superseded by M1

The `redactExcerptText`/`scanString`/`colonValueStart`/`skipBalanced`/`StrSpan` scanner family is deleted. The torn-and-escaped excerpt cases (Q5d to Q5g, S1 to S8) now land in the content-free quarantine because a torn document does not parse. The stack-overflow surface is gone by construction: malformed input of any length is never scanned.

### M2 / TB2 (durability + privacy): recovered tombstones were dropped on a restart with no mutation

Tombstones recovered from an unsupported-version or otherwise incompatible snapshot lived only in memory and in the quarantine copy. The live-path snapshot was deleted, so a restart with no intervening mutation found no file, seeded no tombstone, and a late learn re-added the excerpt.

Fix: `readSnapshot` reports whether the decoded tombstone list and block marker are ALREADY on disk in the canonical shape (`Snapshot.persisted`). `load` sets `tombstoneNeedsPersist = !snapshot.persisted` and rewrites a clean canonical snapshot carrying the recovered tombstones, so the deletion is durable after a single read. A clean open with an already-canonical snapshot stays a no-op, so a second open does not rewrite (critic N1 no-op requirement).

### M3 / TB4 (privacy): a malformed `deletedSources` claimed fail-closed but stayed writable

With `deletedSources` a number, object or boolean, round four set an in-memory flag and quarantined the original. The live path then did not exist on the next start, so the flag was lost and the late learn was accepted: `learn` returned `true` and the excerpt reached the store.

Fix: an unrecoverable deletion-metadata snapshot writes a clean canonical blocked snapshot to the LIVE path carrying any recovered tombstones plus a content-free `recoveryBlocked` marker, and deletes the damaged bytes only after the sanitized copy is verified. `readSnapshot` re-arms `recoveryBlocked` from that marker, and `load` refuses learning while it is set. The refusal therefore survives a restart. A healthy empty store, a legacy store with no `deletedSources` field, and an unsupported-version store with valid tombstones are NOT blocked: only genuinely unrecoverable deletion metadata is (see the policy table below).

Round 6 refined this: "refuses learning" was implemented by conflating adoption with the write gate, so a blocked store could not run deletion cleanup and the marker was read with a coercing `optBoolean`. See the round-6 section.

### TB6 (privacy): an unparseable snapshot that may have carried tombstones accepted a late learn

An unparseable file dropped every byte including any tombstone keys, and the store stayed writable, so a late learn was accepted.

Fix: an unparseable file is treated as unrecoverable deletion metadata: the store is blocked and the content-free marker is persisted, so the late learn is refused after a restart too.

### S8 (policy change): vocabulary from an unparseable file is unrecoverable

The round-4 critic asserted that an unparseable snapshot's vocabulary is preserved in the quarantined copy. Under the authorized policy that assertion encodes the old, unsafe behaviour: retaining the bytes of a blob that cannot be parsed risks retaining the transcript text it may have held, and a damaged blob cannot be trusted to yield the user's real rules.

The critic's `qcase` helper now distinguishes the two policies honestly: a PARSEABLE document must keep its vocabulary (asserted unchanged), an UNPARSEABLE document must keep NO vocabulary (asserted). This is a deliberate contract change, not a fabricated pass, and it is recorded here rather than hidden.

### Recovery policy table

| Snapshot shape | On-disk result | Store writable | Late learn |
| --- | --- | --- | --- |
| Absent (first run) | untouched | yes | accepted |
| v1, `entries` array, no `deletedSources` | untouched | yes | accepted |
| v1, valid tombstones, canonical | untouched (no rewrite) | yes | refused for tombstoned source |
| v1, bare-string `deletedSources` | rewritten canonical | yes | refused for the recovered source |
| Unsupported version, valid tombstones | canonical rewrite with tombstones | yes | refused for tombstoned source |
| Unsupported version, no tombstones | canonical rewrite | yes | accepted |
| Unparseable bytes | content-free diagnostic, blocked marker | no | refused |
| `deletedSources` number/object/bool | content-free blocked marker | no | refused |

Recovery from a blocked store is a deliberate operator action outside this task: remove the corrupted `correction-memory.json` (or its `.corrupt-*` sibling) after confirming no deleted-note excerpt is needed. Nothing in this code lifts the block automatically.

## Critic round 5 differential evidence

Baseline source: the round-4 commit `08503d8` (`git show 08503d8:.../CorrectionMemory.kt` into `build/gauntlet-memory-only/r5-head-src/pkg/`), compiled fresh with the round-4 `Journal.kt`.

- `Falsify3` (156 assertions): baseline 156 pass / 0 fail, repair 156 pass / 0 fail. No regression.
- `Falsify4` (52 assertions): baseline 44 pass / 8 fail, repair 52 pass / 0 fail.
  - Baseline failures: P1, P2, P3 (parity leaks), TB2 (restart drop), TB4 number/object/boolean (learn accepted while it claimed fail-closed), and S8 (old policy asserting unparseable vocabulary preserved).
  - Repair: all pass, S8 now asserts the deliberate content-free policy.

JUnit `CorrectionMemoryPrivacyDurabilityTest`: five new regressions added (`damagedQuoteBeforeThePrivateKeyStillLeavesNoExcerpt`, `recoveredTombstonesSurviveRestartWithoutAnyMutation`, `malformedDeletedSourcesValueRefusesLearningAndStaysBlocked`, `unparseableSnapshotCarryingTombstonesRefusesLearning`, `unparseableQuarantineIsContentFree`). Against the round-4 baseline these five fail; against the repair the suite reports 27 of 27 passing.

Prior suites re-run against the repair with no regression: full harness 34 of 34, critic round-2 harness 14 of 14, R1R2 7 of 7, R3R4 12 of 12, concurrency 4x80 5 of 5, E2E store 11 of 11.

## Critic round 5 status

M1 (with P1, P2, P3), M2 / TB2, M3 / TB4, TB6 and the S8 policy are repaired and differentially proven. N2 and N3 are resolved by deletion of the scanner they lived in. `Journal.kt` needed no change (byte-identical to HEAD).
Remaining outside this worker's ownership: lead runs the real Gradle core and app suites, performs the device learn/delete/restart confirmation, and commits the owned files (currently uncommitted in the shared tree).
This is evidence from an isolated local source harness, distinct from device acceptance, and is not a self-approval.

## Critic round 6 repair (N1, N2, N3, N4)

A fresh-context critic pass (`build/gauntlet-memory-critic-round5/Falsify5.kt`, 42 assertions) was run against the round-5 committed source `21e37db` before any edit: 42 assertions, 3 fail. The 156-assertion `Falsify3.kt` and the 52-assertion `Falsify4.kt` passed at the baseline. Every failure was reproduced from the critic's own falsifier at the committed baseline first; no additional speculation was introduced.

The round-5 blocked-store repair conflated two different authorities and read its marker with a coercing accessor. Round 6 separates them and fixes the read and the write ordering.

### N1 (privacy, durability): a blocked store permanently retained a journal excerpt and could not delete

Round 5 gated `removeSource` on `writable`, and `writable` was false for a blocked store, so the operator could not forget a deleted note: the journal evidence line with the raw excerpt stayed on disk forever, and a later open replayed it. Adoption and deletion were the same switch, so refusing new learning also refused the one action that removes private data.

Fix: adoption and deletion are separate fields. `privacyEnabled` governs `learn` (false while the store is blocked or un-preservable). `removeSource` is governed by the deletion authority: it forgets the source, journals the tombstone, strips the excerpt from every row, and saves even while blocked, so the deletion is durable without re-enabling learning. On the transition into a blocked state the journal is scrubbed and removed from the live path (`quarantineJournalFile`), and `load` never replays an untrusted journal (`journalTrusted`). Every file, including the `.corrupt-` journal, is excerpt-free.

### N2 (privacy): the blocked marker was coerced, so a damaged marker silently lifted the block

`readSnapshot` read the marker with `optBoolean("recoveryBlocked", false)`. A damaged marker of `1`, `"yes"`, an object or an array was coerced to false, so the block lifted and a late learn was accepted. The critic's exact matrix is `true`, `"true"`, `"TRUE"`, `1`, `"yes"`, `{}`, `[true]`, `false`, `null`.

Fix: presence-based typing. Any present marker other than boolean `false` or JSON `null` blocks, and the block survives a restart. Only boolean `false` and `null` leave the store unblocked.

### N3 (privacy, robustness): a canonical blocked store quarantined itself on every open

A blocked store whose live snapshot is the canonical blocked document re-quarantined on each open, producing 9 `.corrupt-` files after 8 opens and rewriting the snapshot every time.

Fix: a canonical blocked store is recognized as a stable terminal state (a v1 document with an EMPTY `entries` array and the marker present) and takes a read-only path: no quarantine, no rewrite, stable file count. A blocked store never carries live rows, so an empty `entries` is the correct discriminator. A malformed document that still parses but carries live rows is NOT canonical and is still quarantined.

### N4 (privacy): the blocked transition unlinked before it wrote, so a crash left a fresh unblocked store

`quarantineSnapshot` removed the original snapshot, and only afterward did `readSnapshot` write the blocked document. A crash in that window left no snapshot at all, so the next open saw a fresh, unblocked store and accepted a late learn (the critic's W1 residue).

Fix: the blocked document is written to the live path with the durable marker as the replacement, and the transition never leaves the store with no marker. The sanitized quarantine is verified before the damaged bytes are superseded. A blocked store is `loaded = true` (it is a legitimate state, not corruption) and `writable = true`, so it refuses learning but can still run deletion cleanup and remain stable. `readSnapshot` was verified not to unlink the original without a verified replacement.

### Recovery authority

| State | journalTrusted | privacyEnabled (adopt) | writable (write) | delete works |
| --- | --- | --- | --- | --- |
| Healthy v1 store | yes | yes | yes | yes |
| Canonical blocked store | no | no | yes | yes |
| Malformed `deletedSources` with live rows | no (scrubbed) | no | yes | yes |
| Unparseable snapshot | no (never replayed) | no | yes once the blocked doc is written | yes |
| Un-preservable snapshot | no | no | no | no |

The last row is the fail-closed case: if neither the quarantine nor the blocked document can be written, `learn` is refused and the journal is scrubbed as far as possible; the operator's known work is never silently destroyed. Recovery from a blocked store remains a deliberate operator action outside this task.

## Critic round 6 differential evidence

Baseline source: the round-5 commit `21e37db` (`git show 21e37db:.../CorrectionMemory.kt` into `build/gauntlet-memory-only/r6-head-src/pkg/`), compiled fresh with the round-5 `Journal.kt`.

- `Falsify3` (156 assertions): baseline 156 pass / 0 fail, repair 156 pass / 0 fail. No regression.
- `Falsify4` (52 assertions): baseline 52 pass / 0 fail, repair 52 pass / 0 fail. No regression.
- `Falsify5` (42 assertions): baseline 39 pass / 3 fail, repair 42 pass / 0 fail.
  - Baseline failures: T5 (damaged marker coercion), D malformed-deletedSources (delete while blocked left the journal excerpt), D unparseable (same). The B1 INFO `quarantine files after 8 opens` was 9 at baseline and is 1 at the repair (N3).

JUnit `CorrectionMemoryPrivacyDurabilityTest`: five new regressions added (`deleteWhileBlockedScrubsEveryFileIncludingQuarantine`, `damagedBlockedMarkerStillBlocksAcrossRestart`, `canonicalBlockedStoreReopenIsANoOp`, `blockedTransitionIsDurableAndContentFree`, `learnDamageOpenDeleteRestartEndToEnd`). Against the round-5 baseline four of the five fail; against the repair the suite reports 32 of 32 passing. `blockedTransitionIsDurableAndContentFree` passes at baseline too: it asserts the steady-state blocked document that round 5 already wrote, while the N4 crash-window ordering is probed by the critic's W1 residue INFO rather than a steady-state assertion. This is stated here rather than counted as a repaired failure.

Prior suites re-run against the repair with no regression: full harness 34 of 34, critic round-2 harness 14 of 14, R1R2 7 of 7, R3R4 12 of 12, concurrency 4x80 5 of 5, E2E store 11 of 11.

## Critic round 6 status

N1, N2, N3 and N4 are repaired and differentially proven. `Journal.kt` needed no change (byte-identical to HEAD); the `CorrectionMemory` journal path is derived from `dir`, so no accessor was added to the utility.
Remaining outside this worker's ownership: lead runs the real Gradle core and app suites, performs the device learn/delete/restart confirmation, and commits the owned files (currently uncommitted in the shared tree).
This is evidence from an isolated local source harness, distinct from device acceptance, and is not a self-approval.

## Critic round 7 repair (N4, the real fault)

Round 6 claimed the N4 ordering fix, but an independent round-7 critic with live fault injection showed the claim was wrong. The round-6 `quarantineSnapshot` still unlinked the damaged original at the delete line, and the blocked-document write afterwards was wrapped in `runCatching`, so its failure was silent. When the atomic write's temp path was blocked, the original had already been removed and no marker was written: a restart read a fresh, unblocked store and the journal replay resurrected the excerpt. The round-6 comment claiming the original was never unlinked before the replacement contradicted the helper.

### Exact fault (reproduced first)

`build/gauntlet-memory-critic-round6/Falsify6.kt` W1b: write a damaged live-rows snapshot, then create a NON-EMPTY directory at `correction-memory.json.tmp` so `writeTextAtomic`'s `FileOutputStream(tmp)` throws `FileNotFoundException`. Baseline result at round-5 `21e37db`: the original is gone, files `[correction-memory.json.tmp]`, and `learn accepted=true` after the fault is cleared. Two N4 assertions FAIL.

A minimal spike of the primitive confirmed the mechanism: `FileOutputStream(<non-empty directory>)` throws, `writeTextAtomic` throws (it does not silently succeed), the caller's `runCatching` swallowed it, and the original had been deleted at the earlier line.

### Fix

- `writeBlockedDoc` writes the blocked document and then READS IT BACK and compares by content. A swallowed exception or a rename that did not land is now observable, not assumed.
- Ordering: the damaged bytes are read, the sanitized quarantine copy is taken WITHOUT unlinking, then the blocked document is written and verified. The original is superseded only on the non-blocked quarantine path (the sanitized copy stands in for it) or left in place when the marker could not be made durable. On the blocked path the verified blocked document IS the live file, so nothing is unlinked.
- Fail closed: if the blocked marker cannot be made durable, `loaded` is false, so `writable` is false (no later write overwrites the operator's only copy) and `privacyEnabled` is false (learning stays refused). The original remains on disk and a restart re-reads and re-blocks it. The `!preserved` escalation from round 4 is retained.
- `quarantineSnapshot` gained an `unlinkOriginal` parameter (default true for the pure preservation path).

### Differential against the current HEAD `eae339a`

The lead committed a round-six core and app pass as `eae339a` while this worker's round-7 edits stayed in the working tree. Re-running the exact falsifiers with the baseline sources pulled from the current HEAD `eae339a` (its `CorrectionMemory.kt` plus its `Journal.kt`, compiled fresh) reproduces the same fail-first and confirms the repair:

- `Falsify6` against `eae339a`: `SUMMARY6 pass=34 fail=2`. The two FAIL lines are the N4 fault-injection assertions: `original snapshot is not unlinked first` (files show the original gone, only `correction-memory.json.tmp`) and `after the failed blocked write and a restart the block is not lifted` (`learn accepted=true`). Against the repair the same harness reports `SUMMARY6 pass=36 fail=0`.
- JUnit `CorrectionMemoryPrivacyDurabilityTest` against `eae339a`: `Tests run: 33, Failures: 1` at `CorrectionMemoryPrivacyDurabilityTest.kt:739` (`blockedWriteFailureKeepsOriginalAndStaysRefused`). Against the repair: `OK (33 tests)`.
- `Falsify3` 156/0, `Falsify4` 52/0, `Falsify5` 42/0, `Falsify6` 36/0 against the repair; no FAIL lines in any result file.

So the empty-marker `false` line is an INFO in both trees (`blocked=false`, excerpt on disk `true`), and the N4 fault is the only detection that differs between `eae339a` and the repair.

### Honest expectation correction in the critic harness

`Falsify6.kt`'s N2 block asserted `!everything(d2).contains(EX2)` for every marker value, including boolean `false`. That contradicts the block's own `expectBlocked` policy, which correctly treats `false` and `null` as UNBLOCKED. When the store is unblocked, the live-rows document is a legitimate store and its excerpt is expected to remain. The assertion was restricted to markers that block. This is a harness expectation fix, not a disable: the `marker=false` line already FAILED on the round-5 baseline with the same predicate, so it was never a detection this repair regressed.

The marker read is unchanged and matches its documentation: only boolean `false` and JSON `null` leave the store unblocked; every other present value blocks. The unused `markerPresent` local from round 5 was removed.

## Critic round 7 differential evidence

Baseline source: the round-5 commit `21e37db`, compiled fresh with the round-5 `Journal.kt`.

- `Falsify3` (156 assertions): baseline 156 pass / 0 fail, repair 156 pass / 0 fail. No regression.
- `Falsify4` (52 assertions): baseline 52 pass / 0 fail, repair 52 pass / 0 fail. No regression.
- `Falsify5` (42 assertions): baseline 39 pass / 3 fail, repair 42 pass / 0 fail.
- `Falsify6` (36 assertions): baseline 15 pass / 22 fail, repair 36 pass / 0 fail. The two N4 fault-injection assertions are in the baseline's 22 failures (its earlier assertions abort early at the fault); at the repair W1b passes and W1c/W1d remain PASS/INFO.

JUnit `CorrectionMemoryPrivacyDurabilityTest`: one new regression, `blockedWriteFailureKeepsOriginalAndStaysRefused`, injects the non-empty `.tmp` directory fault and asserts the original survives byte for byte and the reopen still refuses learning. Against the round-5 baseline the suite reports 33 run / 5 failures (the five round-6 and round-7 regressions); against the repair it reports OK, 33 of 33.

Prior suites re-run against the repair with no regression: full harness, critic round-2, R1R2, R3R4, concurrency 4x80, E2E store all pass.

## Critic round 7 status

The real N4 fault is repaired and proven by live fault injection. N1, N2 and N3 remain repaired and independently passing. `Journal.kt` needed no change (byte-identical to HEAD); the shared atomic-write helper in `Json.kt` was not modified (the verification is done at the call site), and no file outside this worker's ownership was touched.
Remaining outside this worker's ownership: lead runs the real Gradle core and app suites, performs the device learn/damage/delete/restart confirmation, and commits the owned files (currently uncommitted in the shared tree).
This is evidence from an isolated local source harness, distinct from device acceptance, and is not a self-approval.

## Critic round 8 (N4b and N5/U2)

Round 7 fixed the BLOCKED transition but left two related removals-before-replacement windows. Both are now closed by one universal rule.

### Defects

- N4b (inspection): the `!preserved` escalation could still write the blocked document in place of an original whose sanitized copy was never verified, so "failed copy verification" was not actually fail-closed against overwriting the only copy.
- N5/U2 (executed, `build/gauntlet-memory-critic-round7/Falsify7.kt`): the NON-blocked quarantine branch ran `snapshotFile.delete()` and only then relied on `load`'s later `save` to write the canonical snapshot. When that canonical rewrite failed (a NON-EMPTY `correction-memory.json.tmp` directory blocks the atomic rename), the recovered tombstone was lost: `snapshot still present=false`, `tombstone survived restart=false`, and a late `learn` for the deleted source re-added the excerpt.

### Fix (universal rule)

The live snapshot is now ONLY ever replaced by an atomic, verified write, never unlinked first, on either branch.
- `readSnapshot` no longer contains any `snapshotFile.delete()`: the non-blocked `snapshotFile.delete()` branch is deleted entirely.
- A single `writeVerified(snapshotFile, replacement)` performs the atomic replacement: `blockedDocument` for the blocked path, `canonicalDocument` (version 1, tombstones, no marker) for the non-blocked quarantine path. The quarantined snapshot is superseded by that atomic write, not by an unlink.
- Fail closed on ANY un-verified state: `if (!preserved || !replaced)` returns `loaded=false`, `recoveryBlocked=true`, `persisted=false`, `journalTrusted=false`. The original stays on disk byte-equal, the store is neither writable nor able to adopt learning, and a later start retries and recovers the tombstone.
- `quarantineSnapshot` lost its `unlinkOriginal` parameter (no other caller and no legitimate deletion remained); it only writes a verified sanitized copy aside. The `load`-path `save()` is left as the ordinary mutation writer, reachable only when `writable` is true.
- Journal privacy cleanup (`quarantineJournalFile`) now runs regardless of the replacement outcome and returns true only when the live journal is actually removed, so the raw excerpt never lingers on the live path even in the fail-closed state.

### Selective failure seam

`CorrectionMemory`'s constructor takes one injectable seam, `writeLive: suspend (File, String) -> Boolean`, defaulting to `writeVerifiedOnDisk` (atomic write plus read-back equality). A test can force exactly the live-snapshot replacement to report failure without touching disk while every other write stays healthy. This is the smallest exposed hook that exercises the real recovery path, not a comments-only claim and not a generic IO framework.

### Round 8 differential evidence

Reproduce U2 first, then repair:
- `Falsify7` against the production tree before this change (`34e1104`): `SUMMARY7 pass=26 fail=1`, the FAIL being `U2 recovered tombstone survives a failed canonical rewrite (non-blocked quarantine)` with `tombstone survived restart=false`.
- `Falsify7` against the repair: `SUMMARY7 pass=27 fail=0`.
- `Falsify3` 156/0, `Falsify4` 52/0, `Falsify5` 42/0, `Falsify6` 36/0 retained against the repair.
- JUnit `CorrectionMemoryPrivacyDurabilityTest`: two new tests, `failedCanonicalReplacementKeepsOriginalAndTombstone` (U2, recovers the tombstone after a failed replacement) and `unverifiedLiveReplacementNeverOverwritesOriginal` (N4b, the original survives the failed replacement). Against the pre-change baseline `34e1104` the suite reports 35 run / 2 failures (both new tests); against the repair it reports OK, 35 of 35.

`Journal.kt` and `Json.kt` remain byte-identical to HEAD; the atomic-write helper is unchanged and the verification lives at the `CorrectionMemory` call site. This is isolated local-harness evidence, distinct from device acceptance, and is not a self-approval.
