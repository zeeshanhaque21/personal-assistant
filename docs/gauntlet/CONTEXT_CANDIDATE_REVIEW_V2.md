# Recording context: independent harsh critic review V2 (gauntlet round 2)

Reviewer: fresh-context harsh critic, separate tree, source/config/tests read-only.
Candidate: `ebdea97` (PR #20 head) - includes fix pass `e6d5d92` and PR-body `ebdea97`.
Round-1 candidate: `a4eaabc` + Android `32b475e` + firmware `40ca704` (FAILed; doc `b767b31:docs/gauntlet/CONTEXT_CANDIDATE_REVIEW.md`).
Leased worktree: `.treehouse/.treehouse/personal-assistant-4ce813/16/personal-assistant`
Branch: `docs/context-candidate-gauntlet-v2`
Repro artifacts: `build/gauntlet/` (host, reproducible).

Verdict: **FAIL**. One BLOCKER regression introduced by the fix pass, plus two HIGH gaps. The four round-1 blockers are demonstrably fixed on the host, but the fix to BLOCKER-1 (fresh fix gets production callers) was applied on the recording critical path and now blocks capture start by up to 8 s. The original gate ("never block recording for location") was violated by the fix for the previous finding.

Physical gates remain PENDING. No device, no adb, no flash, no cloud.

---

## What I actually ran (host, independent)

| Check | Command | Result |
|---|---|---|
| Firmware host test | `c++ -std=c++11 -Wall -Wextra -Werror tools/recording_context_test.cpp -o build/gauntlet/ct-test && ./build/gauntlet/ct-test` (from `firmware/note-buddy`) | PASS, exit 0 |
| Firmware e2e smoke | `c++ ... tools/recording_context_e2e_smoke.cpp -o build/gauntlet/ct-e2e && ./build/gauntlet/ct-e2e` | all pass, 0 failures |
| Android unit + assemble (E1) | `JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk rtk proxy ./gradlew :core:testDebugUnitTest :app:assembleLiveDebug --console=plain --max-workers=1` | BUILD SUCCESSFUL; 162 tests, 0 failures, 0 errors, 2 skipped |
| Latency harness | `node build/gauntlet/latency_harness.js` | FAIL: capture delayed 8003 ms |

Test-count independently recounted from `core/build/test-results/testDebugUnitTest/*.xml`: 162 / 2 skipped / 0 failures / 0 errors. `RecordingContextEnrichmentTest` result file present with all 10 cases executed.

Firmware compile (sketch byte size) NOT rerun here (arduino-cli deploy track, out of this critic's scope). The `.cpp` host tests compile clean under `-Wall -Wextra -Werror`, which exercises the same `recording_context.h` the sketch includes.

---

## Severity-ranked findings

### BLOCKER-1 (new regression): phone recording start blocks on the fresh-fix timeout

`PhoneRecorder.start()` snapshots context before it opens the session and starts capture:

- `app/android/core/src/main/kotlin/app/notebuddy/core/record/PhoneRecorder.kt:95` `val recordingContext = buildRecordingContext()`
- `:110` `RecorderHub.open(...)`
- `:112` `send(RecorderService.ACTION_START)` - this is what causes `RecorderService.onStartCommand` (`RecorderService.kt:219-226`) to construct the `RecordingLoop` and open `AudioRecord`.

`buildRecordingContext()` (`PhoneRecorder.kt:144-149`) does:

```
runCatching {
    contextProvider.requestFreshFix()          // :146
    val json = contextProvider.build()
    ...
}.getOrNull()
```

`RecordingContextProvider.requestFreshFix()` (`RecordingContextProvider.kt:122-167`) is a real suspension: it registers a listener and `withTimeout(timeoutMs)` with `timeoutMs = LOCATION_TIMEOUT_MS = 8_000L` (`:180`, `:133`). On a cold GPS with no cached fix it suspends until the 8 s timeout (or until a fix arrives). `runCatching` is synchronous - it does not make the await asynchronous, it only swallows failure. So capture start is delayed by up to 8 s of wall clock every phone recording on a bad/GPS-only fix.

Repro (independent of the device, mirrors the shipped call order):

```
node build/gauntlet/latency_harness.js
  context snapshot at +8003ms
  record command  at +8003ms
  capture start   at +8003ms
  FAIL: capture delayed by the fix (8003ms)
```

This is the exact behaviour the approved plan forbade: "never block recording for location" means capture must start immediately from cached/unavailable frozen context; a fresh fix refreshed ahead of a *future* snapshot may never delay the started capture. Round-1 BLOCKER-1 (no production callers) was real and is now fixed, but the fix moved the 8 s await onto the capture path instead of off it.

Secondary: `runCatching` in `buildRecordingContext` also swallows `CancellationException`, so a lifecycle cancellation during the await is reported as a null context rather than propagating - a best-effort path that silently ignores cancellation.

Minimum fix: start capture first, snapshot context without awaiting a fix (use `build()` with only the cached fix, no `requestFreshFix()`), and request the fresh fix on an independent coroutine (or a previous-recording / handshake path) so the next snapshot benefits. Never `await` `requestFreshFix()` before `RecorderHub.open()`/`send(ACTION_START)`. If a fix is required before the snapshot freezes, freeze the snapshot from cache immediately and patch the note's context only if it has not been duplicated into a started recording.

### HIGH-2 (regression of the fix's own claim): BLE handshake awaits the same 8 s fix and holds the connection path

`DeviceRepositoryImpl.setTime(client)` (`DeviceRepositoryImpl.kt:604-614`) calls `sendContextOverBle(client, now)` at `:613`, and `sendContextOverBle` (`:624-644`) awaits `contextProvider.requestFreshFix()` at `:627` before building the compact object. `setTime` is awaited on both connection paths:

- `:180` inside pairing (`connectAndPair`, after `enableNotifications()`), before `refreshStatus()` and `fetchToken` - an 8 s fix timeout delays pair completion and the token fetch.
- `:440` inside `connectStored` (the reconnect path used by every `ensureConnected()`), before `applyStatus(client.refreshStatus())`.

So on a stalled GPS, opening the device link waits up to 8 s on a location fix. This is squarely on the connection/handshake critical path, and it means BLE context delivery (the thing BLOCKER-2 needed) can hold the link. The requirement was: the optional BLE context update must not hold the link/transfer for the fix timeout, and must not turn the notification handshake into a timeout failure. `runCatching { requestFreshFix() }` at `:627` still suspends for the full timeout before the catch can fire.

Minimum fix: request the fresh fix concurrently and do not await it on the handshake; send the compact context from the already-cached fix immediately, then update later if a fresh fix arrives. Or drop `requestFreshFix()` from `sendContextOverBle` entirely and refresh on the same independent path as BLOCKER-1.

### HIGH-3: background geocode persistence is a blind full-note overwrite (lost update) and can resurrect deleted state

`NoteBuddyCore.enrichAddressInBackground` (`NoteBuddyCore.kt:157-164`) launches `enrichAddress` then `notes.upsert(updated)` at `:162`. `enrichAddress` (`:229-239`) builds `note.copy(recordingContext=...)` from the `note` object captured at call time; `withNearbyAddress` does a network geocode with a 5 s per-attempt timeout and up to 2 attempts (`NativeReverseGeocoder.kt`, `GEOCODE_TIMEOUT_MS=5_000`, `MAX_ATTEMPTS=2`), so the `note` snapshot can be ~10 s stale by the time `upsert` runs.

`NotesRepositoryImpl.upsert` (`NotesRepositoryImpl.kt:141-150`) is a blind replace: `store.save(note)` then `next[i] = note`. It does not merge fields and does not check that the note still exists / was not concurrently edited. Consequences:

- A user editing the title, tags, or a speaker label (`setTitle` `:81`, `renameSpeaker` `:92`, `identifySpeaker` `:97`) after the recording but before the geocode returns will have those edits overwritten by the stale `note.copy(...)` carrying the old title/tags/speakers.
- If the user deleted the note during the geocode, `upsert` still calls `store.save(note)` (`:143`), which re-writes `note.json` on disk (the index filter happens after), resurrecting a deleted note's file.

This is the exact hazard the brief named: no overwriting concurrent review/title/speaker changes, and no resurrecting a deleted note.

Minimum fix: make address enrichment a field-level merge under the same `mutex` - re-read the current note, verify it still exists, and write only `recordingContext.nearbyAddress/geocodingProvider/geocodedAtUtcMs`, preserving all other fields; skip if the note is gone.

### MEDIUM-4: `rctx_seg_ms` / legacy `rctx_seg_unix` precedence is order-dependent

`parseMeta` handles both `rctx_seg_ms` (`recording_context.h:331-334`, seconds*1000 for the legacy `rctx_seg_unix` at `:335-337`). Both set `hasSegmentStart/segmentStartUtcMs`; whichever line appears last wins, with no version precedence. The `.meta` writer only emits `rctx_seg_ms` now, but an old note file written by the previous firmware contains `rctx_seg_unix`, and `appendNoteMetaBlock` (`notes.cpp:317-328`) appends a new `rctx_` block without removing the old keys, so a note that already had a legacy block plus a new snapshot can carry both and resolve non-deterministically. Low likelihood given monotonic `claimNoteNumber` (`config_store.cpp:213-219`), but the precedence should be explicit (prefer `rctx_seg_ms`, ignore `rctx_seg_unix` when both are present) and `appendNoteMetaBlock` should strip prior `rctx_` lines before appending.

### MEDIUM-5: data accuracy claim vs 4-dp quantization

`compactWire` (`NoteStore.kt:98-111`) rounds coordinates to 4 dp (`round4`, `:113`) for the BLE form and `NativeReverseGeocoder` uses the same 4-dp grid as its cache key. The firmware e2e smoke confirms the compact object is 180 B with `"latitude":34.0522,"longitude":-118.2437`. 4 dp is ~11 m; the value the device stores and later serves is a quantized fix, not the original. The code correctly marks it `approximate=true` and drops `timezoneId`, which is fine, but the device-side coordinates must not be presented to a user as finer than the 4-dp quantization. No false-accuracy claim found in the wire itself; the doc must state the ceiling.

### LOW-6: `rctx_time_ok` still mirrors the phone flag, not device trust

`serializeMeta` (`recording_context.h:194`) writes `rctx_time_ok` from `c.timeSynchronized` (the phone's belief). The new `rctx_clock_ok` (`:198`) is the device trust. This is acceptable now that `rctx_clock_ok` exists and the Android decode omits `startedAtUtcMs` when absent (`NoteStore.kt:118`, `optLongOrNull`), but the two flags are easy to confuse; document that `rctx_time_ok` is the phone flag and `rctx_clock_ok` is device trust.

---

## Round-1 blocker re-verification (binary, host)

| Round-1 finding | Status at `ebdea97` | Evidence |
|---|---|---|
| B1 fresh fix / geocode dead code | FIXED, but regressed onto the capture path (see BLOCKER-1) | `PhoneRecorder.kt:146`, `DeviceRepositoryImpl.kt:627`, `NoteBuddyCore.kt:157-164,229-239` |
| B2 BLE context with fix > 240 B silently dropped | FIXED | `NoteStore.compactWire` 180 B typical / 180 B worst (`ct-e2e`); explicit `Log.w` on overflow (`DeviceRepositoryImpl.kt:634-637`); no silent drop |
| B3 `.meta` parse forged values from garbage | FIXED | whole-token `parseU64`/`parseDouble`/`parseInt32` (`recording_context.h:237-286`); e2e rejects `inf`, `nan`, `abc`, empty, `1e9` |
| B4 cold-boot precise time without trust | FIXED | `snapshotToNote(..., clockTrusted)` (`context_store.cpp:164-196`); e2e: untrusted wire omits `startedAtUtcMs`, trusted exposes `rctx_seg_ms` |

---

## Gate status (independent call)

| Gate | Status |
|---|---|
| C1 versioned exchange before recording | PARTIAL - BLE path fits now, but handshake can hold 8 s on a fix (HIGH-2) |
| C2 snapshot at segment start, all modes | PARTIAL - snapshot timing OK; capture start itself delayed (BLOCKER-1) |
| C3 full metadata set persisted | PARTIAL - fields present; location on phone recordings delayed/lost when fix times out |
| C4 later updates do not rewrite prior note | FAIL - blind `upsert` overwrite + possible resurrect (HIGH-3) |
| C5 durable persistence before ack | PASS by construction on phone path; firmware `.meta` write still non-atomic |
| C6 clock across standby/reboot/power loss | PASS on host (B4 fixed); device runtime contract PENDING |
| C7 offline/permission-denied/stale | PARTIAL - no-permission returns null/time-only (host-verified); stale-cache age still unlabelled |
| C8 native async reverse geocoding | PASS on host - reachable, own frozen fix, bounded, cached; not awaited on the receipt path |
| E1 Android build + unit tests | PASS - 162 tests, 0 failures, app assembles |
| E2 firmware build/host tests | Host tests PASS; sketch compile PENDING |
| E3-E8 physical | PENDING (no device) |

---

## Physical / unprovable here (PENDING, not claimed)

- ATT MTU negotiation and long-write behaviour on real hardware: only the *size* is proven to fit under the 240/244 budget; no link was exercised.
- Device clock-trust cold reboot and deep-sleep runtime contract: `timeReady`/`rtcSyncSystemFromChip` read-verified, not run.
- Reverse geocoder against a real Android `Geocoder` (rate limits, offline, permission denial): host path uses a fake geocoder only.
- UI display of the address, permission prompts, and latency/power of `requestFreshFix` on a real device.
- Sharing/date integration dependencies (other critics' trees).

No claim is made about these. No device was touched.

---

## Incidental observation

`DeviceRepositoryImpl.kt:632-637` now logs and returns on overflow instead of silently dropping - good, and it turns a silent loss into an observable one. The remaining silent-loss surface is the timeout path: when `requestFreshFix()` times out, the cached/time-only context is sent, which may carry a stale fix with no age label (`CachedFix.fixUtcMs` is sent as `locationFixUtcMs`; a consumer must compute age). Labelling stale fixes is a C7 residual.
