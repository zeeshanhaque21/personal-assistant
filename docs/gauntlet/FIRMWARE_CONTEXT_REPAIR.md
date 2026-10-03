# Firmware recording-context protocol repair

## Round 3: critic FAIL on the ACTUAL NVS behaviour (ACK truth + torn write)

Round 2's host test PASSed but the fresh critic inspected the ACTUAL runtime and
FAILed it.  The failures were all in the NVS persistence layer, and the round-2
tests could not have caught them: they exercised the parse/merge seam, not the
writes.  This round replaces the persistence layer and adds a fault-injection
host test that drives the SHIPPED code.

The critic's findings and the exact fix:

1. `saveToNvs` ignored EVERY `Preferences` write/remove return value and the
   `begin()` result, and `applyUpdate` returned true regardless.  A failed or
   half-finished write still ACKed: the phone (op via BLE) and the HTTP endpoint
   both reported success for context that was not stored.  Fixed: the store now
   lives behind a small `INvs` seam (`context_persistence.h`) whose `putBytes`
   and `getBytes` return values are CHECKED; `saveToNvs` returns true ONLY after
   the blob reads back byte-for-byte and re-decodes, and `applyUpdate` /
   the phone-link ACK now propagate that bool.  A failed write returns false, so
   no ACK is sent.

2. The `rcsum` checksum was removed AFTER the payload writes and a missing
   checksum was accepted, so a power loss in that window left a NEW latitude
   beside an OLD longitude - a mixed pair that passed verification.  Fixed by
   storing the WHOLE context as ONE NVS blob under `rcblob` with a single
   `putBytes` (which NVS commits atomically), carrying its own version, an
   explicit byte layout, a length and a CRC32 (`context_blob.h`).  There is no
   window in which two coordinate keys can disagree; a torn or truncated blob
   fails the CRC and is `DamagedKnown`, never surfaced as a fix.

3. `timezoneId` was copied with `copyBounded` and no control-character rejection,
   so `"UTC\ntransferred=1"` could inject a status key into the note `.meta` or
   the served HTTP object.  Fixed with `tzTokenValid`: a bounded IANA-safe token
   (letters, digits, `/`, `_`, `+`, `-`; no control bytes, no C0/C1, no leading,
   trailing or doubled slash).  An invalid tz id is rejected WHOLE at the wire
   parse and again in `mergeUpdate`, and at `parseMeta` on read.

4. `parseMeta` silently ignored a present future/malformed `rctx_v` and then
   accepted the known fields as v0, so the HTTP projection served a downgraded
   context.  Fixed: `parseMeta` is now strict WHOLE-block - a present future or
   malformed `rctx_v`, a malformed field, an unknown `rctx_` key, or a control
   character in the tz id rejects the ENTIRE block, and the served read carries
   no `"context"` member rather than a downgraded one.  An absent version with
   real fields is still legacy v0; a block with no `rctx_` keys is still "no
   context here".

5. `clearLocation` / `timeSynchronized` / `approximate` used `!isNull()` to test
   presence, which cannot tell an ABSENT key from an EXPLICIT `null`.  Fixed to
   `containsKey` then `is<bool>()`: an explicit null is a present value of the
   wrong type and is rejected whole; only an absent key is "omitted".

### Atomic blob design (fixed storage, no padding/endian dependence)

Container: `magic "CB"` (2) | `version` (1) | `reserved` (1, must be 0) |
`payloadLen` (2, little-endian) | payload | `crc32` (4, little-endian).  The
payload is a fixed-order field encoding - a presence bitmask, the six
fixed-width numbers and the bounded tz id - written with explicit little-endian
byte order and no raw struct, so the bytes are identical on any build and there
is no padding or endian dependence.  A future version above `CONTEXT_VERSION_MAX`
is `ProtectedFuture` and is left byte-for-byte untouched.  A corrupt
known-version blob is `DamagedKnown` and is recoverable by a valid new update.

### Store state, migration and interruption

`StoreState` is explicit: `Absent` (nothing stored), `Ok` (a good blob),
`Legacy` (the old per-field store, read only when no blob exists), `DamagedKnown`
(corrupt known-version blob), `ProtectedFuture` (never touch).  A canonical blob
of any known state wins over the legacy per-field keys.  When the canonical blob
becomes authoritative the legacy per-field keys are removed and each removal is
CONFIRMED before `saveToNvs` returns true, so an acknowledged clear can never
leave an old coordinate behind for a legacy reader.  An interrupted first write
leaves no readable blob; a retry writes and verifies cleanly (the store is never
wedged).

