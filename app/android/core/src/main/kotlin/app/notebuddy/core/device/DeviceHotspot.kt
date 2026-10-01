package app.notebuddy.core.device

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Requests the private device AP without rerouting the app's internet traffic. */
internal class DeviceHotspot(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    class Connection(val network: Network, private val release: () -> Unit) : Closeable {
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }

    @SuppressLint("MissingPermission")
    suspend fun join(ssid: String, passphrase: String): Connection {
        require(ssid.isNotBlank() && ssid.toByteArray().size <= 32) { "Invalid device hotspot name" }
        require(passphrase.length in 8..63) { "Invalid device hotspot credentials" }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase).build())
            .build()
        var callback: ConnectivityManager.NetworkCallback? = null
        fun release() { callback?.let { runCatching { manager.unregisterNetworkCallback(it) } } }
        try {
            val network = withTimeout(90_000L) {
                suspendCancellableCoroutine<Network> { continuation ->
                    val delivered = AtomicBoolean(false)
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            if (delivered.compareAndSet(false, true)) continuation.resume(network)
                        }
                        override fun onUnavailable() {
                            if (delivered.compareAndSet(false, true)) continuation.resumeWithException(
                                IOException("Open Note Buddy and approve the device Wi-Fi connection to sync"),
                            )
                        }
                    }
                    callback = cb
                    continuation.invokeOnCancellation { release() }
                    if (continuation.isActive) {
                        manager.requestNetwork(request, cb, 90_000)
                        if (!continuation.isActive) release()
                    }
                }
            }
            return Connection(network, ::release)
        } catch (error: Throwable) {
            release()
            if (error is TimeoutCancellationException) throw IOException("Open Note Buddy and approve the device Wi-Fi connection to sync", error)
            throw error
        }
    }
}
