# Memory privacy independent critic, round two

## Evidence provenance

This report preserves the independent critic's returned findings because its file write was denied.
The lead has not independently rerun the 58-assertion harness.
The critic reports fresh compilation of Model.kt, Json.kt, Journal.kt and CorrectionMemory.kt, with real-generated snapshot and journal residues rather than stale compiled classes.
Reported result: 58 assertions, 50 passing and eight failing.
The critic did not run Gradle or use the Pixel.
The lead separately observed 13 passing memory privacy Gradle tests before these additional gaps were identified.

## Verdict

FAIL for the reviewed round-two candidate.
Subsequent builder edits are not covered by this verdict and need independent verification.
Physical learn, delete and restart remains unverified.

## Confirmed improvements

- Self-contained evidence reconstructs a row absent from the snapshot, allowing deletion to reach journal-only evidence.
- A late learn is rejected after deletion in the same instance and after an immediate restart.
- The original forget, relearn and pre-truncate crash residue now passes: later self-contained evidence recreates the row in append order.
- Torn-tail append separation passes.
- Concurrent learn, hints, delete and forget remain coherent in the reported four-coroutine mixed-operation check.
- Shared hints without retained contextual evidence are suppressed.
- Ordinary quarantine shapes remove excerpts while retaining vocabulary.

## Remaining falsifiers

### R2: deletion replay restores private evidence

The blank-id forget-source record registers a tombstone but does not remove matching evidence from existing rows.
For a crash after append but before snapshot save, the old snapshot retains the deleted source excerpt.
For a crash after snapshot save but before truncation, replayed evidence before the tombstone reintroduces that excerpt.
Required proof uses real-generated residues for both crash windows after learn then removeSource, requiring no deleted-source excerpt in any retained file.
Suggested narrow repair is applying a blank-id forget-source record to every row rather than returning after registration.

### R1: later saves discard deletion tombstones

The snapshot does not persist deletedSources, so unrelated mutation and journal truncation can erase a tombstone across restart.
Required sequence is learn source one, delete source one, learn another pair, restart, and attempt late learning for source one.
The deleted source must not regain private evidence.

### R3: malformed quarantine shape bypasses sanitization

An entries object rather than an array takes a path returning original bytes, retaining an excerpt.
Required proof covers invalid but parseable object shapes and unknown nested containers, not only expected evidence arrays.

### R4: editing shared vocabulary disables its usefulness

Editing a shared row clears evidence, and the new no-evidence gating subsequently suppresses every hint for that row.
A deliberate approved wording edit should retain context-based usefulness without making the row a blanket substitution.
Vocabulary retained after deletion may remain inspectable while requiring live contextual evidence to be served; that policy must be explicit.

## Acceptance boundary

Do not add a snapshot sequence protocol merely to address the original forget/relearn theory: the critic independently refuted that residual failure after self-contained replay.
Repair and independently rerun the real deletion crash residues, durable tombstone lifecycle and malformed quarantine falsifiers first.
Neither harness results nor a normal review-delete session alone certify all crash or physical gates.