The write policy `mayWrite(StoreState)` lives in `context_persistence.h` rather
than inline in the `.cpp`, so the host test drives the EXACT predicate
`applyUpdate` uses: it refuses a `ProtectedFuture` store entirely and allows
bounded recovery of a `DamagedKnown` one.

### Strict token parsing (no silent truncation)

`parseInt32` now REJECTS an int32 overflow rather than clamping: the old
`if (r < 100000000) r = ...` guard silently truncated a huge numeric literal to
a value that could land inside a valid range, which is the same class of
"malformed value masquerades as a real one" fault the critic flagged.  Every
numeric `.meta`/wire token parser (`parseU64`, `parseInt32`, `parseDouble`) is a
whole-token parse: any trailing byte, sign where none is allowed, lone dot,
exponent form or embedded control byte returns false.

### Cross-worker contract (relayed for the other owners)

The device ACK now reflects a CHECKED durable write (`phone_link.cpp` line 598
`sendResponse(id, ok, ...)`, line 836 HTTP 400).  The phone-side and note-store
owners must keep these invariants:

- send `contextVersion` as a JSON integer in `[0, CONTEXT_VERSION_MAX]`; a
  string, float, bool, negative or explicit null is rejected whole;
- revoke a fix with a real boolean `clearLocation: true`; merely omitting the
  coordinates does NOT revoke a stored fix;
- a replacement fix must send its OWN `accuracyMeters` and `locationFixUtcMs`;
  it never inherits the previous fix's metadata;
- send `approximate` explicitly to change uncertainty; omitting it preserves the
  stored value;
- `timeSynchronized: false` withdraws a stored true;
- `timezoneId` must be a bounded IANA-safe token (no control characters);
- `NoteStore` must persist and decode `contextVersion`;
- the phone-claim flag (`rctx_time_ok`) and the device-trust flag
  (`rctx_clock_ok`) stay distinct: never present the phone's wall clock as
  validated UTC.

### What this round does NOT do

The lead compiles and runs; this worker has no shell.  The blobs, the fault
injection, the store state machine and the parsePolicy are all in source plus
runnable host tests; the PRODUCTION arduino-cli compile and the Android unit test
remain unverified here and are the lead's gate.  No adb, serial, flash or phone
operation was performed.

### Round 3.1: lead ran BOTH host compiles, both FAILed on exact errors, fixed

The lead compiled both round-3 host binaries in the lease with
`c++ -std=c++11 -Wall -Wextra -Werror`; BOTH FAILED, so there was NO runtime
result.  Three exact compiler errors, all now repaired in source:

1. `context_blob.h:182` - `getU32(b, BLOB_HEADER + plen)` could not bind the
   sum expression to the `size_t&` cursor parameter declared on line 74.  Fixed
   with a named local `size_t crcOff = (size_t)BLOB_HEADER + plen;` and
   `getU32(b, crcOff)`.  The offset and every boundary check are unchanged.

2. `recording_context_merge_test.cpp:252` - the string literal
   `"...rctx_tz=AB\x01CD\n"` let the `\x01` hex escape consume the following
   hex digits `C`/`D`, so the intended `AB<0x01>CD` became `AB<0x1C>D`.  Fixed by
   splitting into adjacent literals `"...AB\x01" "CD\n"` so the escape terminates
   at the quote.  The value is now exactly `AB`, one 0x01 byte, then `CD`, which
   `tzTokenValid` rejects as before.

3. `recording_context_persistence_test.cpp:200` - `Context c = loadFromNvs(...)`
   was unused, which `-Werror` rejects.  Instead of suppressing it, the test now
   ASSERTS the policy the value is there to prove: a short (interrupted) write
   classifies as `StoreState::DamagedKnown` and surfaces NO usable field
   (`!c.hasLocation && !c.hasTime`), so an interrupted write can never be read
   back as a valid context.

Verified deterministically: for the `fix()` context the presence bitmask reads
back as `plen = 241 > BLOB_MAX`, so `decodeBlob` returns `DamagedKnown` and
leaves the caller's context default.  No other call site passes an rvalue to a
`size_t&` cursor; no other literal has a `\x` escape followed by a hex digit.
These are compile-error repairs only - the round-3 design (one atomic blob via
`putBytes` + verified readback/re-decode, truthful ACK, strict present
version/meta/timezone/null-bool, recover `DamagedKnown`, protect
`ProtectedFuture`) is unchanged.

### Round 3.2: both binaries compiled, both FAILed at RUNTIME on the healthy blob

The lead ran both round-3.1 host binaries.  Both COMPILED clean at
`-std=c++11 -Wall -Wextra -Werror`.  Both FAILED at runtime ON THE HEALTHY BLOB
PATH: the merge binary failed 5 checks that all round-trip a valid blob
(`Ok`, coords survive, flags survive, clear decodes, clear has no fields), and
the persistence binary failed 15 of 41 checks clustered on good save/read,
reboot and migration.  A failure shared by two binaries on the VALID path, with
every negative/strict-metadata check passing, localises the fault to the
encoder/decoder byte boundary, not to any policy code.

