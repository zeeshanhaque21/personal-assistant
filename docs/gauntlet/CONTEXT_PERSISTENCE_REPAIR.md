# Context persistence repair: stale queue upserts, geocode backfill, freshness, accuracy and schema seams

## Scope

Owner: `fix/gauntlet-context-persistence` builder for the reviewed context-persistence repair.
This worktree: `/Users/zeeshanhaque/.cowfs/mnt/base/.treehouse/personal-assistant-4ce813/3/personal-assistant`.
Owned paths: `NotesRepositoryImpl.kt`, `ProcessingQueueImpl.kt`, `NoteBuddyCore.kt`, `store/NoteStore.kt`, `ui/note/NoteDetailScreen.kt`, `domain/Model.kt` (read-only helpers only), `NoteBuddyApp.kt` and the two `ServicesProvider.kt` connectivity bridges, new uniquely named tests, and this report.
Not touched: `RecordingContextProvider.kt` and `NativeReverseGeocoder.kt` (provider builder), firmware context schema field (firmware builder), LLM backend (enrichment builder).
The domain `RecordingContext` type gained read-only helpers only; no persisted field or schema changed.
`NoteCodec.CONTEXT_VERSION` is a codec-owned wire/persist version, deliberately not a domain field (that field is firmware-owned).

## Reproduced defects (source-inspected, then pinned by tests)

Round one, all reproduced before repair and guarded by `ContextPersistenceRegressionTest`.

D1, stale whole-note queue upserts erase a context address (critical).
`ProcessingQueueImpl.process(uid)` read `val note = notes.find(uid)` once and then wrote `notes.upsert(note.copy(status = ...))` at every stage.
When reverse geocoding merged an address into the live note between that read and the READY write, the READY upsert wrote the stale snapshot whole and erased the address.
The same shape could erase a concurrent title, tag, speaker or review edit.

D4, coordinate quantization invented a location accuracy (high).
`NoteStore.compactWire` computed `effectiveAccuracy = maxOf(ctx.accuracyMeters ?: 0.0, quantized)`, so a fix with no measured accuracy arrived on the wire carrying a fabricated 0-11 m number derived from 4 dp coordinate rounding.

D2, no retry or backfill after a failed geocode (high).
`enrichAddressInBackground` fired once on transfer or recording completion.
If the geocoder failed or the device was offline at that moment, the frozen fix kept no address and nothing retried it, so the address was lost for good. This is the offline-completion requirement of Gate C8.

D3, freshness measured at view time rather than recording start (medium).
`ContextCard` used `now = System.currentTimeMillis()` and `ctx.isStale(now)`, so a fix that was already old when the note was recorded could be shown as current just because the user opened the note soon after. Gate C4 requires an old fix to stay identifiable as old relative to its recording.

Round two, driven by the independent critic of candidate `963fcf0`.

R1, mid-run edits clobbered by a flag, not by the actual transcript (critical).
The first-round merge decided keep-vs-replace from the coarse `reviewDirty` flag.
A speaker rename, a correction decision, or a completed review that landed during SUGGEST did not always set that flag, so the run's machine transcript replaced the user's approved one.

R2, nested-lock deadlock in the refresh path (critical).
`markReviewRefreshed` took the repository mutex and then called a lock-taking helper. Kotlin `Mutex` is non-reentrant, so the refresh-after-enrichment path deadlocked the queue worker.

R3, the review/mutate paths still wrote whole snapshots (high).
`reviewCorrection`, `acceptAllCorrections`, `editTranscriptTurn`, `finishTranscriptReview` and `setTitle` read a note then wrote it back whole, so an address merged by a slow geocode between the read and the write was erased.

R4, no persisted schema version and no explicit location revocation (high).
A future/forged context object was decoded with today's field meanings, and a clock-only update could not tell the receiver to drop a stale fix.

R5, unbounded backfill with no network trigger (medium).
The backfill had no per-sweep cap, no stop-on-offline, no cancellation check, and only ran at bootstrap, so a device that was offline at launch never retried.

R6, a fix with no start/sync time was treated as fresh (medium).
`isStale()` fell back to the fix as its own anchor, so an unjudgeable age was reported as current instead of unknown.

R7, a raw throwable message could be persisted (medium).
An unexpected pipeline failure could surface a file path, key or transcript fragment in the note's error field.

## Repairs

D1 and R3 repair, one lock-held read-modify-write.
`NotesRepositoryImpl` gained `upsertStatus(uid, transform)`, which re-reads the CURRENT retained note under the repository mutex, applies the transform to it, saves, and returns the result. It returns null when the note is gone, so a delete always wins and a late pipeline step can never resurrect it.
Every queue write routes through it: TRANSCRIBING, DIARIZING, the READY transcript write, SUGGESTING, the READY-on-failure write, and `fail`.
The review and title paths (`reviewCorrection`, `acceptAllCorrections`, `editTranscriptTurn`, `finishTranscriptReview`, `setTitle`) now re-read `requireNote` inside `reviewLock` and route through `upsertStatus`/`apply`, so they operate on the current note and never write a stale snapshot.
`applyNearbyAddress` additionally refuses a target whose fix changed or that already has an address.
Correction-memory learning was moved outside the repository lock because it is IO and must not extend the critical section.

