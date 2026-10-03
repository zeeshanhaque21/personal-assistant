# Direct integration repair

## Executed Android integration

The lead integrated provider candidate `6fa8776` directly with the approved memory/date/persistence tree.
Three tracked production-codec tests failed before repair: explicit clear-only updates were lost, legacy versions were restamped and untrusted-clock flags were omitted from compact transport.
The lead added domain clear/version fields and wired both through stored and compact representations.
Compact transport includes explicit clock belief and removes optional accuracy before sacrificing the entire update to the ATT envelope guard.
Native unavailable, definite-empty and filled geocoder results now reach the production backfill boundary distinctly.
A tracked native/provider/backfill test verifies all three outcomes, including locality-only approximate labels.
Action state updates now derive from the current note under the repository lock.
Queue learning retracts a source if deletion landed during learning.
The backfill coordinator clears running state atomically with its rerun decision.

Actual full Gradle execution passes 495 core tests with zero failures/errors and two skips, plus 33 app tests with zero failures/errors/skips and demo compilation.
Independent combined review is pending.
Provider and firmware reviewers are read-only; no builder worker is delegated further implementation.

## Remaining direct work

Firmware host spike and suites pass, but independent review reproduces oversized future-blob overwrite and stale-time clock promotion.
The lead is implementing those repairs and metadata overflow checks directly.
Production Arduino compilation has not completed successfully; the attempted foreground run hit its deadline.
Enrichment cancellation and combined device acceptance remain open.
