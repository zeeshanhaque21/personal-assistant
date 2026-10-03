# Recording context provider repair (gauntlet, context track)

Builder: coder-agent subagent, leased worktree `.treehouse/personal-assistant-4ce813/2/personal-assistant`.
Branch: `fix/gauntlet-context-provider`.
Owned files: `RecordingContextProvider.kt`, `NativeReverseGeocoder.kt`, two new tests, this report.

This pass fixes the six Android context-lifecycle defects named by the independent context critic. Offline
backfill and the synchronization/version schema are explicitly out of scope here (persistence and firmware/schema
builders own them); no dependency on them was introduced.

## Defects fixed, with evidence

Every fix is proven by a test that FAILED before the production change and PASSES after.

1. LocationManager listener was removed only on cancellation, never on a successful fix.
   The old `requestFreshFix` registered `removeUpdates` inside `invokeOnCancellation` on the success branch only, so
   a delivered fix left the callback registered.
   Fix: one `try/finally` around the bounded wait calls `LocationUpdates.stop()` exactly once on success, timeout
   and cancellation; `stop` is idempotent. The `Dispatchers.Main.immediate` hop was removed (the listener is already
   bound to the main looper via the explicit `Looper.getMainLooper()` argument), which is what made the real
   callback path JVM-testable at all.
   Tests: `theUpdateStreamIsStoppedAfterASuccessfulFix`, `theUpdateStreamIsStoppedOnTimeout`,
   `theUpdateStreamIsStoppedWhenTheRequestIsCancelled`, `aRefusedRequestRegistersNoStream`.

2. A coarse-only grant reported `approximate=false` when the carrier attached an accuracy.
   The old `toFix` set `approximate = !loc.hasAccuracy()`.
   Fix: `RecordingContextPolicy.toCachedFix` sets `approximate = !hasFine || accuracy == null`, so a coarse-only
   grant is approximate even with an accuracy present; only fine plus a reported accuracy is precise.
   Tests: `aCoarseOnlyGrantIsApproximateEvenWithAnAccuracy`, `coarseOnlyContextRoundTripsThroughTheWireAndGeocodesApproximately`.

3. A revoked permission still re-emitted cached coordinates.
   The old `latestFix` returned `cached` when `!hasLocationPermission()`.
   Fix: `latestFix` returns null when the permission is not held, and `build` omits location entirely.
   Test: `aRevokedPermissionDoesNotEmitCachedCoordinates`.

4. An unknown fix timestamp was replaced with `System.currentTimeMillis()`, and an unknown accuracy became zero.
   Fix: `CachedFix.fixUtcMs` is nullable; an unknown time is preserved as unknown and omitted from the wire
   (`locationFixUtcMs` absent). Accuracy stays null when absent or non-positive.
   Tests: `anUnknownFixTimestampIsPreservedNotReplacedWithNow`, `anUnknownTimestampIsOmittedFromTheWire`.

5. A stale last-known fix could win over a newer cached fix.
   The old `latestFix` returned `fresh` unconditionally and `readBestLastKnown` compared only `Location.time`.
   Fix: `RecordingContextPolicy.pickLatest` chooses by timestamp; a known time beats an unknown one.
   Tests: `theLatestFixWinsByTimestamp`, `anUnknownTimestampIsNotClaimedAsLatestOverAKnownOne`,
   `aNewerInternalCacheBeatsAnOlderPlatformLastKnown`.

6. An approximate reverse geocode could claim a precise street or building address.
   The old `NativeReverseGeocoder.format` always used `getAddressLine(0)` (street number plus street) and ignored
   the `approximate` argument and the cache key.
   Fix: `GeoAddressPolicy.format(parts, approximate)` returns locality-level components only when approximate, and
   null when no locality exists rather than falling back to a street. The cache key now includes `approximate`, so
   a precise entry never satisfies an approximate request.
   Tests: `anApproximateLookupNeverClaimsAStreetOrBuilding`, `aPreciseLookupKeepsTheFullAddress`,
   `approximateAndPreciseDoNotShareACacheEntry`, `thePolicyDropsStreetLevelComponentsWhenApproximate`,
   `anUnavailableGeocodeReturnsNullAndNeverThrows`.

