package app.notebuddy.core.transfer

import android.app.PendingIntent
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import app.notebuddy.core.device.BleProtocol

/**
 * Background BLE scan driven by a PendingIntent (no wakelock, survives process death). When the device
 * advertises pending notes we hand its address to [TransferService].
 *
 * The scan is (re)armed by [ensureArmed], called at boot and after every successful transfer.
 */
class PendingScanReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            Log.w(TAG, "background scan error $error")
            return
        }
        val result = scanResults(intent).firstOrNull { BleProtocol.isNoteBuddyDevice(it) } ?: return
        val address = result.device?.address ?: return
        val pending = BleProtocol.pendingCount(result) ?: 0
        if (pending == 0) return
        Log.i(TAG, "device $address has $pending pending, starting transfer")
        runCatching { TransferService.startPending(context, address) }
            .onFailure { Log.w(TAG, "could not start transfer from background", it) }
    }

    @Suppress("DEPRECATION")
    private fun scanResults(intent: Intent): List<ScanResult> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)
        } else {
            intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
        }.orEmpty()

    companion object {
        private const val TAG = "NoteBuddyBgScan"

        /** Arms a filtered PendingIntent scan for Note Buddy adverts. */
        fun ensureArmed(context: Context) {
            val manager = context.getSystemService(android.bluetooth.BluetoothManager::class.java) ?: return
            val scanner = manager.adapter?.bluetoothLeScanner ?: return
            // Mutable: the Bluetooth stack adds the scan results as extras; an immutable intent drops them.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val intent = PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, PendingScanReceiver::class.java),
                flags,
            )
            // Replace, not add: the stack keeps PendingIntent scans (even across a Bluetooth restart), and
            // a second startScan with the same intent leaves the earlier filter running alongside.
            runCatching { scanner.stopScan(intent) }
            val filters = listOf(BleProtocol.pendingScanFilter())
            // First match only: one wake-up when a device starts advertising pending notes, and another
            // only after the flag cleared (transfer done) and set again. Falls back to every match on
            // controllers without offloaded filtering, where FIRST_MATCH is rejected.
            fun settings(callbackType: Int) = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(callbackType)
                .build()
            val status = runCatching { scanner.startScan(filters, settings(ScanSettings.CALLBACK_TYPE_FIRST_MATCH), intent) }
                .getOrElse { Log.w(TAG, "first-match scan rejected", it); -1 }
            if (status != 0) {
                runCatching { scanner.startScan(filters, settings(ScanSettings.CALLBACK_TYPE_ALL_MATCHES), intent) }
                    .onSuccess { Log.i(TAG, "background scan armed, all matches (status $it)") }
                    .onFailure { Log.w(TAG, "background scan not armed", it) }
            } else {
                Log.i(TAG, "background scan armed, first match")
            }
        }
    }
}
