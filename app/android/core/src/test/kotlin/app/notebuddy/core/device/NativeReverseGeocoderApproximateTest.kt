package app.notebuddy.core.device

import kotlinx.coroutines.runBlocking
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
}
