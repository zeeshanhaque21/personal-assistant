package app.notebuddy.core.device

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Independent critic defect: an approximate reverse geocode must NOT claim a precise street or building address.
 * These tests run the REAL [NativeReverseGeocoder.reverse] against a fake [GeocoderBackend], so the approximate /
 * precise split, the cache key and the "never block / return null" contract are exercised end to end rather than
 * through a renamed private helper.
 */
class NativeReverseGeocoderApproximateTest {

    @Test fun unavailableAndEmptyStayDistinctThroughTheProviderAndBackfillBoundary() = runBlocking {
        suspend fun outcome(backend: GeocoderBackend): app.notebuddy.core.GeocodeOutcome {
            val geocoder = NativeReverseGeocoder(backend)
            val source = object : RecordingContextSource {
                override suspend fun build(nowUtcMs: Long) = org.json.JSONObject()
                override suspend fun requestFreshFix(timeoutMs: Long) = false
                override suspend fun withNearbyAddress(ctx: org.json.JSONObject) = reverseGeocodeInto(geocoder, ctx)
                override suspend fun withNearbyAddressOutcome(ctx: org.json.JSONObject) = reverseGeocodeOutcome(geocoder, ctx)
            }
            return app.notebuddy.core.geocodeContext(source,
                app.notebuddy.domain.RecordingContext(latitude = 1.0, longitude = 2.0, approximate = true))
        }
        val absent = object : GeocoderBackend {
            override fun isAvailable() = false
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? = error("Unavailable backend must not run")
        }
        assertEquals(app.notebuddy.core.GeocodeOutcome.Unavailable, outcome(absent))
        assertEquals(app.notebuddy.core.GeocodeOutcome.Empty, outcome(FakeBackend(null)))
        val failed = object : GeocoderBackend {
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? = throw java.io.IOException("offline")
        }
        assertEquals(app.notebuddy.core.GeocodeOutcome.Unavailable, outcome(failed))
        val filled = outcome(FakeBackend(preciseParts())) as app.notebuddy.core.GeocodeOutcome.Filled
        assertTrue(filled.enriched.approximate)
        assertFalse(filled.enriched.nearbyAddress!!.contains("1600"))
    }

    private class FakeBackend(private val parts: AddressParts?) : GeocoderBackend {
        val calls = mutableListOf<Triple<Double, Double, Boolean>>()
        override suspend fun lookup(lat: Double, lon: Double): AddressParts? {
            calls += Triple(lat, lon, true)
            return parts
        }
    }

    /** The exact address line a precise lookup legitimately returns. */
    private fun preciseParts() = AddressParts(
        addressLine = "1600 Amphitheatre Parkway, Mountain View, CA 94043, USA",
        thoroughfare = "Amphitheatre Parkway",
        subThoroughfare = "1600",
        locality = "Mountain View",
        adminArea = "CA",
        countryName = "USA",
    )

    @Test
    fun anApproximateLookupNeverClaimsAStreetOrBuilding() = runBlocking {
        val geocoder = NativeReverseGeocoder(FakeBackend(preciseParts()))
        val result = geocoder.reverse(37.4220, -122.0841, approximate = true)
        assertNotNull(result)
        val address = result!!.address
        assertFalse("approximate must not carry the exact address line", address.contains("1600"))
        assertFalse("approximate must not carry the street name", address.contains("Amphitheatre"))
        assertTrue("approximate keeps the locality", address.contains("Mountain View"))
        assertTrue("approximate keeps the region", address.contains("CA"))
    }

    @Test
    fun aPreciseLookupKeepsTheFullAddress() = runBlocking {
        val geocoder = NativeReverseGeocoder(FakeBackend(preciseParts()))
        val result = geocoder.reverse(37.4220, -122.0841, approximate = false)
        assertNotNull(result)
        assertTrue("a precise lookup may carry the street address", result!!.address.contains("Amphitheatre"))
    }

    @Test
    fun approximateAndPreciseDoNotShareACacheEntry() = runBlocking {
        val geocoder = NativeReverseGeocoder(FakeBackend(preciseParts()))
        val precise = geocoder.reverse(37.4220, -122.0841, approximate = false)
        val approximate = geocoder.reverse(37.4220, -122.0841, approximate = true)
        assertTrue(precise!!.address.contains("Amphitheatre"))
        assertFalse("a precise cache entry must not satisfy an approximate request", approximate!!.address.contains("Amphitheatre"))
    }

    @Test
    fun anUnavailableGeocodeReturnsNullAndNeverThrows() = runBlocking {
        val geocoder = NativeReverseGeocoder(FakeBackend(null))
        assertEquals(null, geocoder.reverse(1.0, 2.0, approximate = true))
    }

    @Test
    fun thePolicyDropsStreetLevelComponentsWhenApproximate() {
        val line = GeoAddressPolicy.format(preciseParts(), approximate = true)!!
        assertFalse(line.contains("1600"))
        assertFalse(line.contains("Amphitheatre"))
        assertTrue(line.contains("Mountain View"))
        // An approximate label with no locality still falls back rather than inventing a street.
        val noLocality = AddressParts(thoroughfare = "Mystery Road", subThoroughfare = "9")
        assertEquals(null, GeoAddressPolicy.format(noLocality, approximate = true))
    }

