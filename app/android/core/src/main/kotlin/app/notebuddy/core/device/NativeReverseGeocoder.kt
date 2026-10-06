package app.notebuddy.core.device

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** One reverse-geocoded result. [provider] names the source so the label can be attributed. */
data class GeocodedAddress(val address: String, val provider: String)

/**
 * The address components a geocode produced, before any precision policy is applied. Kept free of Android types so
 * the approximate / precise split is JVM-testable and the native [Address] is only mapped at the edge.
 */
internal data class AddressParts(
    val addressLine: String? = null,
    val thoroughfare: String? = null,
    val subThoroughfare: String? = null,
    val subLocality: String? = null,
    val locality: String? = null,
    val subAdminArea: String? = null,
    val adminArea: String? = null,
    val countryName: String? = null,
)

/**
 * The narrow lookup seam so the real [NativeReverseGeocoder] can be driven by a fake in tests. Returns null when
 * no address is available; implementations never throw.
 *
 * CONTRACT for the persistence backfill (do not conflate these two):
 *  - [isAvailable] false  -> the geocoder is UNAVAILABLE (no backend / offline / not present). A null [lookup] is
 *    then RETRYABLE: the caller must not record a permanent "no address" for the coordinate.
 *  - [isAvailable] true and [lookup] null -> the backend DID run and returned a DEFINITE EMPTY for this
 *    coordinate (nothing to geocode here). Not retryable; safe to backfill as empty.
 */
internal interface GeocoderBackend {
    /** Whether the underlying geocoder can run at all. Defaults true so a fake that only stubs [lookup] is unambiguous. */
    fun isAvailable(): Boolean = true

    suspend fun lookup(lat: Double, lon: Double): AddressParts?
}

/**
 * The precision policy: an APPROXIMATE label must never claim a precise street or building. It uses only
 * locality-level components, and returns null rather than fall back to a street line when none is available. A
 * precise label keeps the full address line.
 */
internal object GeoAddressPolicy {
    fun format(parts: AddressParts, approximate: Boolean): String? {
        val line = if (approximate) {
            // Locality level only: never the street number, street name or full address line.
            listOfNotNull(
                parts.locality?.takeIf { it.isNotBlank() },
                parts.subAdminArea?.takeIf { it.isNotBlank() && it != parts.locality },
                parts.adminArea?.takeIf { it.isNotBlank() },
                parts.countryName?.takeIf { it.isNotBlank() },
            ).distinct().joinToString(", ")
        } else {
            listOfNotNull(
                parts.addressLine?.takeIf { it.isNotBlank() },
                parts.locality?.takeIf { it.isNotBlank() },
                parts.adminArea?.takeIf { it.isNotBlank() },
            ).distinct().joinToString(", ").ifBlank {
                listOfNotNull(
                    parts.thoroughfare, parts.subLocality, parts.locality, parts.adminArea, parts.countryName,
                ).filter { !it.isNullOrBlank() }.distinct().joinToString(", ")
            }
        }
        return line.ifBlank { null }
    }
}

/**
 * Reverse geocoding abstraction so the provider can be substituted in tests and the native path can be exercised
 * without a device. Implementations must never throw: return null when no address is available.
 */
interface ReverseGeocoder {
    suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress?

    suspend fun reverseOutcome(lat: Double, lon: Double, approximate: Boolean): ReverseGeocodeOutcome =
        reverse(lat, lon, approximate)?.let { ReverseGeocodeOutcome.Found(it) } ?: ReverseGeocodeOutcome.Empty
}

sealed interface ReverseGeocodeOutcome {
    data class Found(val address: GeocodedAddress) : ReverseGeocodeOutcome
    data object Empty : ReverseGeocodeOutcome
    data object Unavailable : ReverseGeocodeOutcome
}

/**
 * Native Android [Geocoder] reverse geocoding: asynchronous, cached, with a bounded retry and a hard timeout.
 *
 * No Google API key or external provider is used. A rate-limited or offline device yields null rather than an
 * error, because the caller must never block audio receipt or transcription on a network lookup. An approximate
 * request returns only a locality-level label; it never presents a street or building as verified.
 */
