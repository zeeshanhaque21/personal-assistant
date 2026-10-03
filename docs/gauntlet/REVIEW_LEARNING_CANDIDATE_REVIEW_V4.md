# Review-learning snapshot recovery: independent review V4

## Verdict

PASS for candidate `113c6bf`, code `5a611bb`, draft PR #19.
The four V3 blockers (version coercion, failed quarantine permitting destructive later save, row coercion, wrong-typed entries silently treated as empty) are fixed and independently retested.
All 107 independent checks pass against the real compiled product source, and every project check passes.

Binary result: PASS.
No product source, config or test file was modified by this review; only this document and gitignored `build/gauntlet/` repro artifacts were written.

## What was independently driven

The critic compiled the real product sources (`CorrectionMemory.kt`, `Journal.kt`, `Json.kt`) from this worktree together with an independent `Probe.kt` in the same Kotlin module, against `org.json:json:20250517`, `kotlinx-coroutines-core-jvm:1.10.2` and the built `domain.jar`.
The probe drives real on-disk `correction-memory.json` / `correction-memory.log` files and real cold reloads; it asserts nothing that the builder's own tests assert.
Harness: `build/gauntlet/run-probe.sh`, `build/gauntlet/probe/Probe.kt`, seam copy `build/gauntlet/probe/injected/CorrectionMemorySeam.kt`.
A second run compiles a copy of `CorrectionMemory.kt` with exactly one injected seam (force quarantine byte-verification failure after a real move) to reach the deepest fail-closed path.

Raw run log: `build/gauntlet/probe-run.log`.

## Evidence: project checks

The required representative smoke was run from `app/android` with `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home` and `ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk`:

```
./gradlew :core:testDebugUnitTest :app:testLiveDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1
```

Result: `BUILD SUCCESSFUL` (70 actionable tasks, 32 executed).
`CorrectionMemoryTest`: 23 tests, 0 failures, 0 errors, 0 skipped.
No installs, adb, permissions, firmware or personal cloud operations were performed.

## Evidence: independent probe result

Both compilations report `CHECKS=107 FAILURES=0` / `ALL PROBES PASS`:

```
real run: CHECKS=107 FAILURES=0 ALL PROBES PASS
seam run: CHECKS=107 FAILURES=0 ALL PROBES PASS
```

## Falsifier 1 (V3 HIGH: version coercion) - FIXED

V3 used `root.optInt("version", -1)`, so `1.0`, `1.9` and `"1"` became `1`.
Now `CorrectionMemory.kt:237` reads `root?.strictIntOrNull("version")` and requires `version == 1`; `strictIntOrNull` (`Json.kt:43`) returns non-null only for an actual JSON `Int`/`Long`.

Independently reproduced on real files, per value `1.0`, `1.9`, `"1"`, `true`, `null`, `2`, `-1`, `0`, `1000000000000`, `1.0000000001`:
- `entries()` is empty (no usable rule offered),
- the exact bytes survive either at the snapshot path or in a `correction-memory.corrupt-*.json` artifact,
- a later mutation does not destroy those bytes.
Version `1` with a valid entry is still accepted and is not quarantined.

## Falsifier 2 (V3 HIGH: failed quarantine permits destructive later save) - FIXED

V3 returned on a failed `renameTo` and continued empty, so a later save overwrote the only recoverable copy.
Now `quarantineSnapshot` (`CorrectionMemory.kt:262`) reads the bytes, targets a unique `correction-memory.corrupt-<millis>-<attempt>.json`, and returns `true` only when the bytes at the new path `contentEquals` the original.
`load()` (`CorrectionMemory.kt:179`) sets `writable = snapshot.loaded`; every mutation path (`learn`, `removeSource`, `forget`, `edit`, `save`, `append`) returns early when `!writable`.

Real failing condition (not a fixture artifact): the memory directory is made non-writable so `renameTo` genuinely fails.
For values `"CORRUPT-NOT-AN-ARRAY"`:
- `entries()` is empty, no corrupt artifact is produced,
- `learn`, `forget`, `edit`, `removeSource` all return without throwing a misleading success,
- the snapshot file is still present with its exact bytes,
- a cold reload refuses to invent state and a cold-reload mutation is also blocked,
- the exact bytes are retained on disk.

