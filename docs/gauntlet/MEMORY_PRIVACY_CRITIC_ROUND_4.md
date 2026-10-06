# Memory privacy independent critic, round four

## Evidence and verdict

Preserved from the independent critic's returned report after its file write was denied.
The critic freshly compiled committed `08503d8` memory source with its own harnesses.
The unchanged round-three harness passes 156 of 156 assertions.
The new round-four harness passes 45 of 52 assertions, with seven failures under a 512 KB JVM stack.
Scratch and executable reproduction remain in gitignored `build/gauntlet-memory-critic-round4/`.
The critic did not execute Gradle, use the device or modify source.

Verdict: previous failures are repaired, but damaged-store recovery still FAILS three invariants.
Physical review/delete/restart remains unverified.

## Passing evidence

Opening deletion residues now removes private bytes from all retained files, including a crash during load cleanup.
Previously torn and long malformed input cases pass without stack overflow.
Parseable deeply nested and long quarantine inputs pass the critic's stress cases.
Concurrency and the original forget/relearn crash case still pass.
Valid tombstones recovered from incompatible snapshots work in the same instance and after a later mutation saves them.

## Remaining findings

### M1: damaged quote parity bypasses the scanner

Missing, extra or stray quotes before evidence flip the sanitizer's string interpretation and expose context text verbatim.
P1, P2 and P3 fail, while P4 passes.
The previous regex implementation passed these cases, so this is a regression in malformed-input recovery rather than normal memory learning.

### M2: recovered quarantine tombstones are not immediately durable

If quarantine removes the live snapshot and no later mutation saves recovered tombstones, restarting loses them.
TB2 reproduces late learning that then restores deleted-source evidence.
Persisting recovered tombstones during load, before a mutation is required, is the narrow repair.

### M3: malformed deletion metadata does not actually fail closed

Number, object and boolean deletedSources values quarantine the snapshot but leave an empty writable store.
TB4 reproduces accepted late learning in all three cases.
The implementation comments claim refusal that the executed behavior does not provide.
A chosen recovery policy must be explicit and remain effective across restart.

## Lead repair decision

Do not keep expanding a heuristic parser for unparseable private JSON.
Use a fixed content-free quarantine diagnostic for unparseable input rather than retaining guessed raw fragments or vocabulary.
Parseable recovery continues to preserve recoverable vocabulary while removing excerpts.
Persist valid recovered tombstones immediately.
Unreadable deletion metadata must refuse learning durably, without disabling healthy new or legacy stores.
This corruption-recovery policy requires explicit tests and independent verification; it is not yet implemented or accepted at this report's creation.
