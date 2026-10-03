# Memory privacy independent critic, round five

## Evidence and verdict

Preserved from the critic's returned report after its file write was denied.
Fresh source compilation confirms the prior round-three harness passes 156/156 and the round-four harness passes 52/52 under the documented unparseable-content policy.
The critic's new harness runs 42 assertions: 39 pass and three fail, with additional crash and availability observations.
Runnable scratch is in gitignored `build/gauntlet-memory-critic-round5/`.
The critic did not run Gradle or use the device.

Verdict: FAIL for blocked-store deletion privacy and recovery-state handling.
No all-product approval or physical review/delete/restart proof is claimed.

## Confirmed repairs

Parity-damaged unparseable snapshots retain no raw bytes.
Valid tombstones recovered from unsupported snapshots survive immediate restart.
Malformed deletion metadata now refuses learning durably.
Healthy and legacy snapshots remain learnable.
Normal review, edit, delete and reload behavior, contextual gating, concurrency and original crash replay cases continue to pass.

## Remaining findings

### N1: blocking learning also disables privacy cleanup

The blocked store rejects removeSource writes while the journal can still hold the last learned excerpt.
Learn, damage the snapshot, reopen, delete the source and inspect all files: the raw journal excerpt survives indefinitely.
This reproduces for malformed deletion metadata and unparseable snapshots.
Learning refusal must not disable excerpt removal; do not replay untrusted journal evidence into a blocked store.

### N2: malformed recovery marker can lift the block

Lenient optBoolean parsing treats numeric, object, array and some string marker values as false.
Any present recoveryBlocked value other than boolean false or JSON null must conservatively block learning.

### N3: repeated blocked opens create repeated quarantines

The canonical blocked snapshot is quarantined and recreated on each open.
The critic observed nine content-free quarantine files after one block and eight reopens.
Recognize a canonical blocked store without repeatedly quarantining or rewriting it.

### N4: non-atomic transition can lose recovery refusal

A simulated crash between deleting the original snapshot and writing the blocked document leaves no snapshot.
The next open treats that residue as a fresh learnable store.
After a verified sanitized quarantine, atomically replace the live file without first unlinking it.

## Verification-failure caveat

The critic additionally reports by source inspection that a failed quarantine verification can still lead to overwriting the original with the blocked document.
Do not overwrite the only original copy after recovery-copy verification fails.
This observation needs an injected-failure regression rather than a claim based solely on comments.

## Next proof

Run the existing D, T5, repeated-open count and W1 residue checks before editing.
Require real store learn/damage/open/delete/restart to remove all retained excerpts while preserving learning refusal.
Then rerun normal store behavior, prior independent harnesses and full Gradle validation.
Physical acceptance remains separate.