## Injectable seam

The provider now takes a `LocationPlatform` (permission, provider choice, last-known, one update stream). The real
`AndroidLocationPlatform` wraps `LocationManager`; tests inject a fake. This drives the real callbacks and the real
cancellation lifecycle rather than a renamed helper. Public constructors `(Context, ReverseGeocoder)` are preserved,
so no caller changed. The geocoder takes a `GeocoderBackend`; `AndroidGeocoderBackend` wraps `Geocoder` and maps
`Address` to the plain `AddressParts`. The `RecordingContextSource` interface and its call sites
(`PhoneRecorder`, `DeviceRepositoryImpl`, `NoteBuddyCore`) are unchanged.

## Failing-first evidence

Compile-before (seam types absent):
```
./gradlew :core:compileDebugUnitTestKotlin
e: .../RecordingContextProviderLifecycleTest.kt: Unresolved reference 'RawFix' / 'LocationPlatform' / 'RecordingContextPolicy' / 'LocationUpdates'
e: .../NativeReverseGeocoderApproximateTest.kt: Unresolved reference 'AddressParts' / 'GeocoderBackend' / 'GeoAddressPolicy'
```

First implementation run, three lifecycle tests failed because `Dispatchers.Main.immediate` is unavailable on the
JVM, so the stream was never registered:
```
RecordingContextProviderLifecycleTest > theUpdateStreamIsStoppedOnTimeout FAILED (expected:<1> but was:<0>)
RecordingContextProviderLifecycleTest > theUpdateStreamIsStoppedWhenTheRequestIsCancelled FAILED (expected:<1> but was:<0>)
RecordingContextProviderLifecycleTest > theUpdateStreamIsStoppedAfterASuccessfulFix FAILED (NullPointerException)
16 tests completed, 3 failed
```
Removing the unnecessary main-dispatcher hop fixed all three and the real code is now exercised on the JVM.

## Proof commands and results

```
cd app/android
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest --console=plain --max-workers=1
# BUILD SUCCESSFUL, tests=336 failures=0 errors=0 skipped=2
```
```
rtk proxy ./gradlew :core:testDebugUnitTest \
  --tests '*RecordingContextProviderLifecycleTest' --tests '*NativeReverseGeocoderApproximateTest' \
  --rerun-tasks --console=plain --max-workers=1
# BUILD SUCCESSFUL
# NativeReverseGeocoderApproximateTest: tests=5 failures=0 errors=0
# RecordingContextProviderLifecycleTest: tests=12 failures=0 errors=0
```
```
rtk proxy ./gradlew :app:compileLiveDebugKotlin --console=plain --max-workers=1
# BUILD SUCCESSFUL  (proves the new constructors still wire into NoteBuddyCore / DeviceRepositoryImpl)
```

Representative end-to-end production seam: `coarseOnlyContextRoundTripsThroughTheWireAndGeocodesApproximately`
runs the REAL `RecordingContextProvider` from a fake platform through `build` to `NoteCodec.recordingContextObject`
and `withNearbyAddress`, asserting `approximate=true` on the wire, no fabricated `locationFixUtcMs`, and that the
approximate geocode never claims a street.

## Blocked / not run

- `:app:assembleLiveDebug` (and therefore the full live APK): blocked by `:app:verifyLiveNativeRuntime`, which
  fails because the gitignored native `.so` libraries are absent in this worktree. Message: "Live native runtime is
  incomplete: libsherpa-onnx-jni.so, ... Run bash core/fetch-libs.sh". This is the pre-existing gate tracked by
  issue #24, not caused by this change. Pure core tests and app Kotlin compilation run without those binaries. No
  fetch-libs.sh run was attempted (large third-party download; outside this subtask).
