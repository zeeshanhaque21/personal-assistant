package app.notebuddy

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import app.notebuddy.domain.NoteBuddyServices

class NoteBuddyApp : Application() {
    private var cached: NoteBuddyServices? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Demo flavor: fakes. Live flavor: the :core engine. See ServicesProvider in each flavor source set.
     * Creation failures (for example the engine not being ready) come back as a failed Result so the
     * UI can show a clear error screen instead of crashing; call again to retry.
     */
    fun services(): Result<NoteBuddyServices> {
        cached?.let { return Result.success(it) }
        return runCatching { ServicesProvider.create(this) }
            .onSuccess { cached = it }
            .onFailure { Log.e("NoteBuddyApp", "Could not start services", it) }
    }

    /**
     * Registers a connectivity callback so the bounded context-address backfill retries a failed geocode when
     * the device comes back online (Gate C8 offline completion). Registered at most once per process and never
     * unregistered, matching the process-lifetime engine. A failure to register is logged and ignored: the
     * startup sweep still runs, this only adds the "connectivity returned" trigger.
     */
    override fun onCreate() {
        super.onCreate()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runCatching { ServicesProvider.onNetworkAvailable(this@NoteBuddyApp) }
                    .onFailure { Log.w("NoteBuddyApp", "context backfill trigger failed", it) }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess { networkCallback = cb }
            .onFailure { Log.w("NoteBuddyApp", "could not register connectivity callback", it) }
    }
}