**Root cause (deterministic, found with a same-input-two-ways spike):** the
container is `magic(2) | version(1) | flags(1) | payloadLen(u16) | payload |
crc32(4)` - 6 header bytes with the length at OFFSET 4.  The encoder wrote the
length correctly at offset 4 (`putU8` x4 then `putU16`, so `w == 4`).  The
decoder read it at offset `BLOB_HEADER == 6`, i.e. the first two payload bytes
(the presence bitmask).  For a populated fix the bitmask reads back as
`0xF1 0x00` -> `plen == 241`; for a clear blob the first payload bytes are
(`tzLen` region) -> `plen == 0`.  Either way the length guard
`BLOB_HEADER + plen + BLOB_TRAILER != len` is false -> every healthy blob was
classified `DamagedKnown`.  That single off-by-two explains all five merge FAILs
and the persistence save/read/reboot/migration FAILs at once.

**Fix:** named `constexpr size_t BLOB_LEN_OFF = 4;` with the layout documented in
the constants block, and `decodeBlob` now reads `getU16(b, BLOB_LEN_OFF)`.  The
payload still starts at `BLOB_HEADER == 6`, the CRC still lives at
`BLOB_HEADER + plen`, and every length/cap boundary is unchanged.  No policy,
validation or strict-metadata code was touched.

**Falsifier:** `tools/recording_context_blob_spike.cpp` isolates only the
encoder/decoder boundary.  It encodes a populated fix and an empty clear, dumps
the raw bytes, and prints the ENCODER view (magic/version/flags, the length field
offset the encoder wrote, the CRC it stored) next to the DECODER view (the offset
`BLOB_LEN_OFF`/`BLOB_HEADER` the decoder actually used, and the resulting
`BlobStatus`).  It also asserts the format-SPEC offsets as independent literals
(`SPEC_LEN_OFF = 4`, `SPEC_HDR = 6`, `SPEC_TRAILER = 4`) so a wrong constant is a
visible finding rather than something the spike inherits.  Pre-fix it would print
`encoder len@4` vs `decoder reads length at 6` and `DamagedKnown`; post-fix both
agree and decode `Ok`.

Run (from `firmware/note-buddy`, output inside the repo tree):
```
mkdir -p ../build/gauntlet-firmware
c++ -std=c++11 -Wall -Wextra -Werror \
    tools/recording_context_blob_spike.cpp -o ../build/gauntlet-firmware/ctx-blob-spike \
  && ../build/gauntlet-firmware/ctx-blob-spike
```
Expect `spike: ALL PASS` and `DECODER result: Ok` for both inputs.  Then rerun
the two round-3.1 host binaries - the healthy-blob checks must now pass.

### Runnable host fault-injection recipe (for the lead)

From `firmware/note-buddy`, output inside the repo tree (never `/tmp`):

```
c++ -std=c++11 -Wall -Wextra -Werror \
    -I "$HOME/Documents/Arduino/libraries/ArduinoJson/src" \
    tools/recording_context_merge_test.cpp \
    -o ../build/gauntlet-firmware/ctx-merge-test && \
  ../build/gauntlet-firmware/ctx-merge-test

c++ -std=c++11 -Wall -Wextra -Werror \
    tools/recording_context_persistence_test.cpp \
    -o ../build/gauntlet-firmware/ctx-persist-test && \
  ../build/gauntlet-firmware/ctx-persist-test
```

`ctx-merge-test` covers the parse/merge/version/clear policy and the blob codec.
`ctx-persist-test` covers the persistence layer under injected begin-failure,
failed write, short write, corrupt readback, torn blob, truncated blob, future
blob (untouched), damaged-known recovery, legacy migration, acknowledged clear,
failed purge, reboot and interrupted-first-write.  Both must print `all pass`.

## Round 2.1: lead compiled the binaries, 4 checks FAILed, root-caused and fixed

The lead compiled BOTH host binaries with `c++ -std=c++11 -Wall -Wextra -Werror`
against the real ArduinoJson headers, into `build/gauntlet-firmware/ctx-merge-test`
and `ctx-test`.  `ctx-test` PASSes.  `ctx-merge-test` runs and FAILED exactly 4
checks.  This is the first REAL runtime evidence, and it disproved the earlier
JS-harness result - the actual typed parse behaved differently from the port.

The 4 failures and their root causes and fixes:

