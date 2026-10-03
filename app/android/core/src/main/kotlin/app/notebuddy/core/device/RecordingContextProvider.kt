package app.notebuddy.core.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.TimeZone
import kotlin.coroutines.resume

/**
 * One raw fix as the platform reports it, before any policy is applied. Kept free of Android types so the policy
 * and the provider can be exercised on the JVM. [timeMs] is the platform's own timestamp (`0` or less means the
 * carrier gave no time) and [accuracyMeters] is only meaningful when [hasAccuracy] is true.
 */
internal data class RawFix(
    val lat: Double,
    val lon: Double,
    val timeMs: Long,
    val accuracyMeters: Float,
    val hasAccuracy: Boolean,
)

/** A registered update stream. [stop] must be idempotent and is called on every exit path by the provider. */
internal fun interface LocationUpdates {
    fun stop()
}

/**
 * The narrow platform seam the provider uses to read permission, choose a provider, read a last-known fix and
 * register one foreground update stream. The Android implementation is [AndroidLocationPlatform]; a fake drives
 * the real provider in tests, so the listener lifecycle is proven without a device.
 */
internal interface LocationPlatform {
    fun isGranted(permission: String): Boolean
    fun enabledProvider(): String?
    fun lastKnown(provider: String): RawFix?
    fun startUpdates(provider: String, onFix: (RawFix) -> Unit): LocationUpdates
}

/**
 * The pure location policy: turning a [RawFix] into a cacheable fix, deciding whether a fix is approximate,
 * choosing the latest fix by timestamp under a bounded clock trust, and deciding whether a weaker grant may keep
 * an already-cached fix. No Android dependency, so the decision rules are unit-tested directly.
 */
internal object RecordingContextPolicy {

    /**
     * A fix time further in the future than [MAX_FUTURE_SKEW_MS] past the supplied clock is not a believable
     * anchor (a wrong device clock, a hostile last-known, a bad NTP jump) and is classified unknown rather than
     * trusted as "latest". This bound is a documented estimate, not a verified NTP claim. A time of 0 or less is
     * unknown. An absent accuracy stays absent rather than becoming zero.
     */
    const val MAX_FUTURE_SKEW_MS: Long = 5 * 60_000L

    /**
     * A fix is precise only when the app holds FINE location AND the carrier reported an accuracy. A coarse-only
     * grant is approximate even when an accuracy is present, because a coarse fix cannot support a precise claim.
     * An unknown time stays unknown ([CachedFix.fixUtcMs] null) rather than being replaced with "now", and an
     * unknown or far-future time is classified unknown.
     */
    internal fun toCachedFix(
        raw: RawFix,
        hasFine: Boolean,
        hasCoarse: Boolean,
        nowUtcMs: Long = System.currentTimeMillis(),
        maxFutureSkewMs: Long = MAX_FUTURE_SKEW_MS,
    ): RecordingContextProvider.CachedFix? {
        if (!raw.lat.isFinite() || !raw.lon.isFinite()) return null
        if (raw.lat !in -90.0..90.0 || raw.lon !in -180.0..180.0) return null
        if (!hasFine && !hasCoarse) return null
        val fixMs = raw.timeMs.takeIf { it > 0 && it <= nowUtcMs + maxFutureSkewMs }
        val accuracy = raw.accuracyMeters.takeIf { raw.hasAccuracy && it > 0f && it.isFinite() }
        return RecordingContextProvider.CachedFix(
            lat = raw.lat,
            lon = raw.lon,
            fixUtcMs = fixMs,
            accuracyMeters = accuracy,
            approximate = !hasFine || accuracy == null,
        )
    }

    /**
     * Whether an already-cached fix may be served under the current grant.
     *
     * A fix that was taken under FINE and is precise must NOT be relabelled as approximate and served under a
     * coarse-only grant: the raw fine coordinates would be presented as a coarse fix. Dropping is preferred over
     * relabelling, so the caller sends [RecordingContextProvider.CLEAR_LOCATION] instead. An already-approximate
     * cached fix is not a relabel and may be kept.
     */
    internal fun mayServeCached(cached: RecordingContextProvider.CachedFix, hasFine: Boolean): Boolean =
        cached.approximate || hasFine

    /**
     * The later of two fixes by timestamp. A fix with a known time always beats one with an unknown time, because
     * "latest" is only meaningful when it can be compared. [fresh] wins when both are unknown: it is the one the
     * platform just handed back.
     */
    internal fun pickLatest(cached: RecordingContextProvider.CachedFix?, fresh: RecordingContextProvider.CachedFix?): RecordingContextProvider.CachedFix? {
        if (cached == null) return fresh
        if (fresh == null) return cached
        val c = cached.fixUtcMs
        val f = fresh.fixUtcMs
        return when {
            c == null && f == null -> fresh
            c == null -> fresh
            f == null -> cached
            f >= c -> fresh
            else -> cached
        }
    }
}

