# Memory privacy independent critic, round three

## Provenance and verdict

This report preserves the critic's returned evidence because its attempted write was denied.
The critic compiled the working-tree Model.kt, Json.kt, Journal.kt and CorrectionMemory.kt fresh with its own harness.
It reports 156 assertions, 149 passing and seven failing.
Runnable scratch artifacts are in gitignored `build/gauntlet-memory-critic-round3/`, including `run.sh`, `Falsify3.kt` and `result.txt`.
It did not run Gradle or operate the device.
The lead separately ran fresh full Gradle suites successfully: 352 core tests with two skips and 33 app tests, with zero failures or errors.
These passing suites do not override the additional critic failures.

Verdict: FAIL on residual journal privacy, torn quarantine privacy and malformed-input availability.
Device learn, delete and restart remains unverified.

## Independently confirmed fixes

- R1: tombstones survive later saves and multiple restarts.
- R2: the real-generated crash matrix restores correct rows, evidence and tombstones in both append-to-save and save-to-truncate windows.
- R3: parseable quarantine shapes remove context and evidence recursively while retaining vocabulary.
- R4: editing preserves context-gated shared usefulness and person scoping without leaking excerpts in hints.
- Concurrent mixed operations remain coherent across four coroutines with 80 operations each.
- Original M3 remains fixed without a speculative sequence protocol.

## Remaining executed failures

### N1: skipped journal evidence remains on disk

For a save-to-truncate residue, the snapshot already has the tombstone and lacks the deleted excerpt.
Replay skips the old evidence line but does not mark the load for scrubbing, so merely opening the store leaves that raw line in the journal until another mutation.
The append-to-save window removes the bytes correctly.
Required regression checks every retained file after opening each residue without a subsequent mutation.

### N2: torn excerpts survive quarantine

The malformed-text sanitizer requires closing quotes or brackets.
A snapshot torn inside a context string therefore retains partial plaintext, including escaped-string fragments, in its quarantined copy.
The critic reproduced this with Q5d, Q5e and Q5f.
A repair must conservatively handle unterminated strings and evidence values through end of input, or avoid retaining unparseable raw bytes altogether.

### N3: long malformed strings overflow the regex stack

The sanitizer's repeated regex alternation throws StackOverflowError around 4000 characters and above in the critic's environment.
The throw occurs before quarantine completes, so later store calls repeatedly fail on the same file.
The critic reproduced Q8, Q8b and QT.
Repair must not recurse per character; long and torn malformed inputs need executable coverage.

## Explicit policy decisions still needed

Unsupported-version quarantine loses tombstones and can permit late learning for an earlier deleted source.
Malformed non-array tombstone metadata is ignored.
The tombstone list is uncapped; 600 deletions produced a 7.7 KB snapshot and took 739 ms in the critic's single run.
That observation is not a scalability benchmark, and arbitrary eviction could weaken deletion safety.
Shared vocabulary becoming unserved after its last source is deleted is the intended privacy gating, not a new defect.

## Next acceptance check

Repair N1 through N3 against the existing runnable falsifiers, document tombstone recovery and growth policy, then rerun independent criticism and actual Gradle suites.
No new APK or firmware was deployed based on this verdict.
