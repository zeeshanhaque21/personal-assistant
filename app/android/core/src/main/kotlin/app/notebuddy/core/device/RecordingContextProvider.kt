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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    /**
     * The phone's own belief that the clock is network/auto set. Read from the Android auto-time setting, which is
     * cheap, synchronous and offline. This is a BELIEF signal, not a verified UTC guarantee: [Boolean?] null means
     * the setting could not be read (an older API level or a hostile ROM), which the provider treats as uncertain.
     * Never blocks and never touches the network. Defaults to null (uncertain) so an existing fake stays conservative.
     */
    fun autoTimeEnabled(): Boolean? = null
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

    /** Absolute plausible UTC window used when the reference clock is not trusted to censure a fix time. */
    private const val ABSOLUTE_MIN_UTC_MS: Long = 1_600_000_000_000L
    private const val ABSOLUTE_MAX_UTC_MS: Long = 4_102_444_800_000L

    /**
     * A fix whose time leaps this far ahead of the other candidate is treated as a suspect forward clock jump for
     * ORDERING only (the CachedFix keeps its time): the smaller, already-observed fix wins instead. This is a
     * tuning bound; a genuinely newer fix within this window still wins normally.
     */
    const val MAX_FORWARD_JUMP_MS: Long = 4 * 60_000L

    /**
     * A fix is precise only when the app held FINE location AND the carrier reported an accuracy at the moment the
     * fix was taken. The grant is CAPTURED INTO the fix ([CachedFix.capturedPreciseGrant]) rather than re-derived
     * from the current permission later: a fine fix with an unknown accuracy is still raw fine-grade coordinates,
     * so it must not be served once FINE is gone even though its `approximate` flag reads true.
     * An unknown time stays unknown ([CachedFix.fixUtcMs] null) rather than being replaced with "now", and an
     * unknown or far-future time is classified unknown.
     */
    internal fun toCachedFix(
        raw: RawFix,
        hasFine: Boolean,
        hasCoarse: Boolean,
        nowUtcMs: Long = System.currentTimeMillis(),
        maxFutureSkewMs: Long = MAX_FUTURE_SKEW_MS,
        /**
         * Whether the reference [nowUtcMs] (the phone clock) may be used to censure the fix's own UTC time. When
         * the phone clock is not trusted, a GPS fix time that is ahead of it is still kept: the earlier bug was
         * trusting the phone clock, so an untrusted clock must not delete the GPS-reported time.
         */
        trustReferenceClock: Boolean = true,
    ): RecordingContextProvider.CachedFix? {
        if (!raw.lat.isFinite() || !raw.lon.isFinite()) return null
        if (raw.lat !in -90.0..90.0 || raw.lon !in -180.0..180.0) return null
        if (!hasFine && !hasCoarse) return null
        val fixMs = raw.timeMs.takeIf { t ->
            if (t <= 0L) false
            else if (trustReferenceClock) t <= nowUtcMs + maxFutureSkewMs
            else t in ABSOLUTE_MIN_UTC_MS..ABSOLUTE_MAX_UTC_MS
        }
        val accuracy = raw.accuracyMeters.takeIf { raw.hasAccuracy && it > 0f && it.isFinite() }
        return RecordingContextProvider.CachedFix(
            lat = raw.lat,
            lon = raw.lon,
            fixUtcMs = fixMs,
            accuracyMeters = accuracy,
            approximate = !hasFine || accuracy == null,
            capturedFineGrant = hasFine,
        )
    }

    /**
     * Whether an already-cached fix may be served under the current grant.
     *
     * A fix taken under FINE ([CachedFix.capturedFineGrant]) must NOT be relabelled and served under a coarse-only
     * grant: the raw fine coordinates would be presented as coarse. Dropping is preferred over relabelling. This
     * keys on the CAPTURED grant, not the `approximate` flag: a fine fix with an unknown accuracy has
     * `approximate = true` yet is still raw fine-grade coordinates and must be dropped.
     */
    internal fun mayServeCached(cached: RecordingContextProvider.CachedFix, hasFine: Boolean): Boolean =
        !cached.capturedFineGrant || hasFine

    /**
     * Whether an explicit clear intent should be emitted for a build that has NO fix to send.
     *
     * A clear is destructive on the device (it erases a stored valid fix), so absence of a LOCAL fix is not enough:
     * a healthy permission with a cold cache, location services off, a transient request timeout, or an unknown
     * provider must NOT clear. Only a full permission loss, or a cached fix actively invalidated by a grant
     * downgrade (with no authorized replacement), is an explicit clear intent. Otherwise the caller omits both the
     * location and the clear key, leaving the device's stored context untouched.
     */
    internal fun clearIntent(hasAnyPermission: Boolean, cacheInvalidatedByGrant: Boolean): Boolean =
        !hasAnyPermission || cacheInvalidatedByGrant

    /**
     * The phone's conservative belief that its clock is usable, from two evidence-backed signals only.
     *
     * [autoTimeSetting] is the Android auto-time setting: true means the phone believes the network set the clock,
     * which is the only supported belief signal. null means the setting could not be read, which is uncertain.
     * A GPS fix carries its own UTC time; when that fix's time disagrees with the phone clock by more than
     * [MAX_GPS_CLOCK_SKEW_MS], the phone clock is demonstrably wrong, so the belief drops to false even if auto-time
     * reads on. auto-time enabled is a BELIEF, not a verified UTC guarantee, and is documented as such.
     */
    const val MAX_GPS_CLOCK_SKEW_MS: Long = 3_600_000L

    internal fun phoneClockBelief(autoTimeSetting: Boolean?, gpsTimeMs: Long?, phoneNowMs: Long): Boolean {
        if (autoTimeSetting != true) return false
        if (gpsTimeMs != null && gpsTimeMs > 0L) {
            // An older acquisition time is fix age, not evidence that today's phone clock is wrong.
            if (gpsTimeMs > phoneNowMs && gpsTimeMs - phoneNowMs > MAX_GPS_CLOCK_SKEW_MS) return false
        }
        return true
    }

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

    /**
     * The Android auto-time setting, read synchronously and offline. Returns null below API 17 or when the read
     * throws (a hostile ROM), which the provider treats as uncertain rather than guessing.
     */
    override fun autoTimeEnabled(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return null
        return runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME) == 1 }
            .getOrNull()
    }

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

    suspend fun withNearbyAddressOutcome(ctx: JSONObject): NearbyAddressOutcome {
        val enriched = withNearbyAddress(ctx)
        return if (enriched.isNull("nearbyAddress")) NearbyAddressOutcome.Empty else NearbyAddressOutcome.Found(enriched)
    }
}

