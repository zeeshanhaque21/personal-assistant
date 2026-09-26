package app.amarnote.core.transfer

import android.app.PendingIntent
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.ParcelUuid
import app.amarnote.core.device.BleProtocol

/**
 * Background BLE scan driven by a PendingIntent (no wakelock, survives process death). When the device
 * advertises the pending flag we hand its address to [TransferService].
 *
 * The scan is (re)armed by [ensureArmed], called at boot and after every successful transfer.
 */
class PendingScanReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val results = intent.getParcelableArrayListExtra(
            BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
            ScanResult::class.java,
        ).orEmpty()
        val result = results.firstOrNull() ?: return
        val address = result.device?.address ?: return
        val record = result.scanRecord
        val mf = record?.getManufacturerSpecificData(BleProtocol.COMPANY_ID)
        val pending = mf != null && mf.size >= 3 && (mf[2].toInt() and 0xff) > 0
        if (pending) TransferService.startPending(context, address)
    }

    companion object {
        /** Arms a filtered PendingIntent scan for the device service UUID. */
        fun ensureArmed(context: Context) {
            val manager = context.getSystemService(android.bluetooth.BluetoothManager::class.java) ?: return
            val scanner = manager.adapter?.bluetoothLeScanner ?: return
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val intent = PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, PendingScanReceiver::class.java),
                flags,
            )
            val filters = listOf(
                ScanFilter.Builder().setServiceUuid(ParcelUuid(BleProtocol.SERVICE)).build(),
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .build()
            runCatching { scanner.startScan(filters, settings, intent) }
        }
    }
}
