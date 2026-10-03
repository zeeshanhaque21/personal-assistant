# Correction memory privacy and durability repair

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