R1 repair, revision-based merge.
`NotesRepositoryImpl.transcriptRevision(Transcript?)` is a companion helper that hashes the transcript's user-visible content (text, segments, speaker labels and identities, review decisions).
`process` and `resuggest` pin a run revision and store it under the lock in `runRevisions`; `merge` compares the CURRENT transcript's revision to the run-input revision.
Because the comparison is on the actual content, a rename or a rejection that never touched `reviewDirty` still wins.
The refresh pass after a mid-run edit re-runs enrichment but is passed `preserveTranscript = true`, so it folds the edit into the title, summary and actions while never replacing the user's transcript with the stale machine one. The refresh seeds its own run revision, so it cannot recurse unboundedly.

R2 repair, no nested locks.
`markReviewRefreshed` now uses the lock-taking `upsertStatus` instead of taking the mutex itself and calling another lock-taking method, so the non-reentrant mutex is never acquired twice. `QueueMergeRevisionTest.refreshAfterEnrichmentDoesNotDeadlock` exercises the exact path.

R4 repair, versioned wire and explicit clear.
`NoteCodec.CONTEXT_VERSION = 1`. `compactWire` writes `contextVersion` and, for a clock-only context, an explicit `clearLocation`, and it omits coordinates when the fix was revoked.
The persisted decode `recordingContextFrom` is the ONE path that honours the version: a missing version is legacy (0) and still decodes, but a non-integer, negative, or newer-than-current version is rejected wholesale (the context reads as absent) rather than decoded with today's meanings.
The bare wire mapping `recordingContextObject` stays non-null and policy-free, because it maps a payload the sender already validated; the reviewer's nullable-return suggestion was reverted because it broke the shared device-wire contract (`RecordingContextWireTest`) for no security gain.

D2 and R5 repair, a bounded, cancellable, network-triggered backfill.
The sweep was extracted to an internal top-level `sweepPendingAddresses(notes, maxPerSweep, geocode)` so it is JVM-testable.
It attempts at most `BACKFILL_MAX_PER_SWEEP = 25` notes per sweep, stops early on the first lookup that returns nothing (offline), checks `currentCoroutineContext().ensureActive()` between notes (cooperative cancellation), and wraps each lookup in `runCatching` so one IO failure cannot crash the app.
It is single-flight via `addressBackfillLock`/`addressBackfillRunning`, and it runs from `bootstrap` and now also from a real connectivity trigger: `NoteBuddyCore.onNetworkAvailable()` is wired to `ConnectivityManager.registerDefaultNetworkCallback` through `ServicesProvider.onNetworkAvailable` (a live bridge; a demo no-op).
`applyNearbyAddress` refusing a deleted note already guarantees a deleted note is never resurrected.

D3 and R6 repair, recording-anchor freshness with an explicit unknown.
`RecordingContext.recordingAnchorMs()` prefers the real recording start (`startedAtUtcMs ?: contextSyncedAtUtcMs ?: locationFixUtcMs`).
`isStale()` measures against that anchor, so a fix already old at recording start stays old.
When a fix exists but no start/sync time survived, `isStale()` reports false (do not claim stale) and `fixAgeUnknown` is true, so the caller shows uncertainty instead of a false "current".

D4 repair, honest unknown accuracy.
`compactWire` raises only a MEASURED accuracy to the 4 dp quantization floor and leaves the field absent when the phone reported none.
A companion test pins that a measured 3 m fix is sent strictly above 3 m and within the bounded trimming error, so the earlier "greater-or-equal twice" tautology cannot pass vacuously.

R7 repair, privacy-safe failure message.
An unexpected pipeline failure is wrapped in an internal `PipelineFailure(userMessage, cause)`; only the fixed user-facing text ("Processing failed. Try again.") is persisted, never the raw throwable message.
`QueueMergeRevisionTest` injects a hostile message (path, key and transcript text) and asserts none of it reaches `note.json`.

Test seams.
`ProcessingQueueImpl` gained narrow, production-null test seams (`sttFactory`, `diarize`, `suggester`, `voiceExtract`) and a nullable `context`, so the real queue loop can be driven end to end in a JVM test without an Android Context or model files. Production behaviour is unchanged when the seams are null.

## Verification

Exact Gradle recipe used, from `app/android`, with `--max-workers=1`.
`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk ./gradlew :core:testDebugUnitTest ... --console=plain`.

