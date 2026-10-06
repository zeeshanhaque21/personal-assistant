# Memory privacy independent critic, round six

## Evidence and verdict

Preserved from the critic's returned report after its write was denied.
Fresh compilation confirms Falsify3 passes 156/156, Falsify4 passes 52/52 and Falsify5 passes 42/42.
New Falsify6 reports 34/37 passing; the critic identifies one failure as its own healthy-store assertion bug.
The two real failures both concern the same blocked-state atomic transition.
Scratch and fault-injection repros remain in gitignored `build/gauntlet-memory-critic-round6/`.

Verdict: FAIL on N4 ordering, with prior N1/N2/N3 independently passing.
Physical review/delete/restart remains unverified.

## Confirmed fixes

Deleting sources from a blocked store removes excerpts before and after restart while learning remains refused.
Malformed recovery marker values remain blocked.
Canonical blocked stores do not create new quarantines or rewrite the snapshot on repeated reads.
Healthy and legacy learning, concurrency, tombstone recovery and prior replay cases continue to pass.

## Remaining actual fault injection

W1b puts a non-empty directory at correction-memory.json.tmp so the blocked replacement write fails.
The quarantine helper still deletes the original snapshot before that replacement is attempted.
The resulting store has no live snapshot; after removing the temporary-path blocker and reopening, learning is accepted.
Both original-preservation and persistent-refusal assertions fail.
This contradicts the no-prior-unlink comment and is not covered by the passing steady-state recovery test.

Required repair: retain the original after a verified sanitized quarantine copy, then replace it only through the atomic live write.
A failed quarantine verification must also preserve the only original copy and refuse learning rather than continuing to overwrite it.
Require a tracked fail-first test using the actual non-empty temporary-path fault, not only a simulated restart residue.

## Other observations

Read-only-directory recovery preserves the original and refuses learning.
An unreadable snapshot remains intact and fails closed by exception.
JSON null currently blocks recovery, contrary to an earlier claim that it did not; this conservative behavior is not counted as a defect.
The failed healthy-marker-false assertion in the critic harness must not be presented as a product failure.
