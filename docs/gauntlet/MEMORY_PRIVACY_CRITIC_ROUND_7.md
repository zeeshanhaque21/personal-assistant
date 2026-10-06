# Memory privacy independent critic, round seven

## Evidence and outcome

Preserved from the returned critic report after its file write was denied.
Fresh production-source compilation passes previous assertion sets of 156, 52, 42 and 36 checks.
The critic's new Falsify7 reports 26/27 passing.
The original blocked temporary-path write fault independently passes for both malformed deletion metadata and unparseable snapshot shapes.
Original bytes survive, learning stays refused, the journal is sanitized, and recovery becomes durable after the fault clears.
No source, Gradle, git-write or device operation was performed by the critic.

Verdict: original N4 blocked path is fixed, but adjacent recovery ordering remains FAIL.
Physical review/delete/restart remains unverified.

## Remaining findings

### N4b: failed quarantine verification still permits original replacement

Source inspection shows writeBlockedDoc can run even when the sanitized recovery copy was not verified.
The critic could not independently inject that selective failure without a source seam.
Required policy is preserving the original and refusing learning before any live replacement if recovery-copy verification fails.

### N5: non-blocked recovery still deletes before canonical write

Executed U2 uses an unsupported-version snapshot with a valid tombstone and a non-empty temporary-write directory.
The non-blocked quarantine path deletes the original; canonical write then fails.
After clearing the fault and restarting, the tombstone is lost and late learning restores a deleted excerpt.
This is the same ordering class as N4 on a second branch.

## Lead repair rule

Never unlink the original snapshot before atomic live replacement on either recovery branch.
Never replace it after a failed sanitized-copy verification.
Add exact U2 and selective verification-failure regressions, retaining the independently passing blocked W1b cases.
The memory builder has resumed on this finite brief.