Injected-seam condition (rename succeeds, byte verification fails): the original is retained at the quarantine artifact, a later mutation is blocked, `snapshotFile` is not silently overwritten, and no fabricated entry is published.

Collision-safety: two pre-existing `correction-memory.corrupt-*.json` artifacts with distinct bytes are unchanged after both the initial quarantine and a later mutation.

## Falsifier 3 (V3 MEDIUM: row coercion creates usable rules from invalid types) - FIXED

V3 used `optString`, so `{"id":true,"original":7,...}` became a usable rule.
Now every row and journal field is read through `strictString` (`Json.kt:39`), which returns non-null only for an actual JSON string, at `entries` (`CorrectionMemory.kt:42,43,47,49`), `hints` (`95,96,99`), `removeSource` (`120,128`), `forget` (`144`), `edit` (`151`), `save` durable filter (`166`) and journal `apply` (`189-...`).

Independently reproduced with real snapshot and journal files:
- numeric `id`, numeric/boolean `original`/`replacement`, and `null` `id` rows are never surfaced,
- journal `{"op":"edit","id":"ok","replacement":7}` is not applied (the string-typed edit that follows still is),
- journal `{"op":"forget","id":true}` and a numeric-id edit create no row and remove nothing,
- `hints` emit no coerced malformed wording,
- cold reload agrees with the first load.

## Falsifier 4 (V3 HIGH: wrong-typed entries silently treated as empty) - FIXED

V3 returned empty when `optJSONArray("entries")` was absent or wrong-typed, losing content on the next save.
Now `readSnapshot` (`CorrectionMemory.kt:237`) computes `entriesValid` such that an absent key is a permitted empty snapshot while a present non-array (including JSON null) is corruption; corruption forces `quarantineSnapshot()` before continuing.

Independently reproduced for `entries` = string, object, `null`, number:
- `entries()` is empty,
- the exact bytes are preserved in a corrupt artifact,
- the bytes survive a later legitimate mutation,
- the later mutation itself persists (preservation verified, so the store is writable).
Absent `entries` with version `1` is a permitted empty snapshot: not quarantined, and a mutation persists.

## Additional independent checks (all pass)

- Non-object roots (`[...]`, scalar string/number/bool, empty file, garbage) are corruption: empty state, bytes preserved, bytes survive a later mutation.
- Mixed `entries` array: valid neighbour kept, inert placeholders dropped and not re-persisted on save; a `null` element is skipped.
- Journal replay with wrong-typed fields fabricates nothing.
- Unsupported schema (`version: 999`) is not reinterpreted: bytes preserved, no lossy downgrade.
- Genuine IO error (unreadable snapshot file) propagates as `FileNotFoundException` rather than being swallowed into a silent empty store.
- Approved review on an unpreservable snapshot does not fabricate learned state: no entry, no journal record, bytes untouched, cold reload agrees.
- Preserved semantics reconfirmed: bulk acceptance excluded, malformed anchor rejected while a valid sibling still learns, Unicode wording (including CJK) survives a mutation and cold reload byte-for-byte.

## Observations (not blockers)

- On the deepest injected "unverifiable move" path the original lands at the quarantine artifact but the store's snapshot path is left absent; the store fails closed (`writable=false`) and the bytes are retained, so no data loss. This is only reachable when byte verification itself fails after a successful rename, which a real read-only directory cannot produce.
- `writeTextAtomic` keeps its pre-existing `copyTo(overwrite=true)` fallback for filesystems where `renameTo` fails; this is outside the V3 fix diff and was not part of the four falsifiers.

## Pending

Physical notification delivery, UI rendering and word-level timing remain untested.
No device, permission, firmware or personal cloud operation was performed.
A new unique quarantine target can avoid the old fixture obstacle, so a read-only directory (real failing rename) and an injected verification seam were used instead of the V3 blocking-directory fixture; the proof for each is stated above rather than assumed.
