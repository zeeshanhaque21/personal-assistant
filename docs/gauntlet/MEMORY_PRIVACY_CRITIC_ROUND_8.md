# Memory privacy independent critic, round eight

## Executed findings

Preserved from the returned report after the critic's file write was denied.
Fresh production compilation passes Falsify3 through Falsify7: 156, 52, 42, 36 and 27 assertions respectively.
The unchanged U2 tombstone-loss and W1b temporary-write-directory cases pass.
Falsify8 passes 55 of 59 assertions; four failures reproduce selective quarantine-copy failure on two snapshot shapes.
Injected live-write failure preserves originals but does not test quarantine-copy failure.
No source, git-write, Gradle, device or network change was made by the critic.

## Remaining N4b defect

The critic occupied all quarantine filename candidates across the opening time window while leaving live atomic replacement healthy.
It confirmed zero quarantine files were created.
Both malformed deletion metadata and unsupported-version snapshots were overwritten despite the failed quarantine copy.
The preservation check happened after the live replacement, too late to protect the original.
Required fix is short-circuiting replacement when preserved is false.

## Evidence limits

Post-rename readback mismatch was inspected but not executed.
A false writer result alone does not prove the original survived every possible post-rename failure.
Physical review/delete/restart remains unverified.

## Lead repair and rerun

The lead reran all six unchanged harnesses before repair and observed the exact four N4b failures.
After the one-line preservation guard, Falsify8 passes 59/59 and all five earlier assertion sets remain passing.
Forced integrated Gradle execution passes 386 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips.
All 45 core and six app XML files are fresh.
Independent round-nine confirmation is running; no physical approval is claimed.