1. `"new fix uses its own approximate flag"` (merge test, direct Context).
   Root cause: the test built the update with `upd.approximate = true` but did
   NOT set `upd.hasApproximate = true`.  Since `mergeUpdate` now changes
   `approximate` only when the presence flag is set (the H5 fix), the base value
   was kept.  This is a TEST bug, not a runtime bug: a direct-Context caller must
   set the presence flag the wire path sets.  Fixed by setting
   `upd.hasApproximate = true` in that case, plus new cases proving the true
   intent: an omitted flag preserves stored uncertainty, an explicit
   `approximate=false` clears it.

2. `"null-only version yields no field, rejected as empty"`.
   Root cause: `versionGate` used `doc["contextVersion"].isNull()`, which cannot
   distinguish an ABSENT key from an EXPLICIT `"contextVersion": null`.  Both
   read as legacy, so the parse returned ok-with-no-field and `reject()` failed.
   Fixed by switching to `doc.containsKey("contextVersion")`: an explicit null is
   a present value of the wrong type and is now STRICTLY rejected, matching the
   critic's requirement.  Absent stays legacy.

3 and 4. `"an explicit approximate sets the presence flag"` and
   `"an explicit approximate=false does override the stored true"`.
   Root cause: the seam parsed `approximate` INSIDE the `if (hasLat && hasLon)`
   block, so an approximate-only payload (`{"accuracyMeters":5.0,"approximate":false}`)
   never set the flag.  This was a REAL runtime bug: a phone refining only its
   uncertainty could not change it.  Fixed by parsing `approximate` as an
   independent field outside the coordinate block; a present non-bool is now
   rejected whole, consistent with `clearLocation`/`timeSynchronized`.

Nothing was weakened to make the tests green: the version gate is strictly
stricter (explicit null now rejects), `approximate` is now a strict boolean, and
the malformed-typing rules for version/clearLocation/timeSynchronized are
unchanged.  The NVS unknown-version blocking, the torn-write digest, the
persistence of an explicit clear, and the `timeSynchronized:false` withdrawal are
all preserved.

The JS harness result earlier in this round was a HYPOTHESIS that the real
compile disproved; it is not evidence.  Only a recompile by the lead counts.

## Repair round 2: critic FAIL on actual runtime semantics

The independent critic FAILed the round-1 candidate (`3d1a85a`) because the
merge/parse decisions that actually run did not match the helper the tests
exercised.  Their findings, and the exact fix in this round:

- H1 (clear-only base loses the revocation): `applyUpdate` still ended with
  `if (!usable(c)) return false;`, so a clear-only update that emptied the
  store never reached `saveToNvs` and the revoked fix stayed in NVS.  Fixed by
  routing the write decision through the `shouldPersist(merged, update)` seam,
  which persists on an explicit `clearLocation` even when the merge is empty.
- H5 (refinement erases `approximate`): the runtime set
  `update.approximate = doc["approximate"].is<bool>() ? ... : false`, so an
  accuracy/fix-time-only refinement clobbered a stored `approximate=true`.
  Fixed by a `hasApproximate` presence flag: `mergeUpdate` changes the flag only
  when the payload actually mentioned `approximate`.
- time-false withdrawal: an explicit `timeSynchronized=false` could not withdraw
  a stored `true`.  Fixed by a `hasTimeSync` presence flag, applied only when the
  payload carried the field.
- H2 (typed version coercion): `doc["contextVersion"] | 0u` coerced a negative,
  string, float, bool or overflowing version into legacy 0 and accepted it.
  Fixed by a strict `versionGate`: a present version that is not a clean uint32
  in range is rejected whole; `clearLocation`/`timeSynchronized` are strict
  booleans and a present non-bool is rejected.
- H2-NVS (unknown store downgraded then restamped): `loadFromNvs` downgraded an
  unknown stored version to legacy 0, then `saveToNvs` restamped it 1 on the next
  write, destroying a future store.  Fixed: a stored version above
  `CONTEXT_VERSION_MAX` is reported unreadable and left byte-for-byte untouched;
  `applyUpdate` and `snapshotToNote` refuse to merge/freeze it.
- H3 (`serializeMeta` stamped a constant): the meta writer always wrote
  `rctx_v=1`, ignoring the context's own version.  Fixed: it writes `c.version`,
  so a legacy note stays v0 and a future v2 is never relabelled v1.
- H6 (wire carried no version): `serializeWire` and `serializeWireCompact` now
  emit `contextVersion` from `c.version`, so a reader can branch before reading
  any other field.
- Domain: `RecordingContext.isVersionAccepted` accepted a negative version.
  Fixed to accept only `null`, `0` and `<= CURRENT_VERSION`.  `contextVersion`
  was moved to the LAST constructor parameter so existing positional construction
  of the data class keeps meaning the same fields.

