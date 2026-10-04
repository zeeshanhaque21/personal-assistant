package app.notebuddy.core.device

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import app.notebuddy.core.secret.SecretStore
import app.notebuddy.core.net.Http
import app.notebuddy.core.store.DeviceStore
import app.notebuddy.core.store.ReceivedLedger
import app.notebuddy.domain.DeviceRepository
import app.notebuddy.domain.DeviceMode
import app.notebuddy.domain.DeviceState
import app.notebuddy.domain.DiscoveredDevice
import app.notebuddy.domain.LinkState
import app.notebuddy.domain.Note
import app.notebuddy.domain.PairingState
import app.notebuddy.domain.PairingStep
import app.notebuddy.domain.WifiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.NonCancellable
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Device link: BLE pairing/provisioning/status plus the Wi-Fi HTTP transfer of pending notes.
 *
 * Pairing is LE Secure Connections bonding (Android shows the passkey dialog). After bonding we read the Info
 * characteristic for the MAC/firmware and, on the first transfer, fetch the HTTP token with `get_token`.
 */
@SuppressLint("MissingPermission")
internal class DeviceRepositoryImpl(
    private val context: Context,
    private val scope: CoroutineScope,
    private val secrets: SecretStore,
    private val store: DeviceStore,
    private val notesDir: File,
    private val received: ReceivedLedger,
    private val onNoteTransferred: suspend (note: Note, ackTitle: String?) -> Unit,
    private val deleteAfterTransfer: () -> Boolean,
    private val onBacklogChanged: () -> Unit,
    private val contextProvider: RecordingContextSource,
) : DeviceRepository {

    private val _state = MutableStateFlow(
        DeviceState(
            link = LinkState.UNPAIRED,
            name = null,
            mac = store.mac(),
            firmware = null,
            batteryPct = null,
            charging = null,
            recording = false,
            pendingNotes = 0,
            wifi = null,
            wifiSsid = null,
            ip = null,
            sdUsedMb = null,
            sdTotalMb = null,
            lastSeen = null,
            mode = null,
            captureActive = false,
            deviceHotspotCapable = false,
            network = null,
        ),
    )
    override val state: StateFlow<DeviceState> = _state.asStateFlow()

    private val _discovered = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    override val discovered: StateFlow<List<DiscoveredDevice>> = _discovered.asStateFlow()

    private val _pairing = MutableStateFlow(PairingState(PairingStep.IDLE, null, null))
    override val pairing: StateFlow<PairingState> = _pairing.asStateFlow()

    private val _missingPermissions = MutableStateFlow(requiredPermissions().filterNot(::granted))
    override val missingPermissions: StateFlow<List<String>> = _missingPermissions.asStateFlow()

    private var gatt: GattClient? = null
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private val seen = ConcurrentHashMap<String, DiscoveredDevice>()
    private val transferLock = Mutex()
    private var statusJob: Job? = null
    @Volatile private var lastAutoFailMs = 0L

    private val adapter: BluetoothAdapter? get() = GattClient.manager(context).adapter

    /** Seeds the saved identity from disk so a previously paired device shows as IDLE, not UNPAIRED. */
    suspend fun restoreSaved() {
        val saved = store.load()
        if (saved.mac != null) {
            _state.value = _state.value.copy(
                link = LinkState.IDLE,
                mac = saved.mac,
                name = saved.name,
                firmware = saved.firmware,
                mode = saved.mode?.let(DeviceMode::fromWire),
            )
        }
    }

    override fun onPermissionsChanged() {
        _missingPermissions.value = requiredPermissions().filterNot(::granted)
    }

    override suspend fun startScan(): Result<Unit> = runCatching {
        if (!hasPermissions()) throw SecurityException("missing Bluetooth permissions")
        val a = adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        if (!a.isEnabled) throw IllegalStateException("Bluetooth is off")
        val le = a.bluetoothLeScanner ?: throw IllegalStateException("BLE scanner unavailable")
        seen.clear()
        _discovered.value = emptyList()
        _state.value = _state.value.copy(link = LinkState.SEARCHING)
        scanner = le
        // Callback type set explicitly. With the builder default the platform's
        // ScanController logged "unexpected callbackType=FIRST_MATCH" and did not
        // report the match, so the device was found by the radio and then dropped
        // before it ever reached the list.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        // A scan left running by an earlier attempt (e.g. a failed pairing) makes startScan fail with
        // SCAN_FAILED_ALREADY_STARTED and the retry finds nothing; restart it cleanly instead.
        runCatching { le.stopScan(scanCallback) }
        le.startScan(listOf(BleProtocol.scanFilter()), settings, scanCallback)
    }

    override suspend fun stopScan() {
        val le = adapter?.bluetoothLeScanner
        runCatching { scanCallback.let { le?.stopScan(it) } }
        scanner = null
        if (_state.value.link == LinkState.SEARCHING) {
            _state.value = _state.value.copy(link = if (store.mac() != null) LinkState.IDLE else LinkState.UNPAIRED)
        }
    }

    override suspend fun pair(address: String): Result<Unit> = detached {
        _pairing.value = PairingState(PairingStep.CONNECTING, null, null)
        val device = adapter?.getRemoteDevice(address) ?: throw IllegalStateException("unknown address $address")
        val client = GattClient(context, device)
        try {
            client.connect()
            // Info is readable before bonding; Status, Command and Response need the encrypted link.
            val info = client.readInfo()
            _pairing.value = PairingState(PairingStep.AWAITING_PASSKEY, info.name, null)

            // LE Secure Connections bonding: createBond triggers the system passkey dialog.
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                if (!device.createBond()) throw IllegalStateException("Android could not start pairing")
                val ok = awaitBond(device, 90_000L)
                if (!ok) throw IllegalStateException("bonding failed or was cancelled")
            }
            _pairing.value = PairingState(PairingStep.BONDED, info.name, null)
            client.enableNotifications()
            setTime(client)

            val status = client.refreshStatus()
            _pairing.value = PairingState(PairingStep.FETCHING_TOKEN, info.name, null)
            secrets.put(TOKEN_NAME, fetchToken(client))
            store.save(mac = info.mac.ifEmpty { address }, address = address, name = info.name, firmware = info.firmware)

            gatt = client
            _pairing.value = PairingState(PairingStep.DONE, info.name, null)
            applyStatus(status, info)
            watchStatus(client)
        } catch (t: Throwable) {
            client.close()
            _pairing.value = PairingState(PairingStep.FAILED, null, t.message ?: t.javaClass.simpleName)
            throw t
        }
    }

    override suspend fun provisionWifi(ssid: String, password: String): Result<Unit> = detached {
        require(ssid.isNotBlank()) { "SSID required" }
        val client = ensureConnected()
        val resp = client.command(
            JSONObject().apply {
                put("op", "wifi")
                put("ssid", ssid)
                put("pass", password)
            },
            WIFI_TIMEOUT_MS,
        )
        if (!resp.optBoolean("ok", false)) throw IllegalStateException(wifiError(resp.optString("err")))
        refreshState()
    }

    /**
     * Reads the phone's own local-only hotspot credentials and hands them to the
     * device as its fallback network. The device prefers its configured home
     * network and only joins the hotspot when that is unreachable, so this never
     * pulls a working device off the LAN.
     */
    override suspend fun provisionHotspotFallback(): Result<Unit> = detached {
        val (ssid, pass) = localHotspotCredentials()
            ?: throw IllegalStateException("could not read hotspot credentials")
        val client = ensureConnected()
        val resp = client.command(
            JSONObject().apply {
                put("op", "wifi_fallback")
                put("ssid", ssid)
                put("pass", pass)
            },
            WIFI_TIMEOUT_MS,
        )
        if (!resp.optBoolean("ok", false)) throw IllegalStateException(wifiError(resp.optString("err")))
        refreshState()
    }

    override suspend fun clearHotspotFallback(): Result<Unit> = detached {
        val client = ensureConnected()
        val resp = client.command(JSONObject().put("op", "wifi_fallback").put("ssid", ""), WIFI_TIMEOUT_MS)
        if (!resp.optBoolean("ok", false)) throw IllegalStateException(wifiError(resp.optString("err")))
        refreshState()
    }

    /**
     * Re-adopts a Note Buddy that Android still has bonded after the app was
     * reinstalled. The OS bond lives outside app data, so it survives; the app's
     * own record does not. Without this the user is forced to unpair by hand in
     * system settings, which is exactly the dead end this replaces.
     */
    override suspend fun adoptBondedDevice(): Result<String?> = detached {
        val a = adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        if (!hasPermissions()) throw SecurityException("missing Bluetooth permissions")
        val bonded = a.bondedDevices.orEmpty()
        val target = bonded.firstOrNull { d ->
            runCatching { d.name }.getOrNull()?.let(BleProtocol::hasDeviceName) == true
        } ?: return@detached null
        val addr = target.address
        // Connect the same way the app connects to a known device, so the state
        // that ends up here is produced by exactly one code path.
        val client = GattClient(context, a.getRemoteDevice(addr))
        client.connect()
        val status = client.refreshStatus()
        applyStatus(status, null)
        val name = runCatching { target.name }.getOrNull()
            ?: status.optString("name", BLE_UNKNOWN)
        val firmware = status.optString("fw").takeIf { it.isNotBlank() }
        _state.value = _state.value.copy(
            link = LinkState.BLE_CONNECTED,
            mac = addr,
            name = name,
            firmware = firmware,
        )
        store.save(mac = addr, address = addr, name = name, firmware = firmware)
        addr
    }

    /**
     * Starts the phone's hotspot with credentials WE choose, and returns them.
     *
     * The old LocalOnlyHotspotReservation flow is gone on API 37: there is no
     * getLocalOnlyHotspot / addLocalOnlyHotspotListener / requestLocalOnlyHotspot,
     * and the reservation no longer exposes getWifiInfo(). The app therefore
     * cannot read back the SSID and password the system generated, which kills
     * "provision whatever hotspot the phone happens to be running".
     *
     * startLocalOnlyHotspotWithConfiguration is the replacement: supplying the
     * SoftApConfiguration means we choose the credentials, so we know them and
     * can hand the same pair to the device as its fallback network.
     *
     * NOT YET VERIFIED: whether this needs ACCESS_FINE_LOCATION on this API
     * level. If it does, it has to be requested at the point of opting in
     * rather than up front, or the feature is not worth the prompt.
     */
    private suspend fun localHotspotCredentials(): Pair<String, String>? {
        val wm = context.getSystemService(android.net.wifi.WifiManager::class.java) ?: return null
        // Derived from the device identity, so re-provisioning does not need a new password.
        val suffix = store.load().mac?.takeLast(4)?.uppercase() ?: "0000"
        val ssid = "NoteBuddy-$suffix"
        val pass = "nb" + suffix.lowercase() + "spot"
        val cfg = android.net.wifi.SoftApConfiguration.Builder()
            .setWifiSsid(android.net.wifi.WifiSsid.fromBytes(ssid.toByteArray(Charsets.UTF_8)))
            // WPA2 rather than WPA3-SAE: the ESP32-S3 in this project does WPA2, and
            // a fallback network that will not join is worse than no fallback.
            .setPassphrase(pass, android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            .build()
        return suspendCancellableCoroutine { cont ->
            val callback = object : android.net.wifi.WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: android.net.wifi.WifiManager.LocalOnlyHotspotReservation) {
                    if (cont.isActive) cont.resume(ssid to pass)
                }

                override fun onFailed(reason: Int) {
                    Log.w(TAG, "hotspot start failed: $reason")
                    if (cont.isActive) cont.resume(null)
                }
            }
            runCatching {
                wm.startLocalOnlyHotspotWithConfiguration(
                    cfg, ContextCompat.getMainExecutor(context), callback,
                )
            }.onFailure {
                Log.w(TAG, "hotspot could not start", it)
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    /**
     * Runs a user-started operation in the engine scope. The screen that started it may go away (tab switch,
     * sheet closed) while a sleeping device takes seconds to answer; the work still finishes and the caller
     * just stops waiting, instead of the cancellation surfacing as a failed pairing, sync or Wi-Fi change.
     */
    private suspend fun <T> detached(block: suspend () -> T): Result<T> =
        scope.async { runCatching { block() }.onFailure { Log.w(TAG, "device operation failed", it) } }.await()

    override suspend fun syncNow(): Result<Int> = detached {
        transferLock.withLock {
            try {
                transferPending(manualRetry = true)
            } finally {
                releaseLink()
            }
        }
    }

    override suspend fun setMode(mode: DeviceMode): Result<Unit> = detached {
        transferLock.withLock {
            try {
                val client = ensureConnected()
                val response = client.command(JSONObject().put("op", "set_mode").put("mode", mode.wireName))
                if (!response.optBoolean("ok") || response.optString("mode") != mode.wireName)
                    throw IllegalStateException("The device did not confirm this mode; wake it or update its firmware")
                applyStatus(client.refreshStatus(), null)
                if (_state.value.mode != mode) throw IllegalStateException("Device mode confirmation did not match")
                store.saveConfirmedMode(mode.wireName)
            } finally {
                releaseLink()
            }
        }
    }

    /**
     * Protocol step 5: drop the GATT link after a transfer. While a phone stays connected the device
     * stops advertising, so the background scan could never see its next note, and the link costs the
     * device battery. Commands reconnect on demand via [ensureConnected].
     */
    private fun releaseLink() {
        val client = gatt ?: return
        statusJob?.cancel()
        statusJob = null
        gatt = null
        client.close()
        if (_state.value.link != LinkState.UNPAIRED) {
            _state.value = _state.value.copy(link = LinkState.IDLE, wifi = null, ip = null, network = null)
        }
    }

    override suspend fun forget(): Result<Unit> = detached {
        stopScan()
        // Best effort: free the device's single bond slot, then drop Android's bond so a later pairing starts clean.
        runCatching { withTimeout(10_000L) { ensureConnected().command(JSONObject().put("op", "unpair")) } }
            .onFailure { Log.w(TAG, "unpair not confirmed by the device", it) }
        store.address()?.let { address ->
            runCatching {
                val device = adapter?.getRemoteDevice(address)
                device?.javaClass?.getMethod("removeBond")?.invoke(device)
            }.onFailure { Log.w(TAG, "removeBond failed", it) }
        }
        gatt?.close()
        gatt = null
        statusJob?.cancel()
        secrets.delete(TOKEN_NAME)
        store.clear()
        _state.value = _state.value.copy(
            link = LinkState.UNPAIRED,
            mode = null,
            captureActive = false,
            captureDroppedChunks = 0,
            deviceHotspotCapable = false,
            network = null,
            recording = false,
            name = null,
            mac = null,
            firmware = null,
            batteryPct = null,
            charging = null,
            pendingNotes = 0,
            wifi = null,
            wifiSsid = null,
            ip = null,
            lastSeen = null,
        )
        onBacklogChanged()
    }

    /** Called by the PendingScanReceiver when the advertisement has the pending flag set. */
    /** Suspends until the transfer finishes, so the calling foreground service stays up for its duration. */
    suspend fun onPendingAdvertised(address: String): Result<Int> {
        if (!address.equals(store.address(), ignoreCase = true) ||
            System.currentTimeMillis() - lastAutoFailMs <= AUTO_RETRY_MS || !transferLock.tryLock())
            return Result.success(0)
        return try {
            runCatching {
                if (gatt?.connected?.value != true) connectStored(address)
                transferPending()
            }.onFailure {
                lastAutoFailMs = System.currentTimeMillis()
                Log.w(TAG, "background transfer failed", it)
            }
        } finally {
            releaseLink()
            transferLock.unlock()
        }
    }

    private suspend fun connectStored(address: String) {
        val device = adapter?.getRemoteDevice(address) ?: throw IllegalStateException("Bluetooth adapter unavailable")
        val client = GattClient(context, device)
        try {
            client.connect()
            client.enableNotifications()
            setTime(client)
            applyStatus(client.refreshStatus(), null)
        } catch (t: Throwable) {
            client.close()
            throw t
        }
        gatt = client
        watchStatus(client)
    }

    /** The live GATT link, reconnecting to the paired device when it dropped. */
    private suspend fun ensureConnected(): GattClient {
        gatt?.takeIf { it.connected.value }?.let { return it }
        val address = store.address() ?: throw IllegalStateException("no paired device")
        connectStored(address)
        return gatt ?: throw IllegalStateException("device not connected")
    }

    private suspend fun transferPending(manualRetry: Boolean = false): Int {
        if (Build.VERSION.SDK_INT >= API_LOCAL_NETWORK && !granted(PERMISSION_LOCAL_NETWORK)) {
            onPermissionsChanged()
            throw IllegalStateException("Allow access to devices on your local network so notes can arrive over Wi-Fi.")
        }
        val client = ensureConnected()
        val mac = _state.value.mac ?: store.mac() ?: throw IllegalStateException("no paired device")
        val token = secrets.get(TOKEN_NAME) ?: fetchToken(client).also { secrets.put(TOKEN_NAME, it) }

        val status = client.refreshStatus()
        var hotspot: DeviceHotspot.Connection? = null
        var transferClient: okhttp3.OkHttpClient? = null
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val vpnActive = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val useDeviceAp = shouldUseDeviceHotspot(status.optBoolean("device_ap"), vpnActive)
        var ip = status.optString("ip")
        try {
        if (useDeviceAp) {
            val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
            if (!granted(permission)) {
                onPermissionsChanged()
                throw SecurityException("Allow nearby Wi-Fi access to receive notes from the device hotspot")
            }
            val response = client.command(JSONObject().put("op", "ap_start").put("retry", manualRetry), WIFI_TIMEOUT_MS)
            if (!response.optBoolean("ok")) throw IllegalStateException(wifiError(response.optString("err")))
            ip = response.optString("ip")
            if (ip.isEmpty()) throw IllegalStateException("The device reported no hotspot address")
            hotspot = DeviceHotspot(context).join(response.getString("ssid"), response.getString("pass"))
            _state.value = _state.value.copy(ip = ip, wifi = WifiState.UP, network = "device_ap")
        } else if (status.optString("wifi") != "up" || ip.isEmpty() || status.optString("net") == "device_ap") {
            // wifi_up otherwise reuses an already-running AP and returns an address the VPN cannot reach.
            if (status.optString("net") == "device_ap") {
                val down = client.command(JSONObject().put("op", "wifi_down"))
                if (!down.optBoolean("ok")) throw IllegalStateException("The device did not close its hotspot")
            }
            val resp = client.command(JSONObject().put("op", "wifi_up"), WIFI_TIMEOUT_MS)
            if (!resp.optBoolean("ok", false)) throw IllegalStateException(
                if (vpnActive) "With a VPN enabled, connect Note Buddy and this phone to the same Wi-Fi network. " +
                    "Configure the device's Wi-Fi in Settings, then retry sync."
                else wifiError(resp.optString("err")),
            )
            ip = resp.optString("ip").ifEmpty { client.refreshStatus().optString("ip") }
            if (ip.isEmpty()) throw IllegalStateException("device reported no Wi-Fi address")
            _state.value = _state.value.copy(ip = ip, wifi = WifiState.UP)
        }

        val network = hotspot?.network
        val httpClient = if (network == null) Http.client else Http.client.newBuilder()
            .socketFactory(network.socketFactory)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
            .connectionPool(okhttp3.ConnectionPool())
            .build()
            .also { transferClient = it }
        val http = DeviceHttp(token, httpClient)
        // Refresh the device's context over the supported Wi-Fi path too, so a session that never saw a BLE
        // handshake still keeps the device current. Best-effort: a rejected or failed update never fails a transfer.
        runCatching { withContext(Dispatchers.IO) { http.sendContext(ip, contextProvider.build()) } }
            .onFailure { Log.d(TAG, "context over Wi-Fi failed", it) }
        runCatching { withContext(Dispatchers.IO) { http.info(ip) } }.onSuccess { i ->
            // Name and firmware change with firmware updates (for example the Note Buddy rename), not only at pairing.
            val prev = _state.value
            val name = i.name.ifEmpty { null } ?: prev.name
            val firmware = i.firmware.ifEmpty { null } ?: prev.firmware
            if (name != prev.name || firmware != prev.firmware) {
                store.address()?.let { store.save(mac = mac, address = it, name = name, firmware = firmware) }
            }
            _state.value = _state.value.copy(
                name = name,
                firmware = firmware,
                batteryPct = i.batteryPct ?: _state.value.batteryPct,
                charging = i.charging ?: _state.value.charging,
                sdUsedMb = i.sdUsedMb ?: _state.value.sdUsedMb,
                sdTotalMb = i.sdTotalMb ?: _state.value.sdTotalMb,
            )
        }
        _state.value = _state.value.copy(link = LinkState.TRANSFERRING)
        try {
            return receiveCompletedNotes(http, ip, mac, notesDir, received, onNoteTransferred, deleteAfterTransfer, ::refreshState)
        } finally {
            _state.value = _state.value.copy(link = LinkState.BLE_CONNECTED)
        }
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    withTimeout(5_000) { client.command(JSONObject().put("op", if (useDeviceAp) "sync_done" else "wifi_down")) }
                }.onFailure { Log.w(TAG, "device session shutdown was not confirmed", it) }
                transferClient?.connectionPool?.evictAll()
                hotspot?.close()
            }
        }
    }

    private suspend fun fetchToken(client: GattClient): String {
        val resp = client.command(JSONObject().put("op", "get_token"))
        if (!resp.optBoolean("ok", true)) throw IllegalStateException(resp.optString("err", "get_token failed"))
        return resp.optString("token").ifEmpty { throw IllegalStateException("empty device token") }
    }

    private suspend fun awaitBond(device: BluetoothDevice, timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        // createBond() is asynchronous: bondState reads BOND_NONE until the stack reports BONDING, so
        // NONE only means failure once BONDING was seen (or it never started within the grace period).
        var sawBonding = false
        while (System.currentTimeMillis() - start < timeoutMs) {
            when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> return true
                BluetoothDevice.BOND_BONDING -> sawBonding = true
                BluetoothDevice.BOND_NONE ->
                    if (sawBonding || System.currentTimeMillis() - start > BOND_START_GRACE_MS) return false
            }
            delay(200)
        }
        return device.bondState == BluetoothDevice.BOND_BONDED
    }

    private fun watchStatus(client: GattClient) {
        statusJob?.cancel()
        statusJob = scope.launch {
            launch {
                client.connected.collect { up ->
                    if (!up && gatt === client && _state.value.link != LinkState.UNPAIRED) {
                        _state.value = _state.value.copy(link = LinkState.IDLE, wifi = null, ip = null)
                    }
                }
            }
            client.status.collect { json ->
                applyStatus(json, null)
                // A connected device with waiting notes: pull them now instead of waiting for the user.
                val ready = json.optInt("pending") > 0 &&
                    (json.optBoolean("device_ap") || (!json.optBoolean("rec") && json.optString("wifi") != "unconfigured")) &&
                    System.currentTimeMillis() - lastAutoFailMs > AUTO_RETRY_MS
                if (ready && !transferLock.isLocked) {
                    scope.launch {
                        if (transferLock.tryLock()) {
                            try {
                                runCatching { transferPending() }.onFailure {
                                    lastAutoFailMs = System.currentTimeMillis()
                                    Log.w(TAG, "auto transfer failed", it)
                                }
                                releaseLink()
                            } finally {
                                transferLock.unlock()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Sets the device clock (UTC plus a fixed-offset POSIX zone) so new notes get real timestamps and uids,
     * then sends the phone-supplied recording context (time, timezone, and the latest CACHED fix) as a separate
     * authenticated command. Both are best-effort and never await a location fix: this runs on the pairing and
     * reconnect handshake, so an 8 s fix timeout must not hold the link or delay the token fetch. A fresh fix is
     * requested independently, after the handshake, for the NEXT context update.
     */
    private suspend fun setTime(client: GattClient) {
        val now = System.currentTimeMillis()
        val ctxJson = contextProvider.build(now)
        val offsetMin = java.util.TimeZone.getDefault().getOffset(now) / 60_000
        // POSIX offsets are west-positive: UTC-7 is "LT7".
        val west = -offsetMin
        val tz = "LT" + (if (west < 0) "-" else "") + (kotlin.math.abs(west) / 60) +
            (if (kotlin.math.abs(west) % 60 != 0) ":%02d".format(kotlin.math.abs(west) % 60) else "")
        if (ctxJson.opt("timeSynchronized") == true) {
            runCatching { client.command(JSONObject().put("op", "set_time").put("unix", now / 1000).put("tz", tz)) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else Log.w(TAG, "set_time failed") }
        }
        sendContextOverBle(client, now)
    }

    /**
     * Sends the bounded context update over BLE on the handshake path, from the CACHED fix only. It never awaits
     * a fresh fix: this runs inside pairing (before the token fetch) and on every reconnect, so a location timeout
     * here would hold the link. After the command is sent, one permitted fresh fix is requested independently so a
     * LATER update can carry it; that request is bounded and never blocks the handshake. The payload is the compact
     * wire object the firmware validates, sized for a single ATT write; a full-precision object does not fit and
     * would be dropped, so it is never sent. A version-mismatched or older device answers "unknown_op", which is
     * swallowed.
     */
    private suspend fun sendContextOverBle(client: GattClient, nowMs: Long) {
        val ctxJson = runCatching { contextProvider.build(nowMs) }.getOrNull() ?: return
        val domain = runCatching {
            app.notebuddy.core.store.NoteCodec.recordingContextObject(ctxJson)
        }.getOrNull() ?: return
        val compact = app.notebuddy.core.store.NoteCodec.compactWire(domain) ?: return
        // The byte budget that matters is the FULL envelope the ATT write carries, not the bare payload: the
        // device frame is `{"op":"context", ...payload..., "id":<int>}`. Measuring only the payload understates
        // the write by the op and a maximal id, so the guard measures payload + op + a worst-case id against the
        // negotiated 244-byte budget. The id is appended later by GattClient; here we reserve its worst case.
        val payloadWithOp = JSONObject(compact.toString()).put("op", "context")
        val envelope = JSONObject(payloadWithOp.toString()).put("id", Int.MAX_VALUE)
        val bytes = envelope.toString().toByteArray(Charsets.UTF_8).size
        if (bytes > BLE_CONTEXT_ENVELOPE_MAX_BYTES) {
            // Should not happen: compactWire is unit-tested to fit the envelope. Fail loud rather than drop.
            Log.w(TAG, "context over BLE envelope would exceed $BLE_CONTEXT_ENVELOPE_MAX_BYTES bytes ($bytes); not sent")
            return
        }
        runCatching { client.command(payloadWithOp) }
            .onSuccess { resp ->
                if (!resp.optBoolean("ok", true)) Log.d(TAG, "device did not accept context: ${resp.optString("err")}")
            }
            .onFailure { Log.d(TAG, "context over BLE failed", it) }
        // Refresh a fresh fix off the handshake path, for the next update; never awaited here.
        scope.launch {
            runCatching { contextProvider.requestFreshFix() }
                .onFailure { t ->
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Log.d(TAG, "background fresh fix failed", t)
                }
        }
    }

    private suspend fun refreshState() {
        val client = gatt ?: return
        runCatching { applyStatus(client.refreshStatus(), null) }
    }

    private fun applyStatus(json: JSONObject, info: GattClient.Info?) {
        if (json.length() == 0 && info == null) return
        val prev = _state.value
        _state.value = prev.copy(
            link = when {
                prev.link == LinkState.TRANSFERRING -> LinkState.TRANSFERRING
                prev.link == LinkState.SEARCHING -> LinkState.SEARCHING
                else -> LinkState.BLE_CONNECTED
            },
            name = info?.name?.ifEmpty { null } ?: prev.name,
            firmware = info?.firmware?.ifEmpty { null } ?: prev.firmware,
            batteryPct = if (json.has("bat")) json.optInt("bat") else prev.batteryPct,
            charging = if (json.has("chg")) json.optBoolean("chg") else prev.charging,
            recording = if (json.has("rec")) json.optBoolean("rec") else prev.recording,
            pendingNotes = if (json.has("pending")) json.optInt("pending") else prev.pendingNotes,
            wifi = if (json.has("wifi")) parseWifi(json.optString("wifi")) else prev.wifi,
            // Status is the truth: an empty ip means Wi-Fi is down, not "keep the old address".
            wifiSsid = if (json.has("ssid")) json.optString("ssid").ifEmpty { null } else prev.wifiSsid,
            ip = if (json.has("ip")) json.optString("ip").ifEmpty { null } else prev.ip,
            // Which network the device is actually on, so the UI can say whether the
            // LAN address is the way to reach it or this phone's hotspot is.
            network = if (json.has("net")) json.optString("net").ifEmpty { null } else prev.network,
            mode = if (json.has("mode")) DeviceMode.fromWire(json.optString("mode")) else prev.mode,
            captureActive = if (json.has("capture")) json.optBoolean("capture") else prev.captureActive,
            captureDroppedChunks = if (json.has("drops")) json.optLong("drops").coerceAtLeast(0) else prev.captureDroppedChunks,
            deviceHotspotCapable = if (json.has("device_ap")) json.optBoolean("device_ap") else prev.deviceHotspotCapable,
            lastSeen = Instant.now(),
        )
        if (_state.value.mode != prev.mode) {
            _state.value.mode?.let { mode -> scope.launch { store.saveConfirmedMode(mode.wireName) } }
        }
    }

    private fun parseWifi(s: String): WifiState = when (s) {
        "up" -> WifiState.UP
        "connecting" -> WifiState.CONNECTING
        "down" -> WifiState.DOWN
        else -> WifiState.UNCONFIGURED
    }

    private fun wifiError(code: String): String = when (code) {
        "wifi_failed" -> "The device could not join the network. Check the name and password, and use a 2.4 GHz network."
        "" -> "The device did not confirm Wi-Fi"
        else -> "The device refused the request ($code)"
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            if (!BleProtocol.isNoteBuddyDevice(result)) return
            // The name arrives in the scan response rather than the advert, so
            // prefer the record's copy and fall back rather than dropping the
            // result when only the advertising packet was parsed.
            val name = record.deviceName ?: result.device.name ?: ""
            if (name.isNotEmpty() && !BleProtocol.hasDeviceName(name)) return
            // Payload after the company id is [version, flags, pending, battery].
            val flags = BleProtocol.flags(result) ?: 0
            val d = DiscoveredDevice(
                name.ifEmpty { BLE_UNKNOWN },
                result.device.address,
                result.rssi,
                flags and BleProtocol.FLAG_PAIRING != 0,
            )
            seen[result.device.address] = d
            _discovered.value = seen.values.sortedByDescending { it.rssi }
            BleProtocol.pendingCount(result)?.let { if (it > 0) pendingSeen = result.device.address }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed: $errorCode")
            // Already scanning with this callback: results keep arriving, so do not tear the scan down.
            if (errorCode == SCAN_FAILED_ALREADY_STARTED) return
            scope.launch { stopScan() }
        }
    }

    /** The most recent address that advertised pending notes, for the background transfer receiver. */
    @Volatile
    var pendingSeen: String? = null
        private set

    private fun requiredPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= API_LOCAL_NETWORK) add(PERMISSION_LOCAL_NETWORK)
    }

    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    /** Bluetooth only: notifications are optional and local network access only matters for the Wi-Fi transfer. */
    private fun hasPermissions(): Boolean = requiredPermissions()
        .filter { it == Manifest.permission.BLUETOOTH_SCAN || it == Manifest.permission.BLUETOOTH_CONNECT }
        .all(::granted)

    private fun sanitize(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")

    companion object {
        private const val TAG = "NoteBuddyDevice"
        private const val TOKEN_NAME = "device_token"
        private const val BLE_UNKNOWN = "Note Buddy"

        /** The device answers `wifi`/`wifi_up` after joining, or `wifi_failed` after its own 20 s. */
        private const val WIFI_TIMEOUT_MS = 30_000L
        private const val AUTO_RETRY_MS = 60_000L
        private const val BOND_START_GRACE_MS = 5_000L

        /** BLE ATT write budget is 244 payload bytes for one negotiated MTU-247 write; the envelope must fit. */
        private const val BLE_CONTEXT_ENVELOPE_MAX_BYTES = 244

        /** Android 17 local network protection: without it, connects to the device's LAN IP silently time out. */
        const val PERMISSION_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val API_LOCAL_NETWORK = 37
    }
}