/**
 * The Android [LocationPlatform]: reads foreground permission, picks the best enabled provider and registers one
 * request. It never requests a background ("always") permission and never mutates cache metadata from a callback.
 */
internal class AndroidLocationPlatform(private val context: Context) : LocationPlatform {

    private fun lm(): LocationManager? = context.getSystemService(LocationManager::class.java)

    override fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override fun enabledProvider(): String? {
        val lm = lm() ?: return null
        // FUSED_PROVIDER only exists from API 31; asking for it below that throws.
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }
        return candidates.firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
    }

    @SuppressLint("MissingPermission")
    override fun lastKnown(provider: String): RawFix? =
        runCatching { lm()?.getLastKnownLocation(provider) }.getOrNull()?.let(::toRaw)

    @SuppressLint("MissingPermission")
    override fun startUpdates(provider: String, onFix: (RawFix) -> Unit): LocationUpdates {
        val lm = lm() ?: return LocationUpdates {}
        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(location: Location) {
                onFix(toRaw(location))
            }

            @Deprecated("Required override; unused.")
            override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
            override fun onProviderEnabled(p: String) {}
            override fun onProviderDisabled(p: String) {}
        }
        var live = true
        lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
        return LocationUpdates {
            if (live) {
                live = false
                runCatching { lm.removeUpdates(listener) }
            }
        }
    }

    private fun toRaw(loc: Location): RawFix = RawFix(
        lat = loc.latitude,
        lon = loc.longitude,
        timeMs = loc.time,
        accuracyMeters = loc.accuracy,
        hasAccuracy = loc.hasAccuracy(),
    )
}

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