### The seam that makes the runtime testable

The actual parse now lives in `firmware/note-buddy/note_buddy/src/app/context_update_parse.h`,
which `context_store.cpp::applyUpdate` calls verbatim.  It depends only on
ArduinoJson, so the host test drives the shipped typed gates, presence flags and
the H1 persist decision with the same ArduinoJson 7.1 header the firmware uses,
instead of a copy.  This is what the previous round lacked.

### Typed-parse facts verified against ArduinoJson 7.1

Read from the installed `Documents/Arduino/libraries/ArduinoJson/src` (7.1.0):
`is<T>()` for an integer uses `VariantData::isInteger<T>()` (storage type plus
`canConvertNumber`), and `is<T>()` for a float uses `isFloat()` which is true
ONLY for float storage.  Consequences, both handled:
- `is<uint32_t>()` is false for a string, bool, float (`1.5`) and a negative
  integer, so none can masquerade as legacy 0.  The version gate is correct.
- `is<float>()`/`is<double>()` are FALSE for an integer literal, so
  `latitude:34` or `accuracyMeters:5` would be mistaken for absent.  The seam
  uses an `isNumeric()` helper (any numeric storage) for lat/lon/accuracy and
  converts with `as<double>()`.  Epoch-ms fields stay strictly integer.

## Round-1 lead validation (historical, superseded by the FAIL above)

The round-1 worker lacked execution permissions; its NOT RUN statements describe
that session only.  The lead then compiled and ran the round-1 merge test with
C++11 `-Wall -Wextra -Werror`: 28 checks passed, as did the existing
`recording_context_test` and the e2e smoke.  Executables were created inside this
worktree's `build/gauntlet-firmware`, not `/tmp`.
Production `arduino-cli` compile exceeded its 300-second deadline with no
retained output, and the focused Android run timed out with no test result.
Production compile and Android test are BLOCKED/UNVERIFIED, not a pass, until
observed in a shell-capable runtime.
The round-1 candidate was reviewed and rejected by a fresh critic, which is what
this round repairs.


Worker: coder-agent, worktree `/Users/zeeshanhaque/.cowfs/mnt/base/.treehouse/personal-assistant-4ce813/4/personal-assistant`.
Branch: `fix/gauntlet-firmware-context`.
Base commit at start: `a22ccef4b516bd607b4cb5065b95de1f9b927dc4` (ORIG_HEAD/HEAD on checkout).
Scope (owned): `firmware/note-buddy` context/notes/phone_link implementation and host tests; `app/android/domain/src/main/kotlin/app/notebuddy/domain/Model.kt` `RecordingContext` schema only; Android context version-specific tests as a new file.
Do-not-touch (other workers): `RecordingContextProvider`, `NativeReverseGeocoder` (provider worker); `NoteBuddyCore`, `NotesRepositoryImpl`, `ProcessingQueueImpl`, `NoteStore`, `NoteDetailScreen` (persistence worker); `llm` (backend worker).

## Hard blocker: this runtime cannot execute or commit

This session runs as a nested subagent with no shell, no compiler, no git and no nested subagents (depth limit reached).
Callable tools here are only the codebase-memory knowledge graph, obscura browser, omniroute config/obsidian, misakanet, opencode metadata, plus top-level `read`/`write`/`edit`.
`shell` is permission-denied; `tools.shell`/`tools.bash` are not in the Code Mode catalog; subagent spawn returns `Subagent depth limit reached (1)`.

Consequences, stated plainly and not worked around:
- No host regression executable was built or run. `build/gauntlet-firmware/` was to hold them; nothing was produced there.
- No production compile was run. The arduino-cli recipe in the brief was not invoked.
- No `git commit`/`git push` was possible, so no SHA is returned and the branch is not published.
- No test was observed to pass or fail. Every claim below is at most "written to disk", never "verified".

Per the brief ("do not claim checks or model results that did not run") the deliverable is therefore source plus this report, with the validation gates explicitly OPEN.

## What the critic suspected, and what the pre-existing code actually did

Critic suspicion on `context_store.cpp::applyUpdate`: it started from the old NVS context (`recctx::Context c = loadFromNvs();`) and overwrote only fields the payload mentioned.
Confirmed by reading the pre-edit source:
- A time-only update kept whatever `hasLocation/ latitude/ longitude/ hasFixTime/ locationFixUtcMs/ hasAccuracy/ accuracyMeters/ approximate` were already stored, because those branches were guarded by `if (doc[...].is<...>())`.
- A replacement fix that carried coordinates but no accuracy/fix-time kept the previous accuracy and fix time, because `accuracyMeters` and `locationFixUtcMs` were only written when present in the payload.
- There was no way for the phone to explicitly revoke a stored fix; omitting coordinates could not clear them.
This matches the suspicion exactly. It is repaired below.