Focused fail-first, then full suite.
`QueueMergeRevisionTest` = 5 tests: mid-run speaker rename preserved, mid-run correction decision preserved, refresh-after-enrichment does not deadlock, address merged mid-run preserved, hostile failure message not persisted. All pass.
`ContextProtocolSeamTest` = 9 tests: current/persisted version advertised, compact wire versioned and within the 240-byte ATT budget, legacy decodes, future/non-integer/negative rejected, stored decode refuses future and accepts current/legacy, locationless context is an explicit clear, a real fix is not a clear. All pass.
`RepositoryLockPreservationTest` = 5 tests: setTitle preserves an earlier address, a correction decision preserves an earlier address, the address merge preserves an earlier user title, a late write after delete does not resurrect, `markReviewRefreshed` does not deadlock and refuses a deleted note. All pass.
`AddressBackfillSweepTest` = 4 tests: offline sweep stops then recovers when the network returns, the sweep is capped, a deleted note is never resurrected, already-addressed/locationless notes are skipped. All pass.
`RecordingAnchorPreferenceTest` = 8 tests: start preferred over sync over fix, no anchor for a context-less note, old-at-start is stale, fresh-at-start is not, fix with no start/sync is unknown and not stale, locationless is neither. All pass.
`ContextPersistenceRegressionTest` = 6 tests, extended with the exact accuracy-floor assertion. All pass.

Full `:core:testDebugUnitTest` = 357 tests, 0 failures, 0 errors, 2 skipped (was 326 before round two; the 31 new tests are the five files above).
`:app:compileLiveDebugKotlin` and `:app:compileDemoDebugKotlin` both build clean, so the UI freshness change and the connectivity bridge compile in both flavors.

## Not verified here (limits)

No device, serial or shared hardware was used, and none is claimed.
The queue-loop tests drive the real `ProcessingQueueImpl` worker through injected seams, but not the real on-device STT/diarizer models.
Actual offline geocoding on the Pixel, real location permission denial, and BLE transport of the versioned/clear context remain physical gates for the lead.
The `RecordingContextProvider` listener-leak and coarse-permission classification findings belong to the provider builder and are not addressed here.
The firmware handling of a `clearLocation`/newer `contextVersion` on the device side belongs to the firmware builder; this change only makes the phone emit the version and the revocation.
Two `notes.upsert` callers outside the queue are left unchanged: `PhoneRecorder.kt:126` (a fresh RECORDING note at capture start) and `ActionRunnerImpl.kt:66` (action state), neither on the reviewed defect path; `ActionRunner` is a lead-owned follow-up.
The domain `Model.kt` integration seam for a persisted `contextVersion` field remains firmware-owned; the codec carries the version without it.
The `rememberSpeakerVoice` clearing path was inspected; the existing revision check plus the under-lock re-read and the `NoteChange` guard already veto a clear that lands during recompute, and `SpeakerConsentRaceSpikeTest` does not reproduce a defect, so no change was made there to avoid weakening the reviewed safeguard.

## Files changed

`app/android/domain/src/main/kotlin/app/notebuddy/domain/Model.kt` (anchor freshness, `fixAgeUnknown`).
`app/android/core/src/main/kotlin/app/notebuddy/core/notes/NotesRepositoryImpl.kt` (`upsertStatus`, `transcriptRevision`, lock-held review/mutate paths).
`app/android/core/src/main/kotlin/app/notebuddy/core/queue/ProcessingQueueImpl.kt` (revision-based merge, deadlock fix, test seams, privacy-safe failure).
`app/android/core/src/main/kotlin/app/notebuddy/core/NoteBuddyCore.kt` (bounded, cancellable, network-triggered backfill; `sweepPendingAddresses` seam).
`app/android/core/src/main/kotlin/app/notebuddy/core/store/NoteStore.kt` (`CONTEXT_VERSION`, `clearLocation`, version-gated persisted decode, honest accuracy).
`app/android/app/src/main/kotlin/app/notebuddy/ui/note/NoteDetailScreen.kt` (anchor freshness and unknown-age fallback).
`app/android/app/src/main/kotlin/app/notebuddy/NoteBuddyApp.kt` and the demo/live `ServicesProvider.kt` (connectivity callback to `onNetworkAvailable`).
`app/android/core/src/test/kotlin/app/notebuddy/core/queue/QueueMergeRevisionTest.kt` (new, 5 tests).
`app/android/core/src/test/kotlin/app/notebuddy/core/store/ContextProtocolSeamTest.kt` (new, 9 tests).
`app/android/core/src/test/kotlin/app/notebuddy/core/notes/RepositoryLockPreservationTest.kt` (new, 5 tests).
`app/android/core/src/test/kotlin/app/notebuddy/core/AddressBackfillSweepTest.kt` (new, 4 tests).
`app/android/core/src/test/kotlin/app/notebuddy/core/notes/RecordingAnchorPreferenceTest.kt` (new, 8 tests).
`app/android/core/src/test/kotlin/app/notebuddy/core/notes/ContextPersistenceRegressionTest.kt` (extended accuracy-floor assertion).