internal sealed interface NearbyAddressOutcome {
    data class Found(val context: JSONObject) : NearbyAddressOutcome
    data object Empty : NearbyAddressOutcome
    data object Unavailable : NearbyAddressOutcome
}

internal class RecordingContextProvider internal constructor(
    private val platform: LocationPlatform,
    private val geocoder: ReverseGeocoder,
) : RecordingContextSource {

    constructor(context: Context, geocoder: ReverseGeocoder) : this(AndroidLocationPlatform(context), geocoder)

    /** In-memory only, so no background location ever persists. Atomic so a callback fix cannot be lost to a race. */
    private val cached = java.util.concurrent.atomic.AtomicReference<CachedFix?>(null)

    /** The raw platform fix time most recently observed, for the clock cross-check even when it is out of bounds. */
    private var lastRawFixTimeMs: Long? = null

    internal data class CachedFix(
        val lat: Double,
        val lon: Double,
        /** Null when the platform gave no usable fix time; never fabricated. */
        val fixUtcMs: Long?,
        val accuracyMeters: Float?,
        val approximate: Boolean,
        /** True when FINE was held when this fix was taken, regardless of accuracy. */
        val capturedFineGrant: Boolean = false,
    )

    /**
     * Builds the bounded context object for the wire. Always carries the clock/timezone and the context version;
     * adds a location fix only when permitted and available. Never throws: a failed lookup still returns a usable
     * time-only context.
     *
     * `clearLocation` is emitted ONLY on a real clear intent (permission fully lost, or an authorized cached fix
     * invalidated). A transient absence (cold cache, services off, request timeout) omits both the location and the
     * key, because the device merges an update into its stored context and an implicit clear would erase a valid fix.
     */
    override suspend fun build(nowUtcMs: Long): JSONObject {
        val zone = TimeZone.getDefault()
        val offsetMin = zone.getOffset(nowUtcMs) / 60_000
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        val hasAnyPermission = fine || coarse
        // Establish the fix first: its raw GPS time is one of the clock-belief signals. latestFix may fire a
        // last-known callback that writes the cache, so the cache is read AFTER it (a callback landing mid-read
        // must be observed, not missed).
        val fix = if (hasAnyPermission) latestFix(nowUtcMs) else null
        // A clear is only for a cached fix that the CURRENT grant no longer covers (a real downgrade). This is read
        // after latestFix so a callback-filled authorized fix is seen; a cold/absent cache is never a clear, and a
        // transient absence (services off, timeout) is not a clear either.
        val postCache = cached.get()
        val cacheInvalidatedByGrant =
            postCache != null && !RecordingContextPolicy.mayServeCached(postCache, fine)
        val rawGpsTimeMs = lastRawFixTimeMs?.takeIf { it > 0L }
        val out = JSONObject().apply {
            put("startedAtUtcMs", nowUtcMs)
            put("contextSyncedAtUtcMs", nowUtcMs)
            // A phone clock BELIEF, not a device trust and not a verified UTC claim. Derived from the Android
            // auto-time setting plus any known GPS time conflict; uncertain or off is reported false.
            put("timeSynchronized", RecordingContextPolicy.phoneClockBelief(platform.autoTimeEnabled(), rawGpsTimeMs, nowUtcMs))
            put("timezoneOffsetMinutes", offsetMin)
            put("timezoneId", zone.id)
            put("contextVersion", CONTEXT_VERSION)
        }
        // Time becomes the device clock anchor; location is optional and best-effort.
        if (fix != null) {
            out.put("latitude", fix.lat)
            out.put("longitude", fix.lon)
            // An unknown fix time is omitted rather than replaced with the sync time.
            fix.fixUtcMs?.let { out.put("locationFixUtcMs", it) }
            out.put("approximate", fix.approximate)
            fix.accuracyMeters?.let { out.put("accuracyMeters", it.toDouble()) }
        } else if (RecordingContextPolicy.clearIntent(hasAnyPermission, cacheInvalidatedByGrant)) {
            // An explicit clear intent: the device must drop whatever location it still holds.
            out.put("clearLocation", true)
        }
        return out
    }

    /** True when the app currently holds a location permission the provider can use. */
    fun hasLocationPermission(): Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    /**
     * Latest permitted fix: a fresh one from lastKnown/providers, else the in-memory cache. Reads only; never
     * starts an always-on location loop. An unauthorized cached fix is EXCLUDED FROM SELECTION before pickLatest,
     * so a newer precise cache can never shadow an authorized coarse last-known. It is retained, not evicted, so a
     * later FINE regrant can serve it again; it is simply never returned while the current grant does not cover it.
     */
    private fun latestFix(nowUtcMs: Long): CachedFix? {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        // A full permission loss excludes any previously cached coordinates.
        if (!fine && !coarse) return null
        val provider = platform.enabledProvider()
        // Reading lastKnown may synchronously fire a stream callback that writes the cache, so the cache is read
        // only AFTER this read: a callback landing mid-read must be served, not missed.
        val raw = provider?.let { platform.lastKnown(it) }
        lastRawFixTimeMs = raw?.timeMs?.takeIf { it > 0L }
        val fresh = raw?.let { toCache(it, nowUtcMs) }
        if (fresh != null) {
            // Atomic read-modify-write: a callback fix that landed after the read still wins via policy.
            val latest = cached.updateAndGet { current ->
                RecordingContextPolicy.pickLatest(current?.takeIf { RecordingContextPolicy.mayServeCached(it, fine) }, fresh)
            }
            return latest?.takeIf { RecordingContextPolicy.mayServeCached(it, fine) }
        }
        // No fresh fix: serve the current cache only if the CURRENT grant still authorizes it. Read now (not before
        // the lastKnown call) so a callback-written authorized fix is returned.
        return cached.get()?.takeIf { RecordingContextPolicy.mayServeCached(it, fine) }
    }

    private fun toCache(raw: RawFix, nowUtcMs: Long): CachedFix? = RecordingContextPolicy.toCachedFix(
        raw = raw,
        hasFine = granted(Manifest.permission.ACCESS_FINE_LOCATION),
        hasCoarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        nowUtcMs = nowUtcMs,
        // The phone clock may only censure the fix's own UTC time when the phone believes its clock is set.
        trustReferenceClock = platform.autoTimeEnabled() == true,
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
                                val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
                                cached.updateAndGet { current ->
                                    RecordingContextPolicy.pickLatest(
                                        current?.takeIf { RecordingContextPolicy.mayServeCached(it, fine) }, fix)
                                }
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
            // A TimeoutCancellationException can come from THIS call's own withTimeout OR from an enclosing
            // withTimeout that cancelled the parent. Distinguish by liveness: an active coroutine means the
            // exception was our own budget (plain false); a dead parent must propagate, not masquerade as false.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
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

    override suspend fun withNearbyAddressOutcome(ctx: JSONObject): NearbyAddressOutcome = reverseGeocodeOutcome(geocoder, ctx)

    private fun granted(p: String): Boolean = platform.isGranted(p)

    companion object {
        private const val TAG = "NoteBuddyCtx"

        /** The wire context shape this sender emits; matches the firmware CONTEXT_VERSION. */
        const val CONTEXT_VERSION: Int = 1

        /** Wire flag telling the device to drop its stored location; the phone has none authorized. */
        const val CLEAR_LOCATION: String = "clearLocation"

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
    return (reverseGeocodeOutcome(geocoder, ctx) as? NearbyAddressOutcome.Found)?.context ?: ctx
}

internal suspend fun reverseGeocodeOutcome(geocoder: ReverseGeocoder, ctx: JSONObject): NearbyAddressOutcome {
    val lat = ctx.optDouble("latitude", Double.NaN)
    val lon = ctx.optDouble("longitude", Double.NaN)
    if (!lat.isFinite() || !lon.isFinite()) return NearbyAddressOutcome.Empty
    // Only an explicit JSON BOOLEAN false means precise. A missing key, JSON null, a string, or any other type is
    // uncertainty, so it defaults conservatively to approximate: a context that never stated a precise boolean can
    // never be labelled with a precise street or building.
    val approximate = ctx.opt("approximate") as? Boolean ?: true
    val result = when (val outcome = geocoder.reverseOutcome(lat, lon, approximate)) {
        is ReverseGeocodeOutcome.Found -> outcome.address
        ReverseGeocodeOutcome.Empty -> return NearbyAddressOutcome.Empty
        ReverseGeocodeOutcome.Unavailable -> return NearbyAddressOutcome.Unavailable
    }
    ctx.put("nearbyAddress", result.address)
    ctx.put("geocodingProvider", result.provider)
    ctx.put("geocodedAtUtcMs", System.currentTimeMillis())
    return NearbyAddressOutcome.Found(ctx)
}