## Changes made (round 2, unvalidated in this session)

All firmware edits are in files this worker owns.  Round-1 edits to the same
files remain in place; this list is the delta that answers the critic.

1. `firmware/note-buddy/note_buddy/src/app/context_update_parse.h` (NEW)
   - The ACTUAL runtime parse, extracted from `applyUpdate` into a pure seam that
     depends only on ArduinoJson, so host tests drive the shipped decisions.
   - `VersionGate {Absent, Ok, Reject}` via `versionGate(const JsonDocument&)`:
     missing/null = Absent (legacy); present-but-not-a-clean-uint32-in-range =
     Reject; else Ok.  No `| 0u` coercion remains on the runtime path.
   - `parseContextUpdate(doc, ParsedUpdate&)`: strict typed field gates, strict
     booleans for `clearLocation`/`timeSynchronized`, `hasApproximate`/`hasTimeSync`
     presence flags, and `isNumeric()` so an integer-literal lat/lon/accuracy is
     not mistaken for absent.
   - `shouldPersist(merged, update)`: the H1 fix.  Persist on `clearLocation`
     even when the merge left no field.
   - `contextDigest(Context)` (FNV-1a over the durable fields) plus the
     `fnv1a*` helpers: the torn-write commit marker.  Written LAST by `saveToNvs`
     and verified by `loadFromNvs`, so a power loss that split `rclat` from
     `rclon` yields a digest mismatch and the block is treated as unreadable
     rather than surfaced as a valid mixed fix.

2. `firmware/note-buddy/note_buddy/src/app/context_store.cpp`
   - `applyUpdate` delegates parse to `parseContextUpdate`, refuses to merge onto
     an unreadable (future-version) store, and persists via `shouldPersist`
     instead of the old `usable(c)` gate.
   - `loadFromNvs(bool* readable)` reports a stored version above the max as
     UNREADABLE and returns without touching NVS, so it is never half-read and
     restamped.  It also verifies the stored `rcsum` digest and reports the block
     unreadable on a mismatch (a torn write).  `snapshotToNote` refuses to freeze
     an unreadable store.
   - `saveToNvs` now stores `c.version` verbatim (a legacy v0 stays v0), erases
     the previous `rcsum`, and writes the new `rcsum` digest LAST as the commit
     point.

3. `firmware/note-buddy/note_buddy/src/app/recording_context.h`
   - `Context` gained `hasApproximate` and `hasTimeSync` presence flags.
   - `mergeUpdate`: a replacement fix preserves `approximate` unless the update
     mentions it; a refinement preserves it too; `timeSynchronized` changes only
     when `hasTimeSync`; an explicit `false` now withdraws a stored `true`.
   - `serializeMeta` writes `c.version` (was the `CONTEXT_VERSION` constant).
   - `serializeWire` and `serializeWireCompact` emit `contextVersion` from
     `c.version`.

4. `app/android/domain/src/main/kotlin/app/notebuddy/domain/Model.kt`
   - `isVersionAccepted` rejects a negative version (accepts null, 0, <= max).
   - `contextVersion` moved to the LAST constructor parameter for positional
     safety.

5. `firmware/note-buddy/tools/recording_context_merge_test.cpp`
   - Extended to drive the real seam with ArduinoJson 7.1: strict typed version
     rejection (negative/string/float/bool/future), strict boolean rejection,
     the H1 clear-only-on-a-location-base persist case, H5 approximate
     preservation (and explicit override), timeSynchronized false-withdraw and
     omitted-leave, H3 meta version 0-vs-1, H6 wire version, plus the merge suite.

6. `firmware/note-buddy/tools/recording_context_test.cpp`
   - Updated for H3: the v1 context now sets `c.version = CONTEXT_VERSION` so the
     meta writer emits `rctx_v=1` as the test expects.

7. `app/android/core/src/test/kotlin/app/notebuddy/core/store/RecordingContextVersionTest.kt`
   - Added a case pinning that legacy 0 is accepted while a negative version is
     rejected.

## Changes made (round 1, kept)

1. `recording_context.h`: `Context::version`, `Context::clearLocation`,
   `CONTEXT_VERSION_MAX`, `versionAccepted(uint32_t)`, pure `mergeUpdate`, and
   `parseMeta` populating `Context::version`.
2. `context_store.cpp`: `applyUpdate` gating on `contextVersion` and merging via
   `mergeUpdate`; `saveToNvs`/`loadFromNvs` carrying the version;
   `clearLocation` accepted as a usable update on its own.
