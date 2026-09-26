package app.amarnote.core.device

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
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import app.amarnote.core.secret.SecretStore
import app.amarnote.core.store.DeviceStore
import app.amarnote.domain.DeviceRepository
import app.amarnote.domain.DeviceState
import app.amarnote.domain.DiscoveredDevice
import app.amarnote.domain.LinkState
import app.amarnote.domain.Note
import app.amarnote.domain.PairingState
import app.amarnote.domain.PairingStep
import app.amarnote.domain.WifiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    private val onNoteTransferred: suspend (note: Note, ackTitle: String?) -> Unit,
    private val deleteAfterTransfer: () -> Boolean,
    private val onBacklogChanged: () -> Unit,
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

    private val adapter: BluetoothAdapter? get() = GattClient.manager(context)?.adapter

    /** Seeds the saved identity from disk so a previously paired device shows as IDLE, not UNPAIRED. */
    suspend fun restoreSaved() {
        val saved = store.load()
        if (saved.mac != null) {
            _state.value = _state.value.copy(
                link = LinkState.IDLE,
                mac = saved.mac,
                name = saved.name,
                firmware = saved.firmware,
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
        val filter = ScanFilter.Builder().setServiceUuid(
            android.os.ParcelUuid(BleProtocol.SERVICE),
        ).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        le.startScan(listOf(filter), settings, scanCallback)
    }

    override suspend fun stopScan() {
        val le = adapter?.bluetoothLeScanner
        runCatching { scanCallback.let { le?.stopScan(it) } }
        scanner = null
        if (_state.value.link == LinkState.SEARCHING) {
            _state.value = _state.value.copy(link = if (store.mac() != null) LinkState.IDLE else LinkState.UNPAIRED)
        }
    }

    override suspend fun pair(address: String): Result<Unit> = runCatching {
        _pairing.value = PairingState(PairingStep.CONNECTING, null, null)
        val device = adapter?.getRemoteDevice(address) ?: throw IllegalStateException("unknown address $address")
        val client = GattClient(context, device)
        try {
            client.connect()
            client.awaitNotifications()
            val info = client.readInfo()
            _pairing.value = PairingState(PairingStep.AWAITING_PASSKEY, info.name, null)

            // LE Secure Connections bonding: createBond triggers the system passkey dialog.
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                device.createBond()
                val ok = awaitBond(device, 60_000L)
                if (!ok) throw IllegalStateException("bonding failed or was cancelled")
            }
            _pairing.value = PairingState(PairingStep.BONDED, info.name, null)

            val status = runCatching { client.refreshStatus() }.getOrDefault(client.statusSnapshot())
            _pairing.value = PairingState(PairingStep.FETCHING_TOKEN, info.name, null)
            val token = if (status.optString("wifi") == "up" || status.optString("ip").isNotEmpty()) {
                fetchToken(client)
            } else {
                null
            }
            token?.let { secrets.put(TOKEN_NAME, it) }
            store.save(mac = info.mac.ifEmpty { address }, name = info.name, firmware = info.firmware)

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

    override suspend fun provisionWifi(ssid: String, password: String): Result<Unit> = runCatching {
        require(ssid.isNotBlank()) { "SSID required" }
        val client = requireGatt()
        val resp = client.command(JSONObject().apply {
            put("cmd", "wifi_provision")
            put("ssid", ssid)
            put("password", password)
        })
        if (!resp.optBoolean("ok", false)) throw IllegalStateException(resp.optString("err", "wifi_provision failed"))
        refreshState()
    }

    override suspend fun syncNow(): Result<Int> = runCatching {
        transferLock.withLock { transferPending() }
    }

    override suspend fun forget(): Result<Unit> = runCatching {
        stopScan()
        gatt?.close()
        gatt = null
        statusJob?.cancel()
        secrets.delete(TOKEN_NAME)
        store.clear()
        _state.value = _state.value.copy(
            link = LinkState.UNPAIRED,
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
    fun onPendingAdvertised(address: String) {
        scope.launch {
            runCatching {
                if (gatt?.connected?.value != true) connectStored(address)
                syncNow()
            }.onFailure { Log.w(TAG, "background transfer failed", it) }
        }
    }

    private suspend fun connectStored(address: String) {
        val device = adapter?.getRemoteDevice(address) ?: return
        val client = GattClient(context, device)
        client.connect()
        client.awaitNotifications()
        gatt = client
        watchStatus(client)
    }

    private suspend fun transferPending(): Int {
        val client = gatt
        val mac = _state.value.mac ?: store.mac()
        val ip = _state.value.ip
        val token = secrets.get(TOKEN_NAME)
        if (client == null || mac == null || ip.isNullOrEmpty() || token == null) {
            throw IllegalStateException("device not ready: link/ip/token missing")
        }

        val http = DeviceHttp(token)
        val pending = withContext(Dispatchers.IO) { http.listNotes(ip, pendingOnly = true) }
        if (pending.isEmpty()) return 0

        _state.value = _state.value.copy(link = LinkState.TRANSFERRING)
        var count = 0
        try {
            for (r in pending) {
                val dir = File(notesDir, "${sanitize(mac)}_${sanitize(r.uid)}").apply { mkdirs() }
                val target = File(dir, "audio.wav")
                withContext(Dispatchers.IO) { http.download(ip, r.uid, r.bytes, target) }
                Log.i(TAG, "verified ${r.uid} (${r.bytes} bytes, sha256 ${http.digest(target).take(16)}...)")

                onNoteTransferred(
                    Note(
                        uid = r.uid,
                        deviceMac = mac,
                        createdAt = Instant.ofEpochSecond(r.created),
                        durationMs = r.durationMs,
                        title = null,
                        tags = r.tags,
                        status = app.amarnote.domain.NoteStatus.QUEUED,
                        audioPath = target.absolutePath,
                        transcript = null,
                        sync = app.amarnote.domain.SyncState.Pending,
                        error = null,
                    ),
                    null,
                )
                withContext(Dispatchers.IO) { http.ack(ip, r.uid, null) }
                if (deleteAfterTransfer()) {
                    runCatching { withContext(Dispatchers.IO) { http.deleteRemote(ip, r.uid) } }
                }
                count++
                refreshState()
            }
        } finally {
            _state.value = _state.value.copy(link = LinkState.BLE_CONNECTED)
        }
        return count
    }

    private suspend fun fetchToken(client: GattClient): String {
        val resp = client.command(JSONObject().put("cmd", "get_token"))
        if (!resp.optBoolean("ok", true)) throw IllegalStateException(resp.optString("err", "get_token failed"))
        return resp.optString("token").ifEmpty { throw IllegalStateException("empty device token") }
    }

    private suspend fun awaitBond(device: BluetoothDevice, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> return true
                BluetoothDevice.BOND_NONE -> return false
            }
            delay(200)
        }
        return device.bondState == BluetoothDevice.BOND_BONDED
    }

    private fun watchStatus(client: GattClient) {
        statusJob?.cancel()
        statusJob = scope.launch {
            client.status.collect { json -> applyStatus(json, null) }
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
            wifiSsid = json.optString("ssid").ifEmpty { prev.wifiSsid },
            ip = json.optString("ip").ifEmpty { prev.ip },
            lastSeen = Instant.now(),
        )
    }

    private fun parseWifi(s: String): WifiState = when (s) {
        "up" -> WifiState.UP
        "connecting" -> WifiState.CONNECTING
        "down" -> WifiState.DOWN
        else -> WifiState.UNCONFIGURED
    }

    private fun requireGatt(): GattClient =
        gatt?.takeIf { it.connected.value } ?: throw IllegalStateException("device not connected")

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val name = result.device.name ?: record.deviceName ?: ""
            val mf = record.getManufacturerSpecificData(BleProtocol.COMPANY_ID)
            var pairingMode = false
            var pending = 0
            if (mf != null && mf.size >= 6) {
                val flags = mf[1].toInt() and 0xff
                pending = mf[2].toInt() and 0xff
                pairingMode = flags and BleProtocol.FLAG_PAIRING != 0
            }
            if (name.isNotEmpty() && !name.startsWith(BleProtocol.NAME_PREFIX)) return
            val d = DiscoveredDevice(name.ifEmpty { BLE_UNKNOWN }, result.device.address, result.rssi, pairingMode)
            seen[result.device.address] = d
            _discovered.value = seen.values.sortedByDescending { it.rssi }
            if (pending > 0) pendingSeen = result.device.address
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed: $errorCode")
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
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    private fun hasPermissions(): Boolean = requiredPermissions().all(::granted)

    private fun sanitize(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")

    companion object {
        private const val TAG = "AmarDevice"
        private const val TOKEN_NAME = "device_token"
        private const val BLE_UNKNOWN = "AmarNote"
    }
}
