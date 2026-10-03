package app.notebuddy.core.device

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Independent critic defects on the recording-context provider, exercised through the REAL provider against a fake
 * [LocationPlatform] and a fake [LocationUpdates]. These tests drive the actual callbacks and the actual
 * cancellation lifecycle, not a renamed helper:
 *
 *  - the update stream is stopped exactly once on success, on timeout and on external cancellation;
 *  - a coarse-only grant is reported approximate even when the carrier attaches an accuracy;
 *  - a revoked permission never re-emits coordinates from the in-memory cache;
 *  - an unknown fix timestamp / accuracy is preserved as unknown, never replaced with "now";
 *  - the latest fix wins by timestamp, and an unknown-timestamp fix is not claimed as the latest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecordingContextProviderLifecycleTest {

    /** A scripted platform: it hands out whatever the test set up, and records every start/stop. */
    private class FakePlatform(
        var fine: Boolean = true,
        var coarse: Boolean = true,
        var provider: String? = "network",
        var lastKnown: RawFix? = null,
    ) : LocationPlatform {
        val started = java.util.concurrent.atomic.AtomicInteger()
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        var lastOnFix: ((RawFix) -> Unit)? = null

        override fun isGranted(permission: String): Boolean = when (permission) {
            android.Manifest.permission.ACCESS_FINE_LOCATION -> fine
            android.Manifest.permission.ACCESS_COARSE_LOCATION -> coarse
            else -> false
        }

        override fun enabledProvider(): String? = provider

        override fun lastKnown(provider: String): RawFix? = lastKnown

        override fun startUpdates(provider: String, onFix: (RawFix) -> Unit): LocationUpdates {
            started.incrementAndGet()
            lastOnFix = onFix
            return LocationUpdates { stopped.incrementAndGet() }
        }
    }

    private fun provider(platform: FakePlatform) = RecordingContextProvider(platform, FakeGeocoder)

    private object FakeGeocoder : ReverseGeocoder {
        override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? = null
    }

    private fun fix(
        lat: Double = 34.0522,
        lon: Double = -118.2437,
        timeMs: Long = 1_790_399_700_000,
        accuracy: Float = 12.0f,
        hasAccuracy: Boolean = true,
    ) = RawFix(lat, lon, timeMs, accuracy, hasAccuracy)

    // ── Defect 1: the update stream must be stopped on every exit path ──────────────────────────────────────

    /** Success: a fix arrives, the continuation resumes, and the stream is stopped exactly once. */
    @Test
    fun theUpdateStreamIsStoppedAfterASuccessfulFix() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        val job = async { p.requestFreshFix(timeoutMs = 5_000L) }
        // Wait for the stream to be registered, then deliver the fix.
        withTimeoutOrNull(2_000L) { while (platform.started.get() == 0) delay(5) }
        platform.lastOnFix!!.invoke(fix(lat = 1.0, lon = 2.0))
        assertTrue(job.await())
        assertEquals(1, platform.started.get())
        assertEquals("the listener must be removed after a fix", 1, platform.stopped.get())
    }

    /** Timeout: no fix arrives; the bounded wait ends and the stream is still stopped. */
    @Test
    fun theUpdateStreamIsStoppedOnTimeout() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        val ok = withTimeoutOrNull(5_000L) { p.requestFreshFix(timeoutMs = 150L) }
        assertFalse(ok!!)
        assertEquals(1, platform.started.get())
        assertEquals("the listener must be removed on timeout", 1, platform.stopped.get())
    }

    /** External cancellation: the caller cancels mid-wait and the stream is stopped. */
    @Test
    fun theUpdateStreamIsStoppedWhenTheRequestIsCancelled() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        val job = async { p.requestFreshFix(timeoutMs = 60_000L) }
        withTimeoutOrNull(2_000L) { while (platform.started.get() == 0) delay(5) }
        job.cancelAndJoin()
        assertEquals(1, platform.started.get())
        assertEquals("the listener must be removed on cancellation", 1, platform.stopped.get())
    }

    /** A refused request (no provider) never registers a stream and stops nothing. */
    @Test
    fun aRefusedRequestRegistersNoStream() = runBlocking {
        val platform = FakePlatform(provider = null)
        val p = provider(platform)
        assertFalse(p.requestFreshFix(timeoutMs = 200L))
        assertEquals(0, platform.started.get())
        assertEquals(0, platform.stopped.get())
    }

    // ── Defect 2: coarse-only grant is approximate even when an accuracy is attached ────────────────────────

    @Test
    fun aCoarseOnlyGrantIsApproximateEvenWithAnAccuracy() {
        val coarse = RecordingContextPolicy.toCachedFix(
            raw = fix(accuracy = 8.0f, hasAccuracy = true),
            hasFine = false,
            hasCoarse = true,
        )
        assertTrue("coarse-only must be approximate", coarse!!.approximate)
        // Fine + reported accuracy is the only precise case.
        val fine = RecordingContextPolicy.toCachedFix(
            raw = fix(accuracy = 8.0f, hasAccuracy = true),
            hasFine = true,
            hasCoarse = true,
        )
        assertFalse("fine + accuracy is precise", fine!!.approximate)
    }

    // ── Defect 3: a revoked permission must not re-emit cached coordinates ──────────────────────────────────

    @Test
    fun aRevokedPermissionDoesNotEmitCachedCoordinates() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        // A fix is cached while the permission is held.
        platform.lastKnown = fix()
        assertTrue(p.hasLocationPermission())
        val first = p.build(nowUtcMs = 1_790_400_000_000)
        assertTrue("a permitted cached fix is emitted", first.has("latitude"))

        // The user revokes location. The in-memory cache must no longer surface.
        platform.fine = false
        platform.coarse = false
        platform.lastKnown = null
        assertFalse(p.hasLocationPermission())
        val after = p.build(nowUtcMs = 1_790_400_000_000)
        assertFalse("a revoked permission must not re-emit cached coordinates", after.has("latitude"))
        assertFalse(after.has("longitude"))
    }

    // ── Defect 4: an unknown timestamp / accuracy stays unknown ─────────────────────────────────────────────

    @Test
    fun anUnknownFixTimestampIsPreservedNotReplacedWithNow() {
        val unknown = RecordingContextPolicy.toCachedFix(
            raw = fix(timeMs = 0L, accuracy = 0f, hasAccuracy = false),
            hasFine = true,
            hasCoarse = true,
        )
        assertNull("an unknown fix time must not be fabricated", unknown!!.fixUtcMs)
        assertNull("an unknown accuracy must stay absent", unknown.accuracyMeters)
    }

    @Test
    fun anUnknownTimestampIsOmittedFromTheWire() = runBlocking {
        val platform = FakePlatform(lastKnown = fix(timeMs = 0L, accuracy = 0f, hasAccuracy = false))
        val p = provider(platform)
        val json = p.build(nowUtcMs = 1_790_400_000_000)
        assertTrue("coordinates survive", json.has("latitude"))
        assertFalse("an unknown fix time is omitted", json.has("locationFixUtcMs"))
        assertFalse("an unknown accuracy is omitted", json.has("accuracyMeters"))
    }

    // ── Defect 5: prefer the latest actual fix by timestamp ─────────────────────────────────────────────────

    @Test
    fun theLatestFixWinsByTimestamp() {
        val older = RecordingContextPolicy.toCachedFix(fix(lat = 1.0, timeMs = 100L), true, true)!!
        val newer = RecordingContextPolicy.toCachedFix(fix(lat = 2.0, timeMs = 200L), true, true)!!
        assertEquals(newer, RecordingContextPolicy.pickLatest(older, newer))
        assertEquals(newer, RecordingContextPolicy.pickLatest(newer, older))
    }

    @Test
    fun anUnknownTimestampIsNotClaimedAsLatestOverAKnownOne() {
        val known = RecordingContextPolicy.toCachedFix(fix(lat = 1.0, timeMs = 100L), true, true)!!
        val unknown = RecordingContextPolicy.toCachedFix(fix(lat = 2.0, timeMs = 0L), true, true)!!
        assertEquals("a timestamped fix beats an undated one", known, RecordingContextPolicy.pickLatest(known, unknown))
        assertEquals(known, RecordingContextPolicy.pickLatest(unknown, known))
    }

    @Test
    fun aNewerInternalCacheBeatsAnOlderPlatformLastKnown() = runBlocking {
        // First build caches a NEWER fix via the platform last-known.
        val platform = FakePlatform(lastKnown = fix(lat = 5.0, timeMs = 500L))
        val p = provider(platform)
        p.build(nowUtcMs = 1_790_400_000_000)
        // The platform then only offers an OLDER last-known; the cache must not regress.
        platform.lastKnown = fix(lat = 6.0, timeMs = 100L)
        val json = p.build(nowUtcMs = 1_790_400_000_000)
        assertEquals(5.0, json.getDouble("latitude"), 1e-9)
        assertEquals(500L, json.getLong("locationFixUtcMs"))
    }

    // ── Representative E2E production seam: build -> wire -> approximate geocode ────────────────────────────

    /**
     * A coarse-only grant end to end through the REAL provider and the REAL production decode: the context the
     * BLE/Wi-Fi path would send is approximate, carries no fabricated fix time, and the reverse geocode of that
     * exact JSON with the approximate flag never claims a street.
     */
    @Test
    fun coarseOnlyContextRoundTripsThroughTheWireAndGeocodesApproximately() = runBlocking {
        val platform = FakePlatform(
            fine = false,
            coarse = true,
            lastKnown = fix(lat = 34.0522, lon = -118.2437, timeMs = 0L, accuracy = 5.0f, hasAccuracy = true),
        )
        val captured = java.util.concurrent.atomic.AtomicReference<GeocodedAddress?>(null)
        val geocoder = object : ReverseGeocoder {
            override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? {
                // The provider/geocoder contract: a coarse fix arrives with approximate=true.
                assertTrue("a coarse fix must geocode as approximate", approximate)
                return GeocodedAddress("Mountain View, CA", "android-geocoder").also { captured.set(it) }
            }
        }
        val p = RecordingContextProvider(platform, geocoder)
        val built = p.build(nowUtcMs = 1_790_400_000_000)
        val domain = app.notebuddy.core.store.NoteCodec.recordingContextObject(built)
        assertTrue("coarse-only is approximate on the wire", domain.approximate)
        assertNull("no fabricated fix time", built.opt("locationFixUtcMs"))
        val enriched = p.withNearbyAddress(built)
        assertEquals("Mountain View, CA", enriched.getString("nearbyAddress"))
        assertEquals("android-geocoder", enriched.getString("geocodingProvider"))
        assertNotNull(captured.get())
    }
}