internal class RecordingContextProvider internal constructor(
    private val platform: LocationPlatform,
    private val geocoder: ReverseGeocoder,
) : RecordingContextSource {

    constructor(context: Context, geocoder: ReverseGeocoder) : this(AndroidLocationPlatform(context), geocoder)

    /** In-memory only, so no background location ever persists. Atomic so a callback fix cannot be lost to a race. */
    private val cached = java.util.concurrent.atomic.AtomicReference<CachedFix?>(null)

    internal data class CachedFix(
        val lat: Double,
        val lon: Double,
        /** Null when the platform gave no usable fix time; never fabricated. */
        val fixUtcMs: Long?,
        val accuracyMeters: Float?,
        val approximate: Boolean,
    )

    /**
     * Builds the bounded context object for the wire. Always carries the clock/timezone; adds a location fix only
     * when permitted and available. Never throws: a failed lookup still returns a usable time-only context.
     *
     * `contextVersion` and, when no authorized fix is present, `clearLocation` are always sent: the device merges
     * an update into its stored context, so a downgraded or revoked permission must actively clear a stale
     * location rather than leave the last one in place.
     */
    override suspend fun build(nowUtcMs: Long): JSONObject {
        val zone = TimeZone.getDefault()
        val offsetMin = zone.getOffset(nowUtcMs) / 60_000
        val out = JSONObject().apply {
            put("startedAtUtcMs", nowUtcMs)
            put("contextSyncedAtUtcMs", nowUtcMs)
            // A phone clock claim, not a device trust. Only a plausible UTC instant is claimed synchronized; an
            // unset or absurd clock is reported uncertain rather than defaulted to true. This is a heuristic, not
            // a verified NTP claim (see the report's measure limits).
            put("timeSynchronized", isPlausibleUtc(nowUtcMs))
            put("timezoneOffsetMinutes", offsetMin)
            put("timezoneId", zone.id)
            put("contextVersion", CONTEXT_VERSION)
        }
        // Time becomes the device clock anchor; location is optional and best-effort.
        val fix = latestFix(nowUtcMs)
        if (fix != null) {
            out.put("latitude", fix.lat)
            out.put("longitude", fix.lon)
            // An unknown fix time is omitted rather than replaced with the sync time.
            fix.fixUtcMs?.let { out.put("locationFixUtcMs", it) }
            out.put("approximate", fix.approximate)
            fix.accuracyMeters?.let { out.put("accuracyMeters", it.toDouble()) }
        } else {
            // No authorized fix: tell the device to drop whatever location it still holds.
            out.put("clearLocation", true)
        }
        return out
    }

    /** True when the app currently holds a location permission the provider can use. */
    fun hasLocationPermission(): Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    /**
     * Latest permitted fix: a fresh one from lastKnown/providers, else the in-memory cache. Reads only; never
     * starts an always-on location loop. Returns null when no permission, when no provider can answer, or when the
     * cached fix would have to be relabelled to be served under a weaker grant.
     */
    private fun latestFix(nowUtcMs: Long): CachedFix? {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        // A revoked permission excludes any previously cached coordinates.
        if (!fine && !coarse) return null
        val provider = platform.enabledProvider()
        val raw = provider?.let { platform.lastKnown(it) }
        val fresh = raw?.let { toCache(it, nowUtcMs) }
        val previous = cached.get()
        if (fresh != null) {
            // Atomic read-modify-write: a callback fix that landed after `previous` was read still wins via policy.
            val latest = cached.updateAndGet { current -> RecordingContextPolicy.pickLatest(current, fresh) }
            return latest?.takeIf { RecordingContextPolicy.mayServeCached(it, fine) }
        }
        if (previous == null) return null
        // No new fix: the cached fix may only be served if it does not need relabelling under the current grant.
        return previous.takeIf { RecordingContextPolicy.mayServeCached(it, fine) }
    }

    private fun toCache(raw: RawFix, nowUtcMs: Long): CachedFix? = RecordingContextPolicy.toCachedFix(
        raw = raw,
        hasFine = granted(Manifest.permission.ACCESS_FINE_LOCATION),
        hasCoarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        nowUtcMs = nowUtcMs,
    )

    /**
     * Requests one fresh fix, foreground-only, bounded by [timeoutMs]. Returns true when a fix was obtained and
     * cached; false on denial/unavailable/timeout. The caller falls back to the cached or time-only context and
     * never registers a background request. The update stream is stopped exactly once, on success, timeout and
     * cancellation alike. A PARENT cancellation is rethrown, never swallowed as a false result; only this call's own
     * timeout budget is reported as false.
     */
    override suspend fun requestFreshFix(timeoutMs: Long): Boolean {
        if (!hasLocationPermission()) return false
        val provider = platform.enabledProvider() ?: return false
        return try {
            withTimeout(timeoutMs) {
                var updates: LocationUpdates? = null
                try {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        updates = platform.startUpdates(provider) { raw ->
                            val fix = toCache(raw, System.currentTimeMillis())
                            if (fix != null && cont.isActive) {
                                cached.updateAndGet { current -> RecordingContextPolicy.pickLatest(current, fix) }
                                cont.resume(true)
                            }
                        }
                    }
                } finally {
                    // Runs on success, timeout and cancellation: the listener is always removed exactly once
                    // because LocationUpdates.stop is idempotent.
                    updates?.stop()
                }
            }
        } catch (t: TimeoutCancellationException) {
            // This call's own budget expired; report a plain false.
            Log.d(TAG, "location request timed out; using cached or time-only context")
            false
        } catch (c: kotlinx.coroutines.CancellationException) {
            // The parent was cancelled: propagate instead of masquerading as a best-effort failure.
            throw c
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

    private fun granted(p: String): Boolean = platform.isGranted(p)

    /** A weak, documented plausibility check for the phone's UTC clock: post-2020 and pre-2100. */
    private fun isPlausibleUtc(nowUtcMs: Long): Boolean = nowUtcMs in CLOCK_MIN_UTC_MS..CLOCK_MAX_UTC_MS

    companion object {
        private const val TAG = "NoteBuddyCtx"

        /** The wire context shape this sender emits; matches the firmware CONTEXT_VERSION. */
        const val CONTEXT_VERSION: Int = 1

        /** Wire flag telling the device to drop its stored location; the phone has none authorized. */
        const val CLEAR_LOCATION: String = "clearLocation"

        // Post-2020 and pre-2100. A clock outside this range is reported uncertain, not as a synchronized anchor.
        private const val CLOCK_MIN_UTC_MS = 1_600_000_000_000L
        private const val CLOCK_MAX_UTC_MS = 4_102_444_800_000L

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
    // A MISSING approximate flag is uncertainty, not precision: default conservatively to approximate so a context
    // that never stated its precision can never be labelled with a precise street or building.
    val approximate = if (ctx.has("approximate")) ctx.optBoolean("approximate") else true
    val result = geocoder.reverse(lat, lon, approximate) ?: return ctx
    ctx.put("nearbyAddress", result.address)
    ctx.put("geocodingProvider", result.provider)
    ctx.put("geocodedAtUtcMs", System.currentTimeMillis())
    return ctx
}