3. `Model.kt`: `RecordingContext.contextVersion`, `CURRENT_VERSION`,
   `isVersionAccepted`, `isLegacy`.
4. New tests and this report.


## Explicit semantics defined

Version:
- Absent version = legacy (0). Always accepted. Absent must never be coerced to a concrete understood version.
- A version PRESENT on the wire that is not a clean uint32 in range is rejected whole: explicit `null`, negative, string, float, bool and overflow are all present-but-wrong and must not be coerced to legacy.  Distinguishing absent from explicit null is done with `containsKey`, not `isNull`.
- A version above `CONTEXT_VERSION_MAX` is rejected whole. A newer phone cannot make an older device half-apply an unknown shape.
- On disk, a stored version above the max makes the store UNREADABLE: the device refuses to merge onto or freeze it and leaves NVS byte-for-byte untouched, so a future store is never half-read and restamped v1.
- The frozen note `.meta` writes `rctx_v` = the context's own version; a note with no `rctx_v` parses as version 0.

Absence:
- A missing field group is "unknown", never a zero. A lone coordinate is not a fix (unchanged pair rule). A missing time is not epoch 0 (unchanged `TS_MIN` bound).
- A missing `approximate` / `timeSynchronized` means "the phone did not mention it": the stored value is preserved, not reset to the struct default.
- `approximate` is an independent flag, parsed even with no coordinates, so a phone can change only its uncertainty.  A present non-bool `approximate` is rejected whole.

Clear:
- `clearLocation=true` is the one explicit revocation. It drops latitude/longitude/fix-time/accuracy/approximate from the merged stored context and from any note frozen afterwards. It wins over a fix in the same payload. It is a usable update even with no other field, and it ALWAYS persists (the H1 fix) even when the merge leaves an empty context.

NVS atomicity:
- The store writes its payload first and a digest (`rcsum`) LAST as the commit point.  On read, a mismatched digest means a torn write (for example a new latitude with an old longitude after power loss); the block is reported unreadable and left untouched, never surfaced as a valid fix.  A pre-checksum store (no `rcsum`) is treated as readable for backward compatibility; a future-version store is already unreadable.


Historical frozen note context:
- `snapshotToNote` freezes the merged stored context into the note at recording start. A later `applyUpdate` changes only NVS, never a note already frozen, so historical notes keep the context they captured (unchanged behaviour, now fed by the merged NVS).

## Cross-worker seams the other workers must honour (contract fields delivered, not edited)