internal class NativeReverseGeocoder internal constructor(
    private val backend: GeocoderBackend,
) : ReverseGeocoder {

    constructor(context: Context) : this(AndroidGeocoderBackend(context))

    private data class Key(val lat: Double, val lon: Double, val approximate: Boolean)

    /** Bounded cache: the fix does not change often, and geocoding costs a network round trip. */
    private val cache = ConcurrentHashMap<Key, GeocodedAddress>()

    override suspend fun reverse(lat: Double, lon: Double, approximate: Boolean): GeocodedAddress? =
        (reverseOutcome(lat, lon, approximate) as? ReverseGeocodeOutcome.Found)?.address

    override suspend fun reverseOutcome(lat: Double, lon: Double, approximate: Boolean): ReverseGeocodeOutcome {
        val key = Key(round(lat), round(lon), approximate)
        cache[key]?.let { return ReverseGeocodeOutcome.Found(it) }
        // A parent cancellation must propagate; only a genuine lookup failure yields null.
        val result = try {
            lookup(key.lat, key.lon, approximate)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.d(TAG, "reverse geocode failed", t)
            ReverseGeocodeOutcome.Unavailable
        }
        if (result is ReverseGeocodeOutcome.Found) {
            if (cache.size >= MAX_CACHE) cache.clear()
            cache[key] = result.address
        }
        return result
    }

    private suspend fun lookup(lat: Double, lon: Double, approximate: Boolean): ReverseGeocodeOutcome {
        // An unavailable backend (no platform geocoder) is not retried: a retry cannot change a definite absence.
        if (!backend.isAvailable()) {
            Log.d(TAG, "reverse geocode skipped: geocoder unavailable")
            return ReverseGeocodeOutcome.Unavailable
        }
        // Two attempts at most: a transient fail on a slow network should not mean a lost address forever.
        var last: Throwable? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                // A null here is a DEFINITE EMPTY for this coordinate (the backend ran and found nothing), so it
                // stops immediately rather than being retried like a transient failure.
                val parts = backend.lookup(lat, lon) ?: return ReverseGeocodeOutcome.Empty
                val formatted = GeoAddressPolicy.format(parts, approximate) ?: return ReverseGeocodeOutcome.Empty
                return ReverseGeocodeOutcome.Found(GeocodedAddress(formatted, PROVIDER))
            } catch (c: kotlinx.coroutines.CancellationException) {
                // A parent cancellation (or this coroutine no longer being active) must not be retried as a
                // transient failure. Our own per-attempt timeout just retries; a dead parent propagates.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                last = c
            } catch (t: Throwable) {
                last = t
                Log.d(TAG, "reverse geocode attempt ${attempt + 1} failed", t)
            }
        }
        if (last != null) Log.d(TAG, "reverse geocode gave up", last)
        return ReverseGeocodeOutcome.Unavailable
    }

    /** ~11 m grid, so nearby updates reuse the same cache entry and do not hammer the geocoder. */
    private fun round(v: Double): Double = Math.round(v * 10_000.0) / 10_000.0

    companion object {
        private const val TAG = "NoteBuddyGeocoder"
        private const val PROVIDER = "android-geocoder"
        private const val MAX_ATTEMPTS = 2
        private const val MAX_CACHE = 64
    }
}

/**
 * The native [Geocoder] backend: asynchronous on API 33+, blocking on a background dispatcher below, bounded by a
 * hard timeout. It maps the Android [Address] to [AddressParts] and applies no precision policy itself.
 */
internal class AndroidGeocoderBackend(private val context: Context) : GeocoderBackend {

    @Suppress("DEPRECATION")
    override fun isAvailable(): Boolean = Geocoder.isPresent()

    @Suppress("DEPRECATION")
    override suspend fun lookup(lat: Double, lon: Double): AddressParts? {
        // Absence is reported by isAvailable(); reaching here means the geocoder is present, so a null result below
        // is a DEFINITE EMPTY for this coordinate, not an unavailable backend.
        return withTimeout(GEOCODE_TIMEOUT_MS) {
            val results = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { cont ->
                    geocoder().getFromLocation(
                        lat, lon, 1,
                        object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses)
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) cont.resumeWith(Result.failure(java.io.IOException("Geocoder unavailable")))
                            }
                        },
                    )
                }
            } else {
                withContext(Dispatchers.IO) { geocoder().getFromLocation(lat, lon, 1).orEmpty() }
            }
            results.firstOrNull()?.let(::toParts)
        }
    }

    private fun geocoder(): Geocoder = Geocoder(context, Locale.getDefault())

    private fun toParts(a: Address): AddressParts = AddressParts(
        addressLine = a.getAddressLine(0),
        thoroughfare = a.thoroughfare,
        subThoroughfare = a.subThoroughfare,
        subLocality = a.subLocality,
        locality = a.locality,
        subAdminArea = a.subAdminArea,
        adminArea = a.adminArea,
        countryName = a.countryName,
    )

    companion object {
        private const val GEOCODE_TIMEOUT_MS = 5_000L
    }
}
