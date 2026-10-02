# Recording context: harsh independent critic review

Reviewer: fresh-context critic (separate tree, source read-only)
Candidate: Android `32b475e`, firmware `40ca704`, docs/handoff `a4eaabc` (draft PR #20)
Baseline: `95b2dfa` (last known-good)
Gates reference: `24cfb45:docs/gauntlet/ACCEPTANCE_GATES.md`, Track C + Track E
Leased worktree: `.treehouse/.treehouse/personal-assistant-4ce813/10/personal-assistant`
Branch: `docs/context-candidate-gauntlet`

Every finding is binary-proof where possible. Physical gates remain PENDING; no device was touched.
Host proof below is reproducible; artifacts under `build/gauntlet/`.

---

## What I actually ran (host, independent)

| Check | Command | Result |
|---|---|---|
| Firmware host test (builder's) | `c++ -std=c++11 -Wall -Wextra -Werror firmware/note-buddy/tools/recording_context_test.cpp -o build/gauntlet/recording-context-test && ./build/gauntlet/recording-context-test` | PASS (exit 0) |
| Independent pure-header probe | `c++ -std=c++11 -Wall -Wextra -Werror -I firmware/note-buddy build/gauntlet/independent_probe.cpp -o build/gauntlet/independent_probe && ./build/gauntlet/independent_probe` | 1 FAIL (accuracy finiteness) |
| Garbage/edge parse probe | `build/gauntlet/probe2` | 5 FAIL classes (F3) |
| Android unit + assemble (E1) | `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk rtk proxy ./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1` | BUILD SUCCESSFUL; 152 tests, 0 failures, 0 errors, 2 skipped |
| Firmware compile | not run (arduino-cli, deploy track) | PENDING |

Representative end-to-end sample executed on host: phone build JSON shape -> firmware `applyUpdate` validation -> `.meta` serialize -> firmware wire JSON -> Android `NoteCodec.recordingContextObject` decode. The pure-header halves are exercised by the probes; the ArduinoJson `applyUpdate` half is read-verified, not executed (no host harness).

---

## Severity-ranked findings

### BLOCKER-1 (biggest real gap): reverse geocoding and fresh-fix are dead code, no runtime path

- `RecordingContextProvider.withNearbyAddress(...)` (`app/android/core/src/main/kotlin/app/notebuddy/core/device/RecordingContextProvider.kt:173`) has exactly one reference: its own definition. Nothing calls it.
- `RecordingContextProvider.requestFreshFix(...)` (`.../RecordingContextProvider.kt:122`) likewise has only its own definition. Nothing calls it.
- `ReverseGeocoder.reverse` is called only from inside the unreachable `withNearbyAddress` (`.../RecordingContextProvider.kt:178`).
- `NativeReverseGeocoder` is instantiated at `app/android/core/src/main/kotlin/app/notebuddy/core/NoteBuddyCore.kt:174` and `:184` but never invoked.
- Production callers of `contextProvider.build()` are only `PhoneRecorder.buildRecordingContext` (`.../record/PhoneRecorder.kt:144`) and `DeviceRepositoryImpl` Wi-Fi/BLE send paths (`.../DeviceRepositoryImpl.kt:505,623`). Neither adds an address nor takes a fresh fix.

Repro:
```
rg -n 'withNearbyAddress' .                      # only the definition
rg -n 'requestFreshFix' .                        # only the definition
rg -n '\.reverse\(' app/android --glob '*.kt'    # only inside withNearbyAddress
```
Actual output: each search returns a single hit (the definition).
Consequence: `RecordingContext.nearbyAddress` is always null; `geocodingProvider`/`geocodedAtUtcMs` never set; location is only ever `getLastKnownLocation` (cached), never a fresh foreground fix.

Violated gates: C8 (native async reverse geocoding), part of C7 (fresh fix), and the UI promise in `NoteDetailScreen.kt:643,647` ("Allow location ... to tag new recordings with a nearby address") - the grant has no effect on output.

Minimum fix: call `contextProvider.withNearbyAddress(build())` on a non-blocking coroutine owned by capture at recording start (cancel-safe, bounded), and call `requestFreshFix()` (foreground-only) on the handshake/record path so a stale last-known fix is refreshed when permitted. Persist and display the address. Never block capture.

### BLOCKER-2: BLE context with a location fix exceeds the 240-byte client cap and is silently dropped

- `DeviceRepositoryImpl.kt:763` `BLE_CONTEXT_MAX_BYTES = 240`; `.../DeviceRepositoryImpl.kt:630` returns without sending when over cap: `if (compact.toString().toByteArray(Charsets.UTF_8).size > BLE_CONTEXT_MAX_BYTES) return` - no log, no fallback.
- Measured compact sizes (host): time+tz only = 157 B; **time+tz+location = 265-277 B**.
- Protocol confirms the constraint: `docs/PHONE_LINK_PROTOCOL.md:96` "The phone requests MTU 247; every JSON payload fits in 240 bytes." Firmware `onWrite` (`firmware/.../phone_link.cpp:310-315`) has no chunk reassembly and copies a single ATT write, so >244 B cannot arrive anyway.

Consequence: the moment the user grants location, the BLE handshake never delivers context. Location reaches the device only over Wi-Fi, and the Wi-Fi send happens only inside `transferPending` (`DeviceRepositoryImpl.kt:505`). Device-initiated recordings start via button/always-on with no transfer, so their snapshot uses whatever context was last stored - often time-only or absent.

Violated gates: C1 (context before recording), C3 (full metadata set persisted).

Minimum fix: do not silently drop. Either design a compact encoding under 240 B and always send it, chunk/stream the BLE write with firmware reassembly, or route the location context through a guaranteed path before device-initiated capture. At minimum log the drop and retry over HTTP once Wi-Fi is up.

### HIGH-3: firmware `.meta` parse forges values from garbage (absence vs zero violated on the read path)

`recording_context.h` `parseMeta` (`firmware/note-buddy/note_buddy/src/app/recording_context.h:254-290`), via lenient `parseDouble` (`:228`), `parseInt32` (`:245`), and per-key handling at `:273-281`.

Probe output (`build/gauntlet/probe2`):
```
acc=inf    -> hasAccuracy=1 value=0.000     (corrupt inf/nan/abc/""/./x5 all become 0.0)
acc=1e9    -> hasAccuracy=1 value=1.000     (truncated to 1 m, plausible-looking but wrong)
lat=inf    -> hasLocation=1 lat=0.000       (garbage latitude forges a (0,lon) fix)
lat=abc    -> hasLocation=1 lat=0.000
lat=nan    -> hasLocation=1 lat=0.000
lat=       -> hasLocation=1 lat=0.000
```
Root cause: `parseDouble` returns `0.0` for any non-numeric input (no digit consumed -> ip=0, frac=0); `finiteD(0.0)` is true and `0.0` is in range.

Consequence: a corrupt `.meta` (SD fault, non-atomic `appendNoteMetaBlock` truncate+rewrite at `notes.cpp:317-331`, or hostile value) forges a `(0, lon)` location and/or `accuracyMeters: 0`, which the Android UI renders as a real coordinate and "Accuracy about 0 m" (`NoteDetailScreen.kt:593,597`). This is the C7 "zero mistaken for real" and C3 "flag guessed" failure.

Minimum fix: `parseDouble`/`parseInt32` must return a success flag (consumed at least one digit, ends at value end); `parseMeta` must reject any numeric key whose value did not fully parse. Never default malformed numerics to 0.

### HIGH-4: cold-boot / untrusted-clock notes still advertise a precise `startedAtUtcMs`

`snapshotToNote` (`firmware/.../context_store.cpp:164-188`) always serializes the persisted NVS context, including `rctx_time_ms` (phone context-gather time). `timeReady` is a runtime-only global (`firmware/note-buddy/note_buddy/globals.h:35`), reset false by `rtcSyncSystemFromChip` after a flat-RTC cold boot (`firmware/.../rtc.cpp:95-97`). Segment start is only recorded as `rctx_seg_unix`, only when `timeReady`, and `rctx_seg_unix` has zero readers in firmware or Android (`rg -n 'rctx_seg_unix'` -> writer only, `context_store.cpp:179`).

Consequence: after cold power with no RTC, a note still carries a precise `rctx_time_ms` from a possibly hours-old context; the wire exposes it as `startedAtUtcMs`; `timeSynchronized` reflects the phone's flag, not device clock trust. No elapsed/offline anchor and no device-clock-untrusted marker. Gate C6 expects distrust to be preserved rather than a manufactured precise timestamp.

Minimum fix: when `timeReady == false`, omit `rctx_time_ms` (treat start time unknown) or add an explicit device-clock-untrusted flag plus a segment elapsed anchor; make `rctx_seg_unix` authoritative and expose it on the wire.

### MEDIUM-5: snapshot start time is the context-gather time, not the segment start

`startedAtUtcMs`/`rctx_time_ms` is set from the phone context update, not the segment. `snapshotToNote` (`context_store.cpp:172-187`) writes the context block and appends `rctx_seg_unix` separately; the wire object (`recording_context.h:311-328`) exposes only `startedAtUtcMs`. In always-on mode every segment opened since the last context sync shares one `startedAtUtcMs`.

Consequence: a long always-on run shows one identical "Location at <sync time>" for many segments. C2 is partially met (snapshot at segment open) but the exposed start time is not the segment start.

Minimum fix: expose `rctx_seg_unix` as the note start time; label context fields as "context gathered at", not "recorded at".

### MEDIUM-6: BLE `context` payload bound is inconsistent (240 client / 512 queue / 480 HTTP)

`phone_link.cpp:106` `char body[512]`; `phone_link.cpp:311` rejects `>= 512`; HTTP rejects `> 480` (`phone_link.cpp:835`); Android enforces 240 on BLE (`DeviceRepositoryImpl.kt:763`) and 480 on HTTP (`DeviceHttp.kt:247`). `PHONE_LINK_PROTOCOL.md:41` claims the BLE path is bounded to 512, contradicting the client's 240. Not a security hole (all bounded) but the doc and clients disagree, hiding BLOCKER-2.

Minimum fix: reconcile the documented limit with the enforced client limit and make the drop explicit.

### LOW-7: `rctx_time_ok` semantics

`serializeMeta` (`recording_context.h:184`) writes `rctx_time_ok` from `c.timeSynchronized` (the phone's belief), not the device clock trust (see HIGH-4). Acceptable if documented as a phone-clock flag; it does not express device trust.

---

## Wiring inspected (single-owner BLE seam, bounds, preservation)

- BLE callback `PlCharCallbacks::onWrite` only authenticates, bounds (`>= 512` reject), copies, queues: `phone_link.cpp:306-316`. No metadata mutation in the callback. Good.
- `context` op applies on the drained command queue via `ctxstore::applyUpdate(body)`: `phone_link.cpp:593-599`. Owner-side. Good.
- Wi-Fi `handleContext` is bearer-authorized, bounded 0<len<=480, validated: `phone_link.cpp:831-841`. Good.
- Nested context injection into `GET /api/v1/notes` uses string surgery on the ArduinoJson entry (`phone_link.cpp:730-743`); `ctxObj` is produced by the escaping `serializeWireObject`, so `.meta` injection is not possible (probe-confirmed). Acceptable.
- `writeMetaAll` preserves non-owned keys via `isOwnedMetaKey` (`notes.cpp:308-315,334-370`), so `rctx_*` survives later rewrites (read-verified; `rctx_` not in the owned list). Good, untested on device.
- `appendNoteMetaBlock` is NOT atomic (`notes.cpp:317-331`): truncate then print existing+block. Power loss between truncate and print can lose the whole `.meta`. C5 PENDING; E5/E6 risk; unprovable without hardware.
- Android receive order (`NoteTransfer.kt`): download -> build `Note` with `recordingContext` -> `onNoteTransferred` persists -> `received.add` -> ack last. Matches C5 intent on the phone side (unproven on device).

## Android decode correctness

- `NoteCodec.recordingContextObject` (`NoteStore.kt:89-104`) reads only present fields; `optDoubleOrNull` rejects non-finite (`Json.kt`). JSON null -> null, never 0. Good.
- `RecordingContext.hasLocation` requires both coords (`Model.kt:69`); `isStale` uses fix age (`Model.kt:72-75`). Good.
- Gap: decode does not range-check lat/lon (firmware does). With HIGH-3, a forged 0 survives to the UI.
- `NoteDetailScreen` ContextCard labels approximate/stale/no-location (`NoteDetailScreen.kt:582-615`). Honest as written; not proven on a real viewport (UI gate PENDING).

## Workflow change by builder (inspected, not edited)

Builder added a host-test step to `.github/workflows/firmware-build.yml` in `40ca704`:
```
+      - name: Check recording context policy
+        run: |
+          c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_test.cpp -o recording-context-test
+          ./recording-context-test
```
Verdict: necessary and safe - mirrors the existing `sync_policy_test.cpp` step, no permissions/secrets/deploy change. Not flagged.

---

## Gate status (independent call)

| Gate | Status |
|---|---|
| C1 versioned exchange before recording/transfer | FAIL (BLOCKER-2: location context dropped over BLE; firmware version+ordering OK) |
| C2 snapshot at segment start, all modes | PARTIAL/FAIL (snapshot at segment open OK; exposed start time is context time, `rctx_seg_unix` unread) |
| C3 full metadata set persisted | PARTIAL (fields exist; location commonly absent via BLOCKER-2; accuracy can be forged 0 via HIGH-3) |
| C4 later updates do not rewrite prior note | PASS by construction (snapshot only at open; `writeMetaAll` preserves `rctx_`); untested on device |
| C5 durable persistence before ack | PASS by construction on phone path; firmware `.meta` write non-atomic -> risk |
| C6 clock across standby/reboot/power loss | FAIL (HIGH-4) |
| C7 offline/permission-denied/stale | FAIL (BLOCKER-1 grant has no effect; HIGH-3 mislabels garbage/zero) |
| C8 native async reverse geocoding | FAIL (BLOCKER-1: dead code) |
| E1 Android build + unit tests | PASS (BUILD SUCCESSFUL; 152 tests, 0 fail, 2 skip) |
| E2 firmware build/host tests | Host tests PASS; compile PENDING |
| E3-E8 physical | PENDING (no device) |

## Physical / unprovable here (PENDING, not claimed)

Real clock/location round trip, BLE+Wi-Fi handshake delivery, reverse geocode online/offline, permission deny/grant flows, deep sleep/reboot/cold power, in-place update over `95b2dfa`, two-mode capture/standby endurance, note-screen viewport. No device was used; no adb, no install, no flashing. UI verdicts require equal-viewport evidence, which was not produced.

## Incidental observation

`tsInRange` uses seconds `TS_MIN = 100000000` (1973-03-03) while the comment says "26 Aug 1971". Cosmetic; behavior correct (rejects implausible phone clocks).
