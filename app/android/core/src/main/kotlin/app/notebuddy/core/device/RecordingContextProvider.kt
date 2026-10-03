package app.notebuddy.core.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.TimeZone
import kotlin.coroutines.resume

/**
 * Collects the phone-supplied recording context (clock + latest permitted location fix) to send to the device.
 *
 * The device has no GPS: this is where the phone was, when the update was gathered, and the firmware never
 * presents it as the device's own position. The location request is best-effort and foreground-only: if the
 * permission is missing, no fix was cached, or the provider times out, the context still carries the clock and
 * timezone. Nothing here blocks audio receipt or transcription.
 */
/**
 * The narrow seam the recorder and the device link use for the phone-supplied context. [build] returns the
 * context for the cached fix ONLY and must never suspend on a location timeout; [requestFreshFix] is the
 * separate, bounded refresh that a later [build] may benefit from. Keeping the two apart is what lets
 * orchestration be tested on the JVM: capture start calls [build] and never awaits [requestFreshFix].
 */
internal interface RecordingContextSource {
    suspend fun build(nowUtcMs: Long = System.currentTimeMillis()): JSONObject

    /** Requests one bounded fresh fix, updating the internal cache. Returns true when a fix was obtained. */
    suspend fun requestFreshFix(timeoutMs: Long = 8_000L): Boolean
    suspend fun withNearbyAddress(ctx: JSONObject): JSONObject
}

