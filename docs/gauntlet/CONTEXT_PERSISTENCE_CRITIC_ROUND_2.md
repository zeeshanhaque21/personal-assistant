# Context persistence independent critic, round two

## Candidate and executed evidence

Candidate: `fec036f5193f3c5f630e53c177d40740ae72e6b0` on `fix/gauntlet-context-persistence`.
The critic verified the assigned persistence checkout and left tracked source and git state unchanged.
This report preserves its returned evidence after the report write was denied.

The critic executed 37 focused tests and the full 357-test core suite with zero failures/errors and two full-suite skips.
Its additional real-production scratch falsifiers executed seven tests: five failures and two passes.
Both app compilation tasks were up to date, not freshly recompiled by the critic.
No physical evidence or device operations were claimed.

Verdict: FAIL; do not integrate as final.

## Executed blockers

1. Reprocessing an already-transcribed note discards enrichment because the merge compares against the pre-run transcript rather than the newly saved machine transcript.
   The real queue returns machine text instead of the injected corrected text.
2. An edit between the unlocked READY pre-check and the locked READY transform is overwritten.
   The revision comparison must read the current note inside the transform.
3. Review decisions derive a transcript before taking the notes mutex, then overwrite a speaker rename that lands before the write.
   Derive review edits from the current transcript under the same mutex.
4. One newest coordinate with a definitive empty geocoder answer stops the whole sweep, permanently starving older notes.
   Empty answers must not be confused with offline failure.
5. Long-to-Int conversion wraps contextVersion 4294967296 and 4294967297 into accepted versions zero and one.
   Range-check before conversion.

## Independently passing repairs

The upsertStatus mutex and deletion protection work.
The review-refresh nested-mutex deadlock is fixed.
Mid-SUGGEST speaker renames and correction decisions survive the real queue merge.
Backfill cap, delete protection and tested cancellation pass.
Start-first anchors and unknown-age domain behavior pass.
Unexpected queue failure text is fixed and does not persist the raw throwable message.
Current measured full BLE envelopes fit the 244-byte limit, with a documented-case maximum of 233 bytes.

## Additional integration risks

The BLE guard still checks only payload bytes before operation and request id are added.
Tag add/remove derives stale lists outside the mutex.
An in-flight backfill can discard a network-recovery trigger without scheduling a rerun.
The codec invents clearLocation for clock-only contexts, including no-fix-yet cases rather than only explicit clearing intent.
Domain and codec version sources still require harmonization with the firmware candidate.
ActionRunner whole-note writes remain outside this candidate and can overwrite a concurrent update.
RecorderService finalization has a separate whole-note write follow-up.
The delete/learn race needs integration proof against the repaired durable memory tombstones.
The revision fingerprint omits several mutable voice/timing fields.

## Runnable reproduction

In the verified persistence lease, scratch tests and output are under gitignored `build/gauntlet-persistence-critic-round2/`.
From `app/android`, with Java 17 and the Android SDK configured, run:

```sh
rtk proxy ./gradlew -I ../../build/gauntlet-persistence-critic-round2/init.gradle :core:testDebugUnitTest --tests '*CriticRound2Falsifiers' --console=plain --max-workers=1
```

Expected on the reviewed candidate: seven tests, five failures and two passes.
The failing cases are reprocessing, pre-READY interleaving, review-write interleaving, version overflow and address-less head-of-line starvation.
The passing cases are cancellation and measured current BLE envelope bytes.

Physical geocoding recovery, BLE writes, uncertainty labels and device reprocessing remain unverified.