    // ── Critic round 2 ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * D2: a parent cancellation must propagate out of the geocoder, not be swallowed by the broad catch and
     * retried. A backend that counts calls on a slow first attempt lets us cancel mid-lookup deterministically.
     */
    @Test
    fun aParentCancellationStopsTheGeocoderAttempts() = runBlocking {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = object : GeocoderBackend {
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? {
                attempts.incrementAndGet()
                gate.await() // blocks until the test cancels; a real slow network looks the same
                return preciseParts()
            }
        }
        val geocoder = NativeReverseGeocoder(backend)
        val job = launch { geocoder.reverse(37.4220, -122.0841, approximate = false) }
        withTimeoutOrNull(2_000L) { while (attempts.get() == 0) delay(5) }
        job.cancel()
        gate.complete(Unit)
        job.join()
        assertEquals("a cancelled geocode must not retry", 1, attempts.get())
    }

    /**
     * D5: a context with coordinates but NO explicit approximate flag must default conservatively to approximate,
     * so reverseGeocodeInto never asks for a precise street label.
     */
    @Test
    fun aMissingApproximateFlagDefaultsToApproximate() = runBlocking {
        val seen = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val geocoder = object : ReverseGeocoder {
            override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? {
                seen.set(approximate)
                return GeocodedAddress("Mountain View, CA", "android-geocoder")
            }
        }
        val ctx = org.json.JSONObject("""{"latitude":37.4220,"longitude":-122.0841}""")
        val out = reverseGeocodeInto(geocoder, ctx)
        assertEquals("a missing approximate flag is treated as uncertain", true, seen.get())
        assertEquals("Mountain View, CA", out.getString("nearbyAddress"))
    }

    /** D5b: an explicit approximate=false is still honoured (a precise request is not silently downgraded). */
    @Test
    fun anExplicitPreciseFlagIsHonoured() = runBlocking {
        val seen = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val geocoder = object : ReverseGeocoder {
            override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? {
                seen.set(approximate)
                return GeocodedAddress("1600 Amphitheatre Parkway", "android-geocoder")
            }
        }
        val ctx = org.json.JSONObject("""{"latitude":37.4220,"longitude":-122.0841,"approximate":false}""")
        reverseGeocodeInto(geocoder, ctx)
        assertEquals(false, seen.get())
    }

    // ── R2-4: only an explicit JSON boolean false means precise; null/string/other defaults approximate ──────

    private suspend fun approximateSeen(rawJson: String): Boolean? {
        val seen = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val geocoder = object : ReverseGeocoder {
            override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? {
                seen.set(approximate)
                return GeocodedAddress("Mountain View, CA", "android-geocoder")
            }
        }
        reverseGeocodeInto(geocoder, org.json.JSONObject(rawJson))
        return seen.get()
    }

    @Test
    fun aJsonNullApproximateFlagDefaultsToApproximate() = runBlocking {
        assertEquals(true, approximateSeen("""{"latitude":1.0,"longitude":2.0,"approximate":null}"""))
    }

    @Test
    fun aStringApproximateFlagDefaultsToApproximate() = runBlocking {
        assertEquals(true, approximateSeen("""{"latitude":1.0,"longitude":2.0,"approximate":"maybe"}"""))
    }

    @Test
    fun aNumericApproximateFlagDefaultsToApproximate() = runBlocking {
        assertEquals(true, approximateSeen("""{"latitude":1.0,"longitude":2.0,"approximate":1}"""))
    }

    // ── Contract: unavailable (retryable) vs definite empty (not retryable) for the persistence backfill ─────

    /** An unavailable backend is not retried: a retry cannot change a definite absence. */
    @Test
    fun anUnavailableBackendIsNotRetried() = runBlocking {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val backend = object : GeocoderBackend {
            override fun isAvailable(): Boolean = false
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? {
                attempts.incrementAndGet()
                return preciseParts()
            }
        }
        assertEquals(null, NativeReverseGeocoder(backend).reverse(1.0, 2.0, approximate = false))
        assertEquals("an unavailable backend must not be probed at all", 0, attempts.get())
    }

    /** An available backend that returns no parts is a DEFINITE EMPTY: one lookup, no retry churn. */
    @Test
    fun anAvailableBackendReturningNothingIsDefiniteEmptyAndNotRetried() = runBlocking {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val backend = object : GeocoderBackend {
            override fun isAvailable(): Boolean = true
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? {
                attempts.incrementAndGet()
                return null
            }
        }
        assertEquals(null, NativeReverseGeocoder(backend).reverse(1.0, 2.0, approximate = true))
        assertEquals("a definite empty is not retried", 1, attempts.get())
    }

    /** An unavailable backend is distinguishable from a definite empty at the seam, per the contract. */
    @Test
    fun availabilityIsObservableIndependentlyOfLookupResult() {
        val unavailable = object : GeocoderBackend {
            override fun isAvailable(): Boolean = false
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? = null
        }
        val empty = object : GeocoderBackend {
            override fun isAvailable(): Boolean = true
            override suspend fun lookup(lat: Double, lon: Double): AddressParts? = null
        }
        assertFalse(unavailable.isAvailable())
        assertTrue(empty.isAvailable())
    }
}