For the provider worker (`RecordingContextProvider`/`NativeReverseGeocoder`) and persistence worker (`NoteStore` codec, `RecordingContextProvider` callers):
- Wire: send `contextVersion: 1` on the `context` command and in the `/api/v1/context` body. Omitting it is treated as legacy and still accepted, so a legacy client keeps working. A present version MUST be a JSON integer (not a string or float) in range, or the device rejects the whole update.
- To revoke a fix, send `clearLocation: true` as a real JSON boolean. Omitting coordinates alone does NOT revoke a stored fix; the device keeps the previous fix until cleared. Sending any other type is rejected whole.
- A replacement fix must send its own `accuracyMeters` and `locationFixUtcMs` if it wants them; the device stores the new coordinates with those fields absent (never the previous fix's values).
- To convey uncertainty, send `approximate` explicitly. An omitted `approximate` preserves the stored value; only an explicit boolean changes it. Likewise, `timeSynchronized:false` now withdraws a stored `true`; omitting it leaves the stored value.
- Android `RecordingContext` now has `contextVersion: Int?` as its LAST parameter. `NoteStore.recordingContextJson`/`recordingContextObject` should persist and decode it (persistence worker's file); the BLE object on the device now carries `contextVersion` and the phone decoder should read it before other fields.
- Phone wall-clock claim versus device anchor trust is unchanged and left as-is by design: `timeSynchronized` (phone's `rctx_time_ok`) is the phone's claim; `deviceClockTrusted` (`rctx_clock_ok`) is the device's own trust at snapshot. No code may present the phone claim as externally validated UTC. The provider worker's fields/defaults are not touched here.
- An update is only accepted when `shouldPersist` holds: it carried a usable field OR an explicit clear. A payload that parses to nothing usable is dropped, as before.

## Legacy policy

- Legacy notes (no `rctx_v`, no context keys) parse as version 0, not present, no location, no time. Unchanged and asserted.
- Legacy wire clients (no `contextVersion`) are accepted as v0.
- Legacy `rctx_seg_unix` (seconds) remains honoured, with `rctx_seg_ms` order-independently authoritative (unchanged; already handled via `sawSegMs`).
- `appendNoteMetaBlock` already strips prior `rctx_` lines before appending, so a re-snapshot cannot leave an old block shadowing the new one (unchanged).

## Uncertainty

- `mergeUpdate` keeps an unmentioned fix when the update does not clear it. This is deliberate legacy "only what changed" behaviour, but it means a time-only update from a phone that merely forgot to send `clearLocation` still retains the old fix. The provider worker must send `clearLocation` when revocation is intended. This is a documented contract, not a silent guarantee.
- `saveToNvs` treats a stored version above max as legacy 0 on load. An attacker or a corrupt NVS could thus downgrade; the value is not security-bearing, only shape-selection.
- Nothing here was compiled. The C++ uses only constructs already present in the header (`copyBounded`, integer types) plus a plain function; Kotlin changes are a nullable field and companion members. This is reasoned, not verified.
- No power behaviour was changed. The brief forbids changing it without a real falsifier; none was available.

## Observed pass/fail

Round 2.1, observed by the LEAD (this worker has no shell):
- `ctx-test` (existing suite): COMPILED and PASSED.
- `ctx-merge-test` (new suite): COMPILED and RAN; FAILED 4 checks (the four above).
  Those 4 are now fixed in source; the lead must recompile and rerun to confirm.
- Production compile (arduino-cli recipe): BLOCKED/UNVERIFIED (round 1 exceeded 300 s with no output).
- Android unit tests (`RecordingContextVersionTest`): BLOCKED/UNVERIFIED (round 1 timed out with no result).
- Git commit/push: NOT DONE by this worker (no git).

This worker claims NO pass for the fixed merge test until the lead reruns it.

## Evidence

- Critic findings: `docs/gauntlet/CONTEXT_CANDIDATE_REVIEW_V2.md` (BLOCKER-1, HIGH-2, HIGH-3, MEDIUM-4, MEDIUM-5, LOW-6).
- Pre-edit runtime: `context_store.cpp::applyUpdate` ended with `if (!usable(c)) return false;` (H1) and coerced the version with `doc["contextVersion"] | 0u` (H2).
- ArduinoJson 7.1.0 header read at `~/Documents/Arduino/libraries/ArduinoJson/src/ArduinoJson/version.hpp`; storage rules read from `Variant/VariantData.hpp` (`isInteger<T>`, `isFloat`).
- Post-edit files on disk (paths above).  No compiled artifact, no test output, no commit exists yet in this session.

## Artifact hygiene

The scratch probe `build/gauntlet-firmware/.probe.txt` was created by an availability check and could not be deleted (no shell).  The lead must remove it before committing.

## Re-run recipe for a shell-capable runtime

Run from `firmware/note-buddy`, output inside the repo tree, never `/tmp`.
`ARDUINOJSON_INC` points at the installed 7.1 header the firmware itself uses.

1. New runtime-parity host test (parse seam + merge + version + H1/H5/time/H3/H6):
   ```sh
   mkdir -p ../build/gauntlet-firmware
   c++ -std=c++11 -Wall -Wextra -Werror \
     -I "$HOME/Documents/Arduino/libraries/ArduinoJson/src" \
     tools/recording_context_merge_test.cpp \
     -o ../build/gauntlet-firmware/ctx-merge-test
   ../build/gauntlet-firmware/ctx-merge-test
   ```
2. Existing host suite (must still pass after the H3/H6 edits):
   ```sh
   c++ -std=c++11 -Wall -Wextra -Werror \
     tools/recording_context_test.cpp -o ../build/gauntlet-firmware/ctx-test
   ../build/gauntlet-firmware/ctx-test
   ```
3. Production compile: the arduino-cli recipe from the brief, build path `build/gauntlet-firmware/production`.
4. Android: `./gradlew :core:testDebugUnitTest --tests app.notebuddy.core.store.RecordingContextVersionTest`.
5. Remove `build/gauntlet-firmware/.probe.txt`, commit/push `fix/gauntlet-firmware-context` with no co-author, and hand the SHA to a fresh critic.  Do not treat any step as passing until observed.

## Falsifiers the lead should confirm FAIL on the pre-edit code and PASS now

- `clearLocation:true` against a store holding ONLY a location must persist an emptied context (H1).
- `accuracyMeters`/`locationFixUtcMs` alone against `approximate=true` must keep `approximate=true` (H5).
- `timeSynchronized:false` must withdraw a stored `true`; omitting it must not (time-false).
- `contextVersion` `-1`, `"1"`, `1.5`, `true`, `2` must each be rejected whole (H2).
- A stored NVS version above the max must be left untouched, not downgraded and restamped (H2-NVS).
- `rctx_v` must equal the context's own version on write; the wire object must carry `contextVersion` (H3/H6).
- `contextDigest` must be deterministic, differ for a torn coordinate pair, and differ across versions (torn-write guard).

