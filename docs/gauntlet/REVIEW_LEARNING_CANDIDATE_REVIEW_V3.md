# Review-learning snapshot recovery: independent review V3

## Verdict

FAIL for candidate `3dfdd1e`, code `2a4d65c`, draft PR #19.
This report records independent critic session `ses_f00df1d65ffeSP8mzwGrgooreH`; the lead persisted it because the critic's artifact-write tools were permission-blocked.
The critic did not commit an artifact or change product source.

## Evidence

The critic ran an independent harness against real compiled core classes with actual snapshot files and cold reloads.
It also probed the actual `org.json:json:20250517` coercion behavior.
Reported project checks passed: 180 core tests with zero failures and two skips, 12 app tests with zero failures, 18 CorrectionMemory tests and a live debug APK build.
Harness files remain gitignored in the critic's leased worktree under `build/gauntlet/`.
The following findings are the critic's independently reproduced results, not new tests run by the lead.

## Blockers

### HIGH: version coercion treats invalid schema as current

`CorrectionMemory.kt:216` uses `root.optInt("version", -1)`.
Values `1.0`, `1.9` and `"1"` become `1`, load the rule and are rewritten on later save without quarantine.
The observed result was `q=0` and `entries=[bb]`.
Require an exact supported integer JSON type/value instead of numeric or string coercion.

### HIGH: failed quarantine permits destructive later save

`CorrectionMemory.kt:230` returns when `snapshotFile.renameTo(target)` fails; loading then continues empty.
A later save overwrites the original through the atomic JSON writer, whose fallback also permits overwrite.
A blocking directory at the predicted quarantine path reproduced `origRecoverable=false` after saving a legitimate new rule.
Recovery must preserve exact bytes at a unique verified backup path before allowing replacement; if preservation fails, mutations must fail closed rather than overwrite the original.
Timestamp-only quarantine paths also lack collision protection.

### MEDIUM: row coercion creates usable rules from invalid types

`CorrectionMemory.kt:36-37,86-87` uses `optString`.
The row `{"id":true,"original":7,"replacement":"them"}` becomes usable rule `true|7|them`, including through hints.
Require actual nonblank String values for identity, original and replacement at every decoding, replay and mutation seam.
The critic also identified `removeSource:118` and `apply:194/196` as relevant coercion seams.

### HIGH: wrong-typed entries are silently treated as empty

`CorrectionMemory.kt:220` returns empty when `optJSONArray("entries")` is absent or wrong-typed.
The snapshot `{"version":1,"entries":"oops","secret":"keep-me"}` loads empty without quarantine and loses original content on later save.
Distinguish an absent entries key, which the documented policy permits as empty, from a present non-array value, including JSON null, which requires preservation and explicit corruption handling.

## Verified passes

Mixed arrays retain valid neighbors and drop inert placeholders on persistence.
Null, array, truncated and garbage roots degrade without throwing and preserve bytes when quarantine succeeds.
Future integer version `2` is quarantined, future journal operations are ignored, and legitimate empty state is not quarantined.
Learning, editing, Unicode cold reload and bulk-acceptance exclusion passed the critic's probes.
Real IO failures are not broadly swallowed by the snapshot parse guard.

## Pending

Physical notification delivery, UI rendering and word-level timing remain untested.
No device, permission, firmware or cloud operation was performed.
The candidate must not be integrated until the demonstrated corruption and preservation failures pass independent retesting.
