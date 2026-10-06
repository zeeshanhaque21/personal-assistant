# Independent export and backup critic

Fresh-context reviewer session: `ses_efff3b53dffecvaTyGB6gXmN3C`.
Verdict: F5 PASS at backup-policy level and F7 PASS at production-renderer level.
The reviewer could not write this artifact because its edit tool denied permission; the lead preserves its returned verdict here.
It inspected committed source and the existing JUnit XML, but did not independently execute Gradle.
The XML records 27 export tests and two backup tests, zero failures/errors/skips, from the precommit tree.

## Passing invariants

All three automatic backup transports exclude file-domain root `.`, covering existing variable voiceprint quarantine names and correction quarantines.
Manifest wiring references both real policy files.
The broader exclusion intentionally also prevents settings, pairing, receipt-ledger and models in the file domain from restoring without notes.
The legacy export reports unknown recording start separately from note creation.
A valid recording start is independent of an epoch creation time.
Coordinates with unknown fix age have an explicit unverifiable-freshness line.
Tests exercise the production renderer used by the sharing planner.

## Non-blocking follow-ups

Add coverage for valid recording start with epoch creation time and persisted-path unknown fix timestamps, future fix timestamps and missing starts.
Replace the remaining unsynchronized fallback's reference to "the timestamp above", which now refers to note creation rather than recording start.
Label numerical fix age unreliable when the recording clock was not synchronized.
Consider excluding the onboarding shared preference, which could otherwise restore independently and skip onboarding.
Consider excluding external-domain debug artifacts as defense in depth.

## Unverified physical behavior

Actual Android backup/restore, XML lint and real receiving-app playback remain unverified.
Policy-level PASS is not proof that a transport was executed on the Pixel.