- Physical device gates (real `LocationManager`, real `Geocoder`, permission prompts, BLE/Wi-Fi delivery):
  PENDING, no device or adb used.
- Offline address backfill: not implemented here (persistence builder owns it).
- Synchronization/version schema: not touched (firmware/schema builder owns it). No dependency required from this
  pass; the wire fields this pass emits are the existing keys only.

## Gate status (this pass)

- Gate C7 (offline / permission-denied / stale): improved. Revoked permission no longer re-emits cached
  coordinates; an unknown timestamp/accuracy is preserved as unknown rather than fabricated; a coarse-only grant is
  labelled approximate. Stale-fix age labelling remains a residual owned elsewhere.
- Gate C8 (native async reverse geocoding): improved. An approximate lookup now returns a locality-level label and
  never a street or building; the precise and approximate results no longer share a cache entry.
- Gate C3 (full metadata set persisted): the approximate flag and the omission of unknown fix fields are now
  correct on the wire.
- Gate C9 (legacy compatibility, absent is not zero): reinforced; an absent fix time is absent, never "now".

## Round 2: critic findings after the first candidate

The independent critic returned FAIL on the first candidate even though all 17 lifecycle tests were green. The
critic's point was that green tests did not cover the harder defects: a relabel-under-downgrade leak, a swallowed
parent cancellation, a lost-update race, an unbounded future timestamp, a missing-flag precision default, and a
hardcoded clock-trust claim. Each is now reproduced fail-first and fixed.

### D1 - a precise cached fix was relabelled as coarse after a downgrade

A fine fix cached while FINE was held was returned by `latestFix` after the user downgraded to coarse-only with no
new last-known, so raw fine coordinates were emitted with `approximate=true`. Two harms: a silent precision
mislabel, and a stale precise location left on the device (the firmware `applyUpdate` merges into the previous
stored context, so omitting location leaves the old one in place).

Fix: `RecordingContextPolicy.mayServeCached(cached, hasFine)` returns true only when the cached fix is already
approximate or FINE is still held. A precise cached fix under a coarse-only grant is dropped, never relabelled.
`build` then emits `clearLocation=true` so the device drops the stale location. A coarse cached fix (already
approximate) still survives a coarse-only grant because that is not a relabel.
Tests: `aFineCachedFixIsDroppedAfterADowngradeToCoarseWithNoLastKnown`, `aCoarseCachedFixSurvivesACoarseOnlyGrant`.

### D1b - sender must advertise the version and clear location

`build` now always emits `contextVersion=1` (matching the firmware `CONTEXT_VERSION`) and emits
`clearLocation=true` whenever no authorized fix is present, including the revoked-permission case. This is the
sender half of the firmware's upcoming `contextVersion 1 / clearLocation true` support; the firmware worker owns
the device side. Test: `theSenderAdvertisesContextVersion1AndClearsLocationWhenRevoked`.

### D2 - a parent cancellation was swallowed by the broad catch

`requestFreshFix` had `catch (t: Throwable)` after `catch (t: TimeoutCancellationException)`, so a parent
`CancellationException` was logged and returned as a plain false. The coroutine then continued as if the request
had merely failed. `NativeReverseGeocoder.lookup` and `reverse` had the same shape: `catch (t: Throwable)` and
`runCatching` both swallowed cancellation and retried.

