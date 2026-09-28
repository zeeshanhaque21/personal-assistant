package app.notebuddy.core.device

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One GATT connection to the device: connect, MTU, read Info/Status, subscribe to Status/Response, and issue
 * JSON commands. Every public suspend call throws on failure so the repository maps it to a Result.
 *
 * Commands are serialized: each gets a monotonically increasing id, and [command] suspends until the matching
 * Response notification (or the 20 s timeout). Reads are resolved through the same callback map.
 */
@SuppressLint("MissingPermission")
internal class GattClient(
    private val context: Context,
    private val device: BluetoothDevice,
) {
    data class Info(val name: String, val firmware: String, val mac: String)

    private val _status = MutableStateFlow(JSONObject())
    val status: StateFlow<JSONObject> = _status.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _responses = MutableSharedFlow<JSONObject>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val responses: SharedFlow<JSONObject> = _responses.asSharedFlow()

    private var gatt: BluetoothGatt? = null
    private val commandId = AtomicLong(0)
    private val pendingCommands = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val pendingReads = ConcurrentHashMap<UUID, CompletableDeferred<ByteArray>>()

    private lateinit var infoChar: BluetoothGattCharacteristic
    private lateinit var statusChar: BluetoothGattCharacteristic
    private lateinit var commandChar: BluetoothGattCharacteristic
    private lateinit var responseChar: BluetoothGattCharacteristic

    private val pendingDescriptors = ConcurrentHashMap<UUID, CompletableDeferred<Int>>()

    private val ready = CompletableDeferred<Unit>()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    _connected.value = true
                    if (!g.discoverServices()) fail(ready, IllegalStateException("discoverServices failed"))
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    _connected.value = false
                    runCatching { g.close() }
                    gatt = null
                    fail(ready, IllegalStateException("disconnected"))
                    failAllPending("disconnected")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(ready, IllegalStateException("service discovery status $status"))
                return
            }
            val service = g.getService(BleProtocol.SERVICE)
                ?: return fail(ready, IllegalStateException("service not found"))
            infoChar = service.getCharacteristic(BleProtocol.INFO)
                ?: return fail(ready, IllegalStateException("Info characteristic missing"))
            statusChar = service.getCharacteristic(BleProtocol.STATUS)
                ?: return fail(ready, IllegalStateException("Status characteristic missing"))
            commandChar = service.getCharacteristic(BleProtocol.COMMAND)
                ?: return fail(ready, IllegalStateException("Command characteristic missing"))
            responseChar = service.getCharacteristic(BleProtocol.RESPONSE)
                ?: return fail(ready, IllegalStateException("Response characteristic missing"))
            g.requestMtu(BleProtocol.REQUEST_MTU)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            ready.complete(Unit)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pendingDescriptors.remove(d.characteristic.uuid)?.complete(status)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            resolveRead(c.uuid, status, value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                resolveRead(c.uuid, status, c.value ?: ByteArray(0))
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            dispatch(c.uuid, value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                dispatch(c.uuid, c.value ?: ByteArray(0))
            }
        }
    }

    private fun resolveRead(uuid: UUID, status: Int, value: ByteArray) {
        val d = pendingReads.remove(uuid) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) d.complete(value)
        else d.completeExceptionally(IllegalStateException("read status $status"))
    }

    private fun dispatch(uuid: UUID, bytes: ByteArray) {
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
        when (uuid) {
            BleProtocol.STATUS -> _status.value = json
            BleProtocol.RESPONSE -> {
                _responses.tryEmit(json)
                val id = json.optLong("id", -1L)
                pendingCommands.remove(id)?.complete(json)
            }
        }
    }

    suspend fun connect(timeoutMs: Long = 15_000L) {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            withTimeout(timeoutMs) { ready.await() }
        } catch (t: TimeoutCancellationException) {
            close()
            // The device only accepts connections while awake (it sleeps after 2 minutes idle).
            throw IllegalStateException("Couldn't reach your Note Buddy. It may be asleep: press any button on it, then try again.")
        }
    }

    /**
     * Subscribes to Status and Response. Both need an encrypted link, so call this after bonding. Android runs one
     * GATT operation at a time, so each descriptor write is awaited before the next starts.
     */
    suspend fun enableNotifications() {
        subscribe(statusChar)
        subscribe(responseChar)
    }

    suspend fun readInfo(): Info {
        val json = JSONObject(String(read(infoChar), Charsets.UTF_8))
        return Info(
            name = json.optString("name"),
            firmware = json.optString("fw"),
            mac = json.optString("mac"),
        )
    }

    /** Current Status snapshot (the characteristic notifies on every change). */
    fun statusSnapshot(): JSONObject = JSONObject(_status.value.toString())

    /** Reads Status actively and returns it, in case the notify has not arrived yet. */
    suspend fun refreshStatus(): JSONObject {
        val json = JSONObject(String(read(statusChar), Charsets.UTF_8))
        _status.value = json
        return json
    }

    /** Sends a command and waits for its matching Response notification. */
    suspend fun command(payload: JSONObject, timeoutMs: Long = BleProtocol.COMMAND_TIMEOUT_MS): JSONObject {
        val id = commandId.incrementAndGet()
        val body = JSONObject(payload.toString()).put("id", id)
        val deferred = CompletableDeferred<JSONObject>()
        pendingCommands[id] = deferred
        try {
            write(commandChar, body.toString().toByteArray(Charsets.UTF_8))
            return withTimeout(timeoutMs) { deferred.await() }
        } catch (t: TimeoutCancellationException) {
            // Only the op name: the payload can carry the Wi-Fi password.
            throw IllegalStateException("device did not answer ${payload.optString("op")}")
        } finally {
            pendingCommands.remove(id)
        }
    }

    fun close() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        _connected.value = false
        failAllPending("closed")
    }

    private suspend fun read(c: BluetoothGattCharacteristic): ByteArray {
        val g = gatt ?: throw IllegalStateException("not connected")
        val deferred = CompletableDeferred<ByteArray>()
        pendingReads[c.uuid] = deferred
        try {
            @Suppress("DEPRECATION")
            if (!g.readCharacteristic(c)) {
                throw IllegalStateException("readCharacteristic returned false")
            }
            return withTimeout(READ_TIMEOUT_MS) { deferred.await() }
        } catch (t: TimeoutCancellationException) {
            throw IllegalStateException("read timed out for ${c.uuid}")
        } finally {
            pendingReads.remove(c.uuid)
        }
    }

    private suspend fun subscribe(c: BluetoothGattCharacteristic) {
        val g = gatt ?: throw IllegalStateException("not connected")
        g.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(DESCRIPTOR_CCCD) ?: throw IllegalStateException("no CCCD on ${c.uuid}")
        val deferred = CompletableDeferred<Int>()
        pendingDescriptors[c.uuid] = deferred
        try {
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!started) throw IllegalStateException("writeDescriptor refused for ${c.uuid}")
            val status = withTimeout(READ_TIMEOUT_MS) { deferred.await() }
            if (status != BluetoothGatt.GATT_SUCCESS) throw IllegalStateException("subscribe status $status for ${c.uuid}")
        } catch (t: TimeoutCancellationException) {
            throw IllegalStateException("subscribe timed out for ${c.uuid}")
        } finally {
            pendingDescriptors.remove(c.uuid)
        }
    }

    private fun write(c: BluetoothGattCharacteristic, bytes: ByteArray) {
        val g = gatt ?: throw IllegalStateException("not connected")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rc = g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            if (rc != BluetoothStatusCodes.SUCCESS) throw IllegalStateException("write rc=$rc")
        } else {
            @Suppress("DEPRECATION")
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            c.value = bytes
            @Suppress("DEPRECATION")
            if (!g.writeCharacteristic(c)) throw IllegalStateException("writeCharacteristic returned false")
        }
    }

    private fun fail(d: CompletableDeferred<Unit>, t: Throwable) {
        if (!d.isCompleted) d.completeExceptionally(t)
    }

    private fun failAllPending(reason: String) {
        pendingCommands.values.forEach { it.completeExceptionally(IllegalStateException(reason)) }
        pendingCommands.clear()
        pendingReads.values.forEach { it.completeExceptionally(IllegalStateException(reason)) }
        pendingReads.clear()
        pendingDescriptors.values.forEach { it.completeExceptionally(IllegalStateException(reason)) }
        pendingDescriptors.clear()
    }

    companion object {
        private const val TAG = "NoteBuddyGatt"
        private const val READ_TIMEOUT_MS = 5_000L
        private val DESCRIPTOR_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun manager(context: Context): BluetoothManager =
            context.getSystemService(BluetoothManager::class.java)
    }
}
