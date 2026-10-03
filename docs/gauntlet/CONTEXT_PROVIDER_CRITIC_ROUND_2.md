# Context provider independent critic, round two

## Candidate and evidence

Reviewed candidate `5a5851f0a0839c69a493025b4dee80931bacaf8b` in its verified provider lease.
Preserved from the critic's returned report after its write was denied.
The critic independently executed the full 353-test core suite with zero failures/errors and two skips, including 25 provider and eight geocoder tests.
Its extra scratch class runs 37 tests with 14 failures and 23 passes.
Executable scratch and results are in gitignored `build/gauntlet-provider-critic-round2/`.
No app build, deployment or physical operation was performed by the critic.

Verdict: FAIL for the provider candidate, not a verdict on an integrated firmware/codec combination.

## Reproduced blocking gaps

1. Outer withTimeout cancellation is swallowed as the fresh-fix request's own timeout.
   Ensure the parent coroutine remains active before returning false from the timeout catch.
2. Healthy no-fix states, disabled location services and request timeouts emit clearLocation and can erase a good device fix.
   Distinguish explicit revocation or invalidated cache from transient absence.
3. Fine-captured coordinates with unknown accuracy remain cached as approximate and survive a coarse downgrade.
   Track the capture grant independently of the approximate flag.
   An unauthorized newer cache also shadows a valid coarse last-known fix before being dropped.
4. Missing or malformed approximate flags still become precise through the production codec round trip.
   The raw JSON geocoder guard does not close the NoteCodec decode default.

## Integration and trust gaps

In this provider checkout, BLE compactWire drops clearLocation and contextVersion while Wi-Fi carries the raw keys.
Separate persistence and firmware candidates are implementing these fields but are not integrated into this reviewed checkout.
Their existence does not establish combined-path acceptance.

The phone clock range heuristic marks plausible but incorrect clocks synchronized, including a clock years behind and one inconsistent with a fresh GPS timestamp.
Use an evidence-backed conservative phone-clock belief rather than a plausible-year range.
Automatic-time configuration alone is still not proof of verified UTC and must be described accordingly.

## Independently passing repairs

Plain cancellation and geocoder parent cancellation propagate.
The geocoder retries its own per-attempt timeout without retrying parent cancellation.
Atomic cache updates pass the executed checks.
Far-future timestamps are rejected within the documented skew policy.
Synchronous callbacks, registration failures, duplicate callbacks and revoke/downgrade cleanup pass the tested lifecycle paths.

## Required next proof

Reproduce and permanently test d2b, e1 through e3, d1b/d1c and d5c through d5e from the existing critic class.
Integrate and exercise actual BLE clear/version propagation rather than claiming it from provider output alone.
Physical LocationManager, geocoder, permissions and clock behavior remain unverified.
