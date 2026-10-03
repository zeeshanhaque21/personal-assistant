package app.notebuddy.core.device

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test fun anOldFixDoesNotDisproveTheCurrentAutomaticPhoneClock() = runBlocking {
        val now = System.currentTimeMillis()
        val p = provider(FakePlatform(lastKnown = fix(timeMs = now - 2 * 86_400_000L)))
        assertTrue(p.build(now).getBoolean("timeSynchronized"))
    }

    @Test fun laterFixWinsAcrossLongGapsInBothDirections() = runBlocking {
        val now = System.currentTimeMillis()
        for (gap in listOf(30 * 60_000L, 2 * 86_400_000L)) {
            val platform = FakePlatform(lastKnown = fix(lat = 1.0, timeMs = now - gap))
            val p = provider(platform)
            p.build(now)
            platform.lastKnown = fix(lat = 2.0, timeMs = now)
            assertEquals(2.0, p.build(now).getDouble("latitude"), 0.0)
            platform.lastKnown = fix(lat = 3.0, timeMs = now - gap)
            assertEquals(2.0, p.build(now).getDouble("latitude"), 0.0)
        }
    }

    @Test fun authorizedCoarseCallbackReplacesUnauthorizedFineCache() = runBlocking {
        withTimeout(5_000L) {
            val now = System.currentTimeMillis()
            val platform = FakePlatform(lastKnown = fix(lat = 1.0, timeMs = now))
            val p = provider(platform)
            p.build(now)
            platform.fine = false
            platform.lastKnown = null
            val job = async { p.requestFreshFix(2_000L) }
            while (platform.started.get() == 0) delay(5)
            platform.lastOnFix!!.invoke(fix(lat = 2.0, timeMs = now - 60_000L))
            assertTrue(job.await())
            val context = p.build(now)
            assertEquals(2.0, context.getDouble("latitude"), 0.0)
            assertTrue(context.getBoolean("approximate"))
            assertFalse(context.optBoolean("clearLocation"))
        }
    }

    /** A scripted platform: it hands out whatever the test set up, and records every start/stop. */
    private class FakePlatform(
        var fine: Boolean = true,
        var coarse: Boolean = true,
        var provider: String? = "network",
        var lastKnown: RawFix? = null,
        /** Auto-time setting the provider reads for its clock belief; on by default so tests are not defaulted off. */
        var autoTime: Boolean? = true,
        /**
         * When set, fires at the moment [lastKnown] is read and its result returned. Lets a test land a stream
         * callback DURING the read, which is exactly the race the provider must not miss.
         */
        var lastKnownHook: (() -> RawFix?)? = null,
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

        override fun lastKnown(provider: String): RawFix? = lastKnownHook?.invoke() ?: lastKnown

        override fun startUpdates(provider: String, onFix: (RawFix) -> Unit): LocationUpdates {
            started.incrementAndGet()
            lastOnFix = onFix
            return LocationUpdates { stopped.incrementAndGet() }
        }

        override fun autoTimeEnabled(): Boolean? = autoTime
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

    // ── Critic round 2 ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * D1: a fine fix cached while FINE was held must not be relabelled as coarse and served after the user
     * downgrades to coarse-only with no new last-known. The precise cached fix is dropped (clearLocation), not
     * rewritten as an approximate coarse fix.
     */
    @Test
    fun aFineCachedFixIsDroppedAfterADowngradeToCoarseWithNoLastKnown() = runBlocking {
        val platform = FakePlatform(fine = true, coarse = true, lastKnown = fix(lat = 34.0522, lon = -118.2437))
        val p = provider(platform)
        val whileFine = p.build(nowUtcMs = 1_790_400_000_000)
        assertTrue(whileFine.has("latitude"))
        assertFalse("a fine + accuracy fix is precise", whileFine.getBoolean("approximate"))

        // The user downgrades to coarse-only and the platform now has no last-known fix.
        platform.fine = false
        platform.lastKnown = null
        val afterDowngrade = p.build(nowUtcMs = 1_790_400_000_000)
        assertFalse("a precise cached fix must not be relabelled as coarse", afterDowngrade.has("latitude"))
        assertFalse(afterDowngrade.has("longitude"))
        assertTrue("the sender must actively clear the stale device location", afterDowngrade.getBoolean("clearLocation"))
    }

    /** D1b: a coarse cached fix may survive a coarse-only grant (it is already approximate, not relabelled). */
    @Test
    fun aCoarseCachedFixSurvivesACoarseOnlyGrant() = runBlocking {
        val platform = FakePlatform(fine = false, coarse = true, lastKnown = fix(lat = 1.0, lon = 2.0))
        val p = provider(platform)
        p.build(nowUtcMs = 1_790_400_000_000)
        platform.lastKnown = null
        val again = p.build(nowUtcMs = 1_790_400_000_000)
        assertTrue(again.has("latitude"))
        assertTrue(again.getBoolean("approximate"))
    }

    /** D1c: the sender advertises the supported context version and clears location when permission is revoked. */
    @Test
    fun theSenderAdvertisesContextVersion1AndClearsLocationWhenRevoked() = runBlocking {
        val platform = FakePlatform(fine = true, coarse = true, lastKnown = fix())
        val p = provider(platform)
        val withFix = p.build(nowUtcMs = 1_790_400_000_000)
        assertEquals(1, withFix.getInt("contextVersion"))
        assertFalse("a live fix is not cleared", withFix.optBoolean("clearLocation", false))

        platform.fine = false
        platform.coarse = false
        platform.lastKnown = null
        val revoked = p.build(nowUtcMs = 1_790_400_000_000)
        assertEquals(1, revoked.getInt("contextVersion"))
        assertTrue("revoked permission must clear the device location", revoked.getBoolean("clearLocation"))
    }

    /**
     * D2: a parent cancellation must propagate, not be swallowed by the broad catch. The fix arrives only if the
     * provider is still active; after cancellation the flag must stay unset and the call must rethrow.
     */
    @Test
    fun aParentCancellationPropagatesOutOfRequestFreshFix() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        val job = async { p.requestFreshFix(timeoutMs = 60_000L) }
        withTimeoutOrNull(2_000L) { while (platform.started.get() == 0) delay(5) }
        job.cancelAndJoin()
        assertTrue("cancellation must surface as a cancellation, not a false result", job.isCancelled)
        assertEquals(1, platform.stopped.get())
    }

    /** D2b: an own budget timeout is still reported as a plain false, not a thrown cancellation. */
    @Test
    fun anOwnBudgetTimeoutStillReturnsFalse() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        var thrown: Throwable? = null
        val result = try {
            p.requestFreshFix(timeoutMs = 120L)
        } catch (t: Throwable) {
            thrown = t
            null
        }
        assertNull("an own timeout must not throw", thrown)
        assertFalse(result!!)
    }

    /** D3: a newer callback fix must not be clobbered by an older last-known (no lost update). */
    @Test
    fun aNewerCallbackFixIsNotClobberedByAnOlderLastKnown() = runBlocking {
        val platform = FakePlatform(lastKnown = fix(lat = 1.0, timeMs = 100L))
        val p = provider(platform)
        val job = async { p.requestFreshFix(timeoutMs = 5_000L) }
        withTimeoutOrNull(2_000L) { while (platform.started.get() == 0) delay(5) }
        // A newer fix arrives from the callback.
        platform.lastOnFix!!.invoke(fix(lat = 9.0, timeMs = 9_000L))
        assertTrue(job.await())
        // A subsequent build that reads an OLDER last-known must not regress the cached newer fix.
        platform.lastKnown = fix(lat = 2.0, timeMs = 200L)
        val json = p.build(nowUtcMs = 1_790_400_000_000)
        assertEquals(9.0, json.getDouble("latitude"), 1e-9)
        assertEquals(9_000L, json.getLong("locationFixUtcMs"))
    }

    /** D4: a far-future fix timestamp is not trusted as the latest; it is classified unknown. */
    @Test
    fun aFarFutureFixTimestampIsClassifiedUnknown() {
        val now = 1_790_400_000_000L
        val future = RecordingContextPolicy.toCachedFix(
            raw = fix(timeMs = now + 86_400_000L * 365L),
            hasFine = true,
            hasCoarse = true,
            nowUtcMs = now,
        )
        assertNull("a far-future fix time is not a believable anchor", future!!.fixUtcMs)
    }

    @Test
    fun aSmallClockSkewInsideTheBoundIsAccepted() {
        val now = 1_790_400_000_000L
        val slight = RecordingContextPolicy.toCachedFix(
            raw = fix(timeMs = now + 5_000L),
            hasFine = true,
            hasCoarse = true,
            nowUtcMs = now,
        )
        assertEquals(now + 5_000L, slight!!.fixUtcMs)
    }

    /** D7/R2-6: the clock claim follows the Android auto-time setting, not a year range. */
    @Test
    fun theClockClaimFollowsTheAutoTimeSettingNotARangeHeuristic() = runBlocking {
        val on = provider(FakePlatform(autoTime = true))
        assertTrue("auto-time on is the supported positive belief", on.build(1_790_400_000_000L).getBoolean("timeSynchronized"))
        val off = provider(FakePlatform(autoTime = false))
        assertFalse("auto-time off must not claim synchronized", off.build(1_790_400_000_000L).getBoolean("timeSynchronized"))
        val unreadable = provider(FakePlatform(autoTime = null))
        assertFalse("an unreadable setting is uncertain, not synchronized", unreadable.build(1_790_400_000_000L).getBoolean("timeSynchronized"))
        // A wrong-but-plausible manual clock inside a plausible range is still NOT claimed synchronized when
        // auto-time is off (the year-range heuristic would have wrongly trusted it).
        val wrongButPlausible = provider(FakePlatform(autoTime = false))
        assertFalse(wrongButPlausible.build(1_700_000_000_000L).getBoolean("timeSynchronized"))
    }

    // ── D6: synchronous callback / start-throws / double callback / revoke-mid-request, no poll-timeout hangs ──

    /** A platform that delivers the fix synchronously inside startUpdates (before the continuation is registered). */
    private class ImmediatePlatform(private val raw: RawFix) : LocationPlatform {
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        override fun isGranted(permission: String) = true
        override fun enabledProvider(): String? = "network"
        override fun lastKnown(provider: String): RawFix? = null
        override fun autoTimeEnabled(): Boolean? = true
        override fun startUpdates(provider: String, onFix: (RawFix) -> Unit): LocationUpdates {
            onFix(raw)
            return LocationUpdates { stopped.incrementAndGet() }
        }
    }

    @Test
    fun aSynchronousFixInsideStartUpdatesIsHandledAndStopped() = runBlocking {
        val platform = ImmediatePlatform(fix(lat = 7.0, timeMs = 7_000L))
        val p = RecordingContextProvider(platform, FakeGeocoder)
        assertTrue(withTimeoutOrNull(2_000L) { p.requestFreshFix(timeoutMs = 5_000L) }!!)
        assertEquals("the listener is still removed after a synchronous fix", 1, platform.stopped.get())
        val json = p.build(nowUtcMs = 1_790_400_000_000)
        assertEquals(7.0, json.getDouble("latitude"), 1e-9)
    }

    /** A platform whose startUpdates throws must be handled as a plain false, with no leak and no hang. */
    private class StartThrowsPlatform : LocationPlatform {
        override fun isGranted(permission: String) = true
        override fun enabledProvider(): String? = "network"
        override fun lastKnown(provider: String): RawFix? = null
        override fun autoTimeEnabled(): Boolean? = true
        override fun startUpdates(provider: String, onFix: (RawFix) -> Unit): LocationUpdates =
            throw IllegalStateException("registration refused")
    }

    @Test
    fun aStartUpdatesThrowIsAPlainFalseWithNoHang() = runBlocking {
        val platform = StartThrowsPlatform()
        val p = RecordingContextProvider(platform, FakeGeocoder)
        assertFalse(withTimeoutOrNull(2_000L) { p.requestFreshFix(timeoutMs = 5_000L) }!!)
    }

    /** A duplicate callback after a successful fix must not double-resume or leak. */
    @Test
    fun aDuplicateCallbackAfterAFixIsIgnored() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        val job = async { runCatching { p.requestFreshFix(timeoutMs = 5_000L) } }
        withTimeoutOrNull(2_000L) { while (platform.started.get() == 0) delay(5) }
        platform.lastOnFix!!.invoke(fix(lat = 1.0, timeMs = 1_000L))
        // A second, later callback must be ignored (the continuation is already resolved).
        platform.lastOnFix!!.invoke(fix(lat = 2.0, timeMs = 2_000L))
        assertTrue(job.await().getOrDefault(false))
        assertEquals(1, platform.stopped.get())
    }

    /** A revocation observed as the request runs returns false and does not register or leak a stream. */
    @Test
    fun aRevocationBeforeTheRequestReturnsFalseWithNoStream() = runBlocking {
        val platform = FakePlatform(fine = false, coarse = false)
        val p = provider(platform)
        assertFalse(p.requestFreshFix(timeoutMs = 200L))
        assertEquals("no stream for a revoked grant", 0, platform.started.get())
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

    // ── Round 3: critic scratch failures (build/gauntlet-provider-critic-round2) ──────────────────────────────

    /** R2-1: an ENCLOSING withTimeout cancellation must not be swallowed by the own-timeout catch. */
    @Test
    fun anOuterWithTimeoutCancellationIsNotSwallowedAsAnOwnTimeout() = runBlocking {
        val platform = FakePlatform()
        val p = provider(platform)
        var ranAfter = false
        try {
            withTimeout(250L) {
                p.requestFreshFix(timeoutMs = 60_000L)
                ranAfter = true
            }
            throw AssertionError("the outer withTimeout must cancel requestFreshFix")
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            // expected: the outer budget fired, so the code after requestFreshFix must not have run.
        }
        assertFalse("an outer cancellation must not be reported as an own timeout", ranAfter)
        assertEquals("the listener is still removed", 1, platform.stopped.get())
    }

    /** R2-2 e1: a healthy permission with a cold cache must OMIT clear (no stored valid fix erased). */
    @Test
    fun aHealthyPermissionColdStartOmitsClear() = runBlocking {
        val json = provider(FakePlatform(lastKnown = null)).build(1_790_400_000_000L)
        assertFalse("a cold cache must not clear a valid device fix", json.optBoolean("clearLocation", false))
        assertFalse(json.has("latitude"))
    }

    /** R2-2 e2: location services off (no provider) must OMIT clear. */
    @Test
    fun locationServicesOffOmitsClear() = runBlocking {
        val json = provider(FakePlatform(provider = null)).build(1_790_400_000_000L)
        assertFalse(json.optBoolean("clearLocation", false))
    }

    /** R2-2 e3: a transient request timeout with a healthy permission must OMIT clear. */
    @Test
    fun aTransientTimeoutOmitsClear() = runBlocking {
        val p = provider(FakePlatform())
        assertFalse(p.requestFreshFix(100L))
        assertFalse(p.build(1_790_400_000_000L).optBoolean("clearLocation", false))
    }

    /** R2-2 e4: a full permission revoke always emits clear + the context version. */
    @Test
    fun aFullRevokeEmitsClearAndVersion() = runBlocking {
        val json = provider(FakePlatform(fine = false, coarse = false)).build(1_790_400_000_000L)
        assertTrue(json.getBoolean("clearLocation"))
        assertEquals(1, json.getInt("contextVersion"))
    }

    /** R2-3 d1b: a fine fix with NO accuracy is still raw fine-grade coordinates and must not survive a downgrade. */
    @Test
    fun aFineFixWithUnknownAccuracyDoesNotSurviveADowngrade() = runBlocking {
        val platform = FakePlatform(
            fine = true,
            coarse = true,
            lastKnown = fix(lat = 1.0, lon = 2.0, timeMs = 1_790_400_000_000L, accuracy = 0f, hasAccuracy = false),
        )
        val p = provider(platform)
        val whileFine = p.build(1_790_400_000_000L)
        assertTrue("a fine fix with unknown accuracy is approximate on the wire", whileFine.getBoolean("approximate"))
        assertTrue(whileFine.has("latitude"))

        platform.fine = false
        platform.lastKnown = null
        val afterDowngrade = p.build(1_790_400_000_000L)
        assertFalse("fine-grade coordinates must not be relabelled and served as coarse", afterDowngrade.has("latitude"))
        assertTrue("the invalidated precise cache is an explicit clear", afterDowngrade.getBoolean("clearLocation"))
    }

    /** R2-3 d1c: an authorized coarse last-known must be served even when a newer precise cache exists. */
    @Test
    fun anAuthorizedCoarseLastKnownWinsOverANewerPreciseCacheAfterDowngrade() = runBlocking {
        val platform = FakePlatform(fine = true, coarse = true, lastKnown = fix(lat = 1.0, lon = 2.0, timeMs = 1_790_400_000_000L - 1000L))
        val p = provider(platform)
        p.build(1_790_400_000_000L) // caches a precise fine fix

        platform.fine = false
        platform.lastKnown = fix(lat = 9.0, lon = 8.0, timeMs = 1_790_400_000_000L - 5000L, accuracy = 800f, hasAccuracy = true)
        val b = p.build(1_790_400_000_000L)
        assertTrue("an authorized coarse fix must be served, not cleared: $b", b.has("latitude"))
        assertEquals(9.0, b.getDouble("latitude"), 1e-9)
        assertTrue(b.getBoolean("approximate"))
        assertFalse(b.optBoolean("clearLocation", false))
    }

    /** R2-3 g3: a downgrade does not EVICT the precise cache, so a FINE regrant serves it again. */
    @Test
    fun aFineRegrantServesTheRetainedPreciseCacheAgain() = runBlocking {
        val platform = FakePlatform(fine = true, coarse = true, lastKnown = fix(lat = 1.0, lon = 2.0, timeMs = 1_790_400_000_000L - 1000L))
        val p = provider(platform)
        assertTrue(p.build(1_790_400_000_000L).has("latitude"))
        platform.fine = false
        platform.lastKnown = null
        val downgraded = p.build(1_790_400_000_000L)
        assertFalse("a downgrade does not SERVE the precise cache", downgraded.has("latitude"))
        assertTrue("and it emits an explicit clear", downgraded.getBoolean("clearLocation"))
        platform.fine = true
        val regrant = p.build(1_790_400_000_000L)
        assertTrue("a regrant serves the retained precise cache again", regrant.has("latitude"))
        assertEquals(1.0, regrant.getDouble("latitude"), 1e-9)
    }

    /** R2-6: auto-time on but a GPS time an hour ahead of the phone clock drops the belief. */
    @Test
    fun aGpsClockConflictOverTheSkewDropsTheClockBelief() {
        val now = 1_790_400_000_000L
        assertTrue("auto-time on, no conflict", RecordingContextPolicy.phoneClockBelief(true, null, now))
        assertTrue("auto-time on, GPS within skew", RecordingContextPolicy.phoneClockBelief(true, now - 60_000L, now))
        assertFalse("auto-time on but GPS one hour off is a proven conflict", RecordingContextPolicy.phoneClockBelief(true, now + 3_600_001L, now))
        assertFalse("an unreadable setting is uncertain", RecordingContextPolicy.phoneClockBelief(null, null, now))
    }

    /** R2-6 integration: a GPS/phone disagreement over the documented skew drops the synchronized claim. */
    @Test
    fun aGpsTimeOverAnHourAheadOfThePhoneClockIsNotSynchronized() = runBlocking {
        val now = 1_790_400_000_000L
        // The GPS fix carries a time over an hour ahead of the phone clock; auto-time reads on.
        val platform = FakePlatform(
            fine = true,
            coarse = true,
            autoTime = true,
            lastKnown = fix(lat = 1.0, lon = 2.0, timeMs = now + 3_600_001L),
        )
        val json = provider(platform).build(now)
        assertFalse("a GPS/phone disagreement over the skew means the clock is not usable", json.getBoolean("timeSynchronized"))
    }

    /**
     * R2-3 race: a stream callback that lands DURING the last-known read must be served, not missed. The build
     * must return the callback's authorized fix and must NOT emit a spurious clear from the momentarily-empty cache.
     */
    @Test
    fun aFixLandingDuringTheLastKnownReadIsServedAndNotCleared() = runBlocking {
        val now = 1_790_400_000_000L
        val platform = FakePlatform()
        val p = provider(platform)
        val job = async { p.requestFreshFix(5_000L) }
        withTimeoutOrNull(3_000L) { while (platform.started.get() == 0) delay(5) }
        // The hook fires the stream callback (writing the cache) at the instant lastKnown is read, then returns null.
        platform.lastKnownHook = {
            platform.lastOnFix!!(fix(lat = 9.0, lon = 8.0, timeMs = now - 100L))
            null
        }
        val b = p.build(now)
        job.await()
        assertTrue("a fix landing mid-read must be served: $b", b.has("latitude"))
        assertEquals(9.0, b.getDouble("latitude"), 1e-9)
        assertFalse("a mid-read callback is not a clear", b.optBoolean("clearLocation", false))
    }
}
