# Context persistence repair: stale queue upserts, geocode backfill, freshness and accuracy

## Scope

Owner: `fix/gauntlet-context-persistence` builder for the reviewed context-persistence repair.
This worktree: `/Users/zeeshanhaque/.cowfs/mnt/base/.treehouse/personal-assistant-4ce813/3/personal-assistant`.
Owned paths: `NotesRepositoryImpl.kt`, `ProcessingQueueImpl.kt`, `NoteBuddyCore.kt`, `store/NoteStore.kt`, `ui/note/NoteDetailScreen.kt`, new uniquely named tests, and this report.
Not touched: `RecordingContextProvider.kt` and `NativeReverseGeocoder.kt` (owned by the provider builder), firmware context schema (owned by the firmware builder), LLM backend (owned by the enrichment builder), and the domain schema version owned by the firmware worker.
The domain `RecordingContext` type gained read-only helpers only; no persisted field or schema changed.

## Reproduced defects (source-inspected, then pinned by tests)

All four defects were reproduced before repair and are guarded by `ContextPersistenceRegressionTest`.

D1, stale whole-note queue upserts erase a context address (critical).
`ProcessingQueueImpl.process(uid)` read `val note = notes.find(uid)` once and then wrote `notes.upsert(note.copy(status = ...))` at every stage.
When reverse geocoding merged an address into the live note between that read and the READY write, the READY upsert wrote the stale snapshot whole and erased the address.
The same shape could erase a concurrent title, tag, speaker or review edit.
Reproduction: `theRawWholeNoteUpsertShapeErasesAnAddressAndIsWhyTheFixExists` performs the old pattern with the real repository and asserts the address is gone.
The exact production sequence is covered by `aGeocodeCompletingMidPipelineSurvivesTheReadyWriteAndADeletedNoteIsNotResurrected`.

D4, coordinate quantization invented a location accuracy (high).
`NoteStore.compactWire` computed `effectiveAccuracy = maxOf(ctx.accuracyMeters ?: 0.0, quantized)`, so a fix with no measured accuracy arrived on the wire carrying a fabricated 0-11 m number derived from 4 dp coordinate rounding.
Reproduction: `anUnknownAccuracyFixDoesNotInventAMeterFigureOnTheWire` asserts the accuracy field is absent when the phone reported none.
`aMeasuredAccuracyIsRaisedToTheQuantizationFloorButNeverInvented` confirms a real 3 m measurement is still raised to the trim floor and never advertised finer than the wire.

D2, no retry or backfill after a failed geocode (high).
`enrichAddressInBackground` fired once on transfer or recording completion.
If the geocoder failed or the device was offline at that moment, the frozen fix kept no address and nothing retried it, so the address was lost for good.
This is the offline-completion requirement of Gate C8.

D3, freshness measured at view time rather than recording start (medium).
`ContextCard` used `now = System.currentTimeMillis()` and `ctx.isStale(now)`, so a fix that was already old when the note was recorded could be shown as current just because the user opened the note soon after.
Gate C4 requires an old fix to stay identifiable as old relative to its recording.

## Repairs

D1 repair, a lock-held read-modify-write.
`NotesRepositoryImpl` gained `upsertStatus(uid, transform)`, which re-reads the CURRENT retained note under the repository mutex, applies the transform to it, saves, and returns the result.
It returns null when the note is gone, so a delete always wins and a late pipeline step can never resurrect it.
Every queue write now routes through it: TRANSCRIBING, DIARIZING, the READY transcript write, SUGGESTING, the READY-on-failure write, and `fail`.
`ProcessingQueueImpl.merge` now takes the current note as its base and judges keep-transcript, user title, manual tags and action state against it, so a concurrent edit or a merged address is never overwritten.
Correction-memory learning was moved outside the repository lock because it is IO and must not extend the critical section.

D2 repair, a bounded opportunistic backfill.
`NoteBuddyCore` gained `backfillPendingAddresses`, run once from `bootstrap` after the index loads, on the engine scope, so it never blocks the queue, a transfer or an ACK.
It sweeps notes that have a frozen fix and no address, retries the geocode one at a time, and applies the result through the existing `applyNearbyAddress` guard.
Each entry is wrapped in `runCatching`, so an offline IO failure cannot crash the app.
`applyNearbyAddress` refuses a missing uid, so a deleted note is never recreated, and the sweep is single-flight so repeated triggers are a no-op.

D3 repair, recording-anchor freshness.
`RecordingContext` gained `recordingAnchorMs()` and a no-argument `isStale()` that measures against the recording anchor instead of the viewing clock.
`ContextCard` uses the anchor form, so an old fix stays labelled old.
The previous `isStale(nowMs)` overload is retained, so existing wire and codec tests keep their exact meaning.

D4 repair, honest unknown accuracy.
`compactWire` now raises only a MEASURED accuracy to the quantization floor and leaves the field absent when the phone reported none.

## Verification

Exact Gradle recipe used, from `app/android`, with `--max-workers=1`.
`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk ./gradlew :core:testDebugUnitTest ... --console=plain`.

Small regression first, then the full core suite.
`ContextPersistenceRegressionTest` = 6 tests, 0 failures.
Full `:core:testDebugUnitTest` = 44 suites, 326 tests, 0 failures, 0 errors, 2 skipped.
Focused re-run of the context-critical classes (NoteCodecTest, RecordingContextWireTest, RecordingContextEnrichmentTest, NoteRecoveryTest, CriticV3FalsifierTest, SpeakerConsentRaceSpikeTest, ReviewLearningFlowTest) all pass.
`:app:compileLiveDebugKotlin` builds clean, so the UI freshness change compiles.

## Not verified here (limits)

No device, serial or shared hardware was used, and none is claimed.
The mid-pipeline falsifier exercises the real repository and the real geocode wire seam, not the full Android queue loop: `ProcessingQueueImpl` hard-wires `ensureStt` and `DiarizerGuard` to a real `Context` and model files with no injection seam, so a faithful JVM end-to-end does not exist without a queue refactor that this surgical repair deliberately avoids.
Loading the queue for a test-only seam would risk the reviewed transcription and diarization safeguards.
Actual offline geocoding on the Pixel, real location permission denial, and BLE transport of the context remain physical gates for the lead.
The `RecordingContextProvider` listener-leak and coarse-permission classification findings belong to the provider builder and are not addressed here.
The firmware time-only/revoked-location handling belongs to the firmware builder.
The `rememberSpeakerVoice` clearing path was inspected; the existing revision check plus the under-lock re-read and the `NoteChange` guard already veto a clear that lands during recompute, and `SpeakerConsentRaceSpikeTest` does not reproduce a defect, so no change was made there to avoid weakening the reviewed safeguard.

## Files changed

`app/android/domain/src/main/kotlin/app/notebuddy/domain/Model.kt` (anchor freshness helpers).
`app/android/core/src/main/kotlin/app/notebuddy/core/notes/NotesRepositoryImpl.kt` (`upsertStatus`).
`app/android/core/src/main/kotlin/app/notebuddy/core/queue/ProcessingQueueImpl.kt` (route writes through `upsertStatus`, current-note merge, learn outside lock).
`app/android/core/src/main/kotlin/app/notebuddy/core/NoteBuddyCore.kt` (bounded backfill).
`app/android/core/src/main/kotlin/app/notebuddy/core/store/NoteStore.kt` (honest accuracy).
`app/android/app/src/main/kotlin/app/notebuddy/ui/note/NoteDetailScreen.kt` (anchor freshness).
`app/android/core/src/test/kotlin/app/notebuddy/core/notes/ContextPersistenceRegressionTest.kt` (new, uniquely named).
