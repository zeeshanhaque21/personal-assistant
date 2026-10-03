package app.notebuddy.core.device

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** One reverse-geocoded result. [provider] names the source so the label can be attributed. */
data class GeocodedAddress(val address: String, val provider: String)

/**
 * Reverse geocoding abstraction so the provider can be substituted in tests and the native path can be exercised
 * without a device. Implementations must never throw: return null when no address is available.
 */
interface ReverseGeocoder {
    suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress?
}

/**
 * Native Android [Geocoder] reverse geocoding: asynchronous, cached, with a bounded retry and a hard timeout.
 *
 * No Google API key or external provider is used. A rate-limited or offline device yields null rather than an
 * error, because the caller must never block audio receipt or transcription on a network lookup. Addresses are
 * always an approximation, so the caller labels them approximate.
 */
internal class NativeReverseGeocoder(private val context: Context) : ReverseGeocoder {

    private data class Key(val lat: Double, val lon: Double)

    /** Bounded cache: the fix does not change often, and geocoding costs a network round trip. */
    private val cache = ConcurrentHashMap<Key, GeocodedAddress>()

    override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? {
        val key = Key(round(lat), round(lon))
        cache[key]?.let { return it }
        val result = runCatching { lookup(key.lat, key.lon) }.getOrNull()
        if (result != null) {
            if (cache.size >= MAX_CACHE) cache.clear()
            cache[key] = result
        }
        return result
    }

    private suspend fun lookup(lat: Double, lon: Double): GeocodedAddress? {
        if (!Geocoder.isPresent()) return null
        // Two attempts at most: a transient fail on a slow network should not mean a lost address forever.
        var last: Throwable? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                val address = attemptLookup(lat, lon) ?: return null
                return GeocodedAddress(address, PROVIDER)
            } catch (t: TimeoutCancellationException) {
                last = t
            } catch (t: Throwable) {
                last = t
                Log.d(TAG, "reverse geocode attempt ${attempt + 1} failed", t)
            }
        }
        if (last != null) Log.d(TAG, "reverse geocode gave up", last)
        return null
    }

    @Suppress("DEPRECATION")
    private suspend fun attemptLookup(lat: Double, lon: Double): String? =
        withTimeout(GEOCODE_TIMEOUT_MS) {
            val results = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { cont ->
                    geocoder().getFromLocation(
                        lat, lon, 1,
                        object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses)
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) cont.resume(emptyList())
                            }
                        },
                    )
                }
            } else {
                withContext(Dispatchers.IO) { geocoder().getFromLocation(lat, lon, 1).orEmpty() }
            }
            results.firstOrNull()?.let(::format)
        }

    private fun geocoder(): Geocoder = Geocoder(context, Locale.getDefault())

    /** A compact, human-readable "street, locality, region" line; never empty when any component is known. */
    private fun format(a: Address): String {
        val line = listOfNotNull(
            a.getAddressLine(0)?.takeIf { it.isNotBlank() },
            a.locality?.takeIf { it.isNotBlank() },
            a.adminArea?.takeIf { it.isNotBlank() },
        ).distinct().joinToString(", ")
        if (line.isNotBlank()) return line
        return listOfNotNull(
            a.thoroughfare, a.subLocality, a.locality, a.adminArea, a.countryName,
        ).filter { !it.isNullOrBlank() }.distinct().joinToString(", ")
    }

    /** ~11 m grid, so nearby updates reuse the same cache entry and do not hammer the geocoder. */
    private fun round(v: Double): Double = Math.round(v * 10_000.0) / 10_000.0

    companion object {
        private const val TAG = "NoteBuddyGeocoder"
        private const val PROVIDER = "android-geocoder"
        private const val GEOCODE_TIMEOUT_MS = 5_000L
        private const val MAX_ATTEMPTS = 2
        private const val MAX_CACHE = 64
    }
}