internal class RecordingContextProvider(
    private val context: Context,
    private val geocoder: ReverseGeocoder,
) : RecordingContextSource {
    /** In-memory only, so no background location ever persists. */
    @Volatile
    private var cached: CachedFix? = null

    internal data class CachedFix(
        val lat: Double,
        val lon: Double,
        val fixUtcMs: Long,
        val accuracyMeters: Float?,
        val approximate: Boolean,
    )

    /**
     * Builds the bounded context object for the wire. Always carries the clock/timezone; adds a location fix only
     * when permitted and available. Never throws: a failed lookup still returns a usable time-only context.
     */
    override suspend fun build(nowUtcMs: Long): JSONObject {
        val zone = TimeZone.getDefault()
        val offsetMin = zone.getOffset(nowUtcMs) / 60_000
        val out = JSONObject().apply {
            put("startedAtUtcMs", nowUtcMs)
            put("contextSyncedAtUtcMs", nowUtcMs)
            put("timeSynchronized", true)
            put("timezoneOffsetMinutes", offsetMin)
            put("timezoneId", zone.id)
        }
        // Time becomes the device clock anchor; location is optional and best-effort.
        val fix = latestFix()
        if (fix != null) {
            out.put("latitude", fix.lat)
            out.put("longitude", fix.lon)
            out.put("locationFixUtcMs", fix.fixUtcMs)
            out.put("approximate", fix.approximate)
            fix.accuracyMeters?.let { out.put("accuracyMeters", it.toDouble()) }
        }
        return out
    }

    /** True when the app currently holds a location permission the provider can use. */
    fun hasLocationPermission(): Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    /**
     * Latest permitted fix: a fresh one from lastKnown/providers, else the in-memory cache. Reads only; never
     * starts an always-on location loop. Returns null when no permission or no provider can answer.
     */
    @SuppressLint("MissingPermission")
    private suspend fun latestFix(): CachedFix? {
        if (!hasLocationPermission()) return cached
        val lm = context.getSystemService(LocationManager::class.java) ?: return cached
        val fresh = runCatching { readBestLastKnown(lm) }.getOrNull()
        if (fresh == null) return cached
        if (cached == null || fresh.fixUtcMs > cached!!.fixUtcMs) cached = fresh
        return fresh
    }

    @SuppressLint("MissingPermission")
    private fun readBestLastKnown(lm: LocationManager): CachedFix? {
        val providers = buildList {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
            if (lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) add(LocationManager.FUSED_PROVIDER)
        }
        val best = providers.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }.maxByOrNull { it.time }
        return best?.let(::toFix)
    }

    private fun toFix(loc: Location): CachedFix? {
        if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) return null
        if (loc.latitude !in -90.0..90.0 || loc.longitude !in -180.0..180.0) return null
        // A fix with no timestamp is unusable as "when this was taken".
        val fixMs = if (loc.time > 0) loc.time else System.currentTimeMillis()
        return CachedFix(
            lat = loc.latitude,
            lon = loc.longitude,
            fixUtcMs = fixMs,
            accuracyMeters = loc.accuracy.takeIf { it > 0f && it.isFinite() },
            approximate = !loc.hasAccuracy(),
        )
    }

    /**
     * Requests one fresh fix, foreground-only, bounded by [timeoutMs]. Returns true when a fix was obtained and
     * cached; false on denial/unavailable/timeout. The caller falls back to the cached or time-only context and
     * never registers a background request.
     */
    @SuppressLint("MissingPermission")
    override suspend fun requestFreshFix(timeoutMs: Long): Boolean {
        if (!hasLocationPermission()) return false
        val lm = context.getSystemService(LocationManager::class.java) ?: return false
        val provider = when {
            lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> return false
        }
        return try {
            withContext(Dispatchers.Main.immediate) {
                withTimeout(timeoutMs) {
                    suspendCancellableCoroutine { cont ->
                        val listener = object : android.location.LocationListener {
                            override fun onLocationChanged(location: Location) {
                                val fix = toFix(location)
                                if (cont.isActive && fix != null) {
                                    cached = fix
                                    cont.resume(true)
                                }
                            }
                            @Deprecated("Required override; unused.")
                            override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
                            override fun onProviderEnabled(p: String) {}
                            override fun onProviderDisabled(p: String) {}
                        }
                        runCatching {
                            lm.requestLocationUpdates(provider, 0L, 0f, listener, android.os.Looper.getMainLooper())
                        }.onFailure {
                            Log.w(TAG, "location request refused", it)
                            // Answer from the cache rather than hanging until the timeout.
                            if (cont.isActive) cont.resume(cached != null)
                        }.onSuccess {
                            cont.invokeOnCancellation { runCatching { lm.removeUpdates(listener) } }
                        }
                    }
                }
            }
        } catch (t: TimeoutCancellationException) {
            Log.d(TAG, "location request timed out; using cached or time-only context")
            false
        } catch (t: Throwable) {
            Log.w(TAG, "location request failed", t)
            false
        }
    }

    /**
     * Reverse-geocodes [ctx]'s fix into a nearby, approximate address, caching and retrying within bounds.
     * Never blocks the caller on a network lookup beyond its own timeout; a failure leaves the address null.
     */
    override suspend fun withNearbyAddress(ctx: JSONObject): JSONObject = reverseGeocodeInto(geocoder, ctx)

    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "NoteBuddyCtx"

        /** Foreground-only location permissions; a background ("always") request is deliberately never made. */
        val FOREGROUND_LOCATION_PERMISSIONS: List<String> = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
}

/**
 * Reverse-geocodes the fix in [ctx] into a nearby, approximate address and returns the updated object. Uses only
 * the coordinates already in [ctx], so a caller can pass a note's frozen context and the address always describes
 * those coordinates, never a later fix. The lookup is bounded by the geocoder's own timeout and a failure leaves
 * [ctx] unchanged. No Android [Context] is needed, which keeps the merge testable on the JVM.
 */
internal suspend fun reverseGeocodeInto(geocoder: ReverseGeocoder, ctx: JSONObject): JSONObject {
    val lat = ctx.optDouble("latitude", Double.NaN)
    val lon = ctx.optDouble("longitude", Double.NaN)
    if (!lat.isFinite() || !lon.isFinite()) return ctx
    val approximate = ctx.optBoolean("approximate", false)
    val result = geocoder.reverse(lat, lon, approximate) ?: return ctx
    ctx.put("nearbyAddress", result.address)
    ctx.put("geocodingProvider", result.provider)
    ctx.put("geocodedAtUtcMs", System.currentTimeMillis())
    return ctx
}
