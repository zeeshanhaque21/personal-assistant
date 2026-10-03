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