Fix: rethrow parent cancellation. In `requestFreshFix` the order is now `TimeoutCancellationException` (this
call's own budget, returns false) then `CancellationException` (rethrown) then `Throwable` (logged false). In the
geocoder the `CancellationException` branch calls `currentCoroutineContext().ensureActive()`: a still-active scope
means the exception was this call's own per-attempt timeout, so it retries; a dead parent rethrows. `reverse`
rethrows `CancellationException` explicitly instead of using `runCatching`.
Tests: `aParentCancellationPropagatesOutOfRequestFreshFix`, `anOwnBudgetTimeoutStillReturnsFalse`,
`aParentCancellationStopsTheGeocoderAttempts` (asserts exactly one backend attempt after cancellation).

### D3 - lost-update race on the fix cache

`cached` was a `@Volatile var` with a read-modify-write in both the callback and `latestFix`, so a newer callback
fix could be replaced by an older last-known read. Fix: `cached` is an `AtomicReference<CachedFix?>` and every
write goes through `updateAndGet { current -> pickLatest(current, fix) }`.
Test: `aNewerCallbackFixIsNotClobberedByAnOlderLastKnown`.

### D4 - an unbounded future timestamp dominated forever

A bogus far-future fix time always won `pickLatest`. Fix: `toCachedFix` takes the supplied reference clock and a
documented `MAX_FUTURE_SKEW_MS` (5 minutes); a fix time later than `now + skew` is classified unknown
(`fixUtcMs = null`) instead of trusted as latest. A time inside the skew is accepted.
Tests: `aFarFutureFixTimestampIsClassifiedUnknown`, `aSmallClockSkewInsideTheBoundIsAccepted`.

### D5 - a missing approximate flag defaulted to precise

`reverseGeocodeInto` used `optBoolean("approximate", false)`, so a context with coordinates and no explicit flag
requested a precise street label. Fix: a MISSING flag defaults to `approximate = true` (uncertainty, not
precision); an explicit `false` is still honoured. Test: `aMissingApproximateFlagDefaultsToApproximate`,
`anExplicitPreciseFlagIsHonoured`.

### D6 - harder lifecycle tests

Added a synchronous fix delivered inside `startUpdates` (before the continuation is registered), a `startUpdates`
that throws, a duplicate callback after a fix, and a revocation with no stream. None relies on a poll timeout to
end; each has a bounded `withTimeoutOrNull` guard that would fail rather than hang.
Tests: `aSynchronousFixInsideStartUpdatesIsHandledAndStopped`, `aStartUpdatesThrowIsAPlainFalseWithNoHang`,
`aDuplicateCallbackAfterAFixIsIgnored`, `aRevocationBeforeTheRequestReturnsFalseWithNoStream`.

### D7 - the clock claim was hardcoded true

`build` wrote `timeSynchronized = true` unconditionally, which the critic called out as an unsupported claim. The
claim is now a conservative evidence-backed heuristic: `timeSynchronized = isPlausibleUtc(nowUtcMs)` where
plausible means the phone's UTC instant is between 2020-01-01 and 2100-01-01. An unset or absurd clock is reported
uncertain. This is a phone-anchor plausibility check, not a device clock trust and not a verified NTP claim; the
firmware's own `rctx_clock_ok` is the device-side trust and is a separate signal. The measure limit is stated here
explicitly: no Android API reports NTP synchronization reliably, so this is a range heuristic only.
Test: `anImplausiblePhoneClockIsNotAdvertisedAsSynchronized`.

## Round 2 fail-first evidence

Compile-before, with the new tests in place and production unchanged:
```
e: .../RecordingContextProviderLifecycleTest.kt  Unresolved reference 'contextVersion' / 'clearLocation' / 'pickLatest(nowUtcMs)' / 'toCachedFix(nowUtcMs)'
e: .../NativeReverseGeocoderApproximateTest.kt   Unresolved reference 'launch' (test harness), missing GeocoderBackend cancellation path
```
`anImplausiblePhoneClockIsNotAdvertisedAsSynchronized` failed against the old hardcoded `timeSynchronized = true`.
`aFineCachedFixIsDroppedAfterADowngradeToCoarseWithNoLastKnown` failed by observing `approximate=true` on a fix
whose cached value was precise. `aFarFutureFixTimestampIsClassifiedUnknown` failed with a non-null `fixUtcMs`.
`aMissingApproximateFlagDefaultsToApproximate` failed with `seen = false`.

## Round 2 proof commands and results

```
cd app/android
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest --console=plain --max-workers=1
# BUILD SUCCESSFUL, FINAL tests=353 failures=0 errors=0 skipped=2
```
```
rtk proxy ./gradlew :app:compileLiveDebugKotlin --console=plain --max-workers=1
# BUILD SUCCESSFUL  (constructors still wire into NoteBuddyCore / DeviceRepositoryImpl with the new wire fields)
```
Per-class after round 2:
```
NativeReverseGeocoderApproximateTest:  tests=8 failures=0 errors=0
RecordingContextProviderLifecycleTest: tests=25 failures=0 errors=0
```
A transient `Unable to delete directory .../test-results/testDebugUnitTest/binary` (stale Gradle lock) caused one
spurious task failure; removing the stale `binary` directory and rerunning was clean. Not a test failure.

## Round 2 scope notes

- The new wire keys `contextVersion` and `clearLocation` are emitted by the owned `build`. Carrying them through
  `NoteCodec.recordingContextObject`, the domain `RecordingContext`, and `compactWire` is owned by the
  persistence/domain builder; the firmware side (`CONTEXT_VERSION`, `clear_location`) is owned by the firmware
  worker. This pass emits them and documents the dependency; it did not edit those files.
- No adb, serial, or shared hardware was used. Physical-device gates remain PENDING.

## Round 3 candidate eec8469

Round 3 addresses the fourteen failures the independent round-2 scratch critic suite reported at 5a5851f, plus the
round-3 direction to separate a real clear intent from a transient absence.

Source changed (owned only): `app/android/core/src/main/kotlin/app/notebuddy/core/device/RecordingContextProvider.kt`
and `app/android/core/src/main/kotlin/app/notebuddy/core/device/NativeReverseGeocoder.kt`.
Tests changed (owned only): `RecordingContextProviderLifecycleTest.kt` (36 tests) and
`NativeReverseGeocoderApproximateTest.kt` (14 tests).

### What changed

- `clearLocation` is emitted only on a real clear intent. A full permission revoke always clears. A cached fix that
  the CURRENT grant no longer covers (a genuine downgrade) clears when no authorized replacement exists. A healthy
  cold start with no fix, location services off, a transient request timeout, or an unknown provider omits both the
  location and the clear key, so the device's stored valid fix is not erased by an implicit absence.
- The cache is read AFTER `latestFix`, because reading `lastKnown` may synchronously fire a stream callback that
  writes the cache. A fix landing mid-read is served and is never mistaken for a clear.
- The FINE grant is captured into each fix at the moment it is taken (`capturedFineGrant`), independently of the
  `approximate` flag. A fine fix with an unknown accuracy reads `approximate = true` yet is raw fine-grade
  coordinates and is not relabelled and served after a downgrade to coarse.
- An unauthorized cached fix is excluded from selection BEFORE `pickLatest`, so an authorized coarse last-known is
  not shadowed by a newer precise cache. It is retained, not evicted, so a later FINE regrant can serve it again.
- `requestFreshFix` calls `currentCoroutineContext().ensureActive()` on its own-timeout branch before returning, so
  an enclosing `withTimeout` cancellation propagates instead of being swallowed as an own timeout.
- `reverseGeocodeInto` treats a raw JSON `approximate` that is null, a string, or any non-boolean as conservative
  `true`; only an explicit JSON boolean `false` means precise.
- `timeSynchronized` is now an evidence-backed phone-clock BELIEF: it is true only when Android `AUTO_TIME` reads on
  AND no known GPS time conflicts with the phone clock by more than the documented skew (`MAX_GPS_CLOCK_SKEW_MS`).
  An unreadable setting, auto-time off, or a proven GPS conflict reports false. The year-range heuristic is removed.
  This is a belief, not a verified UTC guarantee; it never touches the network and never blocks record start.
- When the phone clock is not trusted (auto-time not confirmed), it no longer censures the fix's own GPS time: a
  fresh fix keeps its reported UTC time instead of being classified unknown.
- The geocoder now distinguishes an UNAVAILABLE backend (retryable, do not record a permanent empty) from an
  AVAILABLE backend returning no address (a definite empty for that coordinate, not retryable) via
  `GeocoderBackend.isAvailable()`. This is the contract the persistence backfill needs.

### Round 3 proof commands and results

```
cd app/android
JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
ANDROID_HOME=/Users/zeeshanhaque/Library/Android/sdk \
rtk proxy ./gradlew :core:testDebugUnitTest --console=plain --max-workers=1
# BUILD SUCCESSFUL, suites=45 tests=370 failures=0 errors=0
```
```
rtk proxy ./gradlew :app:compileLiveDebugKotlin --console=plain --max-workers=1
# BUILD SUCCESSFUL
```
Owned classes after round 3:
```
RecordingContextProviderLifecycleTest: tests=36 failures=0 errors=0
NativeReverseGeocoderApproximateTest:  tests=14 failures=0 errors=0
```
Critic scratch suite `build/gauntlet-provider-critic-round2` (37 tests) run against eec8469 with its `init.gradle`:
```
rtk proxy ./gradlew -I <repo>/build/gauntlet-provider-critic-round2/init.gradle \
  :core:testDebugUnitTest --tests '*GauntletRound2CriticTest' --console=plain --max-workers=1
# 37 tests, 4 failures, 0 errors  (was 14 failures at 5a5851f)
```

### Round 3 remaining critic failures: all outside this lease's ownership

- `e5_blePathCarriesExplicitClearOnRevoke`, `e6_blePathCarriesContextVersion`:
  `NoteCodec.compactWire` (in `app/android/core/src/main/kotlin/app/notebuddy/core/store/NoteStore.kt`) does not
  carry `clearLocation` or `contextVersion`. The owned `build` EMITS both (proven by the owned tests
  `aFullRevokeEmitsClearAndVersion` and the `contextVersion` assertions), so the drop is in the persistence
  codec, which is not editable from this lease. Exact need: `NoteCodec.recordingContextObject` must read the two
  keys into the domain `RecordingContext`, and `compactWire` must emit them. The firmware side (`CONTEXT_VERSION`,
  `clear_location`) is owned by the firmware worker.
- `d5e_productionPathLegacyPayloadWithoutFlag`: `NoteCodec.recordingContextObject` defaults `approximate` to
  `false` (the domain default), so the flag is lost on the round trip and the geocoder is asked for a precise
  street for a legacy payload with no flag. Inside the owned geocoder the flag handling is correct (the owned tests
  `aMissingApproximateFlagDefaultsToApproximate`, `aJsonNullApproximateFlagDefaultsToApproximate`,
  `aStringApproximateFlagDefaultsToApproximate`, `aNumericApproximateFlagDefaultsToApproximate` pass). Exact need:
  the persistence codec must carry the flag as unknown rather than defaulting it to false.
- `f2_rangeEdges`: this critic test asserts the OLD year-range `timeSynchronized` semantics (false before 2020,
  true at 2020, false after 2100). Round 3 replaces that heuristic with the AUTO_TIME belief, which is the directed
  change. The critic's `P` fake does not override `autoTimeEnabled()` (it defaults to null, uncertain), so all three
  edges read false. The test is superseded by the new specification, not a regression.

### Round 3 scope notes

- No file outside the four owned paths was edited. No new dependency was added. No co-author trailer.
- No adb, serial, or shared hardware was used. Physical-device gates remain PENDING.
- The owned branch `fix/gauntlet-context-provider` is pushed at eec8469.
